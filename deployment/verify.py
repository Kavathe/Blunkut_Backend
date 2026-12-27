"""Offline regression checks for the Helm chart. Run with Python 3, Helm, PyYAML and kubernetes-validate."""
from collections import Counter
import subprocess
import yaml
from kubernetes_validate import validate
from local import CHART, SECRET, SERVICES, evaluation_secret


def render(*flags):
    subprocess.run(["helm", "lint", "--strict", CHART, *flags], check=True)
    raw = subprocess.check_output(["helm", "template", "flash", CHART, *flags], text=True)
    docs = [d for d in yaml.safe_load_all(raw) if d]
    indexed = {(d["kind"], d["metadata"]["name"]): d for d in docs}
    assert len(indexed) == len(docs), "Resource name collision"
    assert "whsec_aiopen_r2_test" not in raw
    for obj in docs:
        validate(obj, desired_version="1.33.0", strict=True)
    return indexed


def inspect(profile, *flags):
    production = profile == "production"
    resources = render(*flags)
    counts = Counter(kind for kind, _ in resources)
    assert counts["ConfigMap"] == 5
    assert counts["Secret"] == 0
    assert counts["StatefulSet"] == (0 if production else 6)
    assert counts["Job"] == (0 if production else 1)
    assert counts["HorizontalPodAutoscaler"] == counts["PodDisruptionBudget"] == (5 if production else 0)
    secret = evaluation_secret()
    assert secret["metadata"]["name"] == SECRET
    images = set()
    config = {}
    for (kind, name), item in resources.items():
        if kind == "Service":
            label = item["spec"]["selector"]
            workload = resources.get(("Deployment", name)) or resources["StatefulSet", name]
            assert label == workload["spec"]["template"]["metadata"]["labels"]
            assert item["spec"].get("type", "ClusterIP") == "ClusterIP"
        if kind != "ConfigMap":
            continue
        key = name.removeprefix("b-flash-")
        env = config[key] = item["data"]
        assert env["SERVER_ADDRESS"] == "0.0.0.0"
        spec = resources["Deployment", name]["spec"]
        container = spec["template"]["spec"]["containers"][0]
        images.add(container["image"].rsplit("/", 1)[1].split(":")[0])
        assert ("replicas" in spec) != production
        assert container["envFrom"][0]["configMapRef"]["name"] == name
        assert int(env["SERVER_PORT"]) == resources["Service", name]["spec"]["ports"][0]["port"]
        assert int(env["SERVER_PORT"]) == container["ports"][0]["containerPort"]
        assert container["readinessProbe"]["httpGet"]["path"] == "/actuator/health/readiness"
        assert container["livenessProbe"]["httpGet"]["path"] == "/actuator/health/liveness"
        access = {e["name"]: e["valueFrom"]["secretKeyRef"] for e in container["env"]}
        for ref in access.values():
            if production:
                assert ref["name"] == "blinkut-production"
            else:
                assert ref["name"] == "b-flash-" + profile
                assert ref["key"] in secret["stringData"]
        assert access[key.upper() + "_JWT_SECRET_BASE64"]["key"] == "jwt"
        assert ("PAYMENT_WEBHOOK_SECRET" in access) == (key == "checkout")
        assert ("INVENTORY_CHECKOUT_KEY" in access) == (key in ("checkout", "inventory"))
        if key in ("gateway", "inventory"):
            assert env["INVENTORY_EVAL_ENABLED"] == str(profile == "evaluation").lower()
        else:
            assert env[key.upper() + "_JWT_ISSUER"] == ("blinkut-eval" if profile == "evaluation" else "blinkut")
        if key != "gateway":
            assert access["SPRING_DATASOURCE_PASSWORD"]["key"] == key + "-db"
            if production:
                assert "sslmode=verify-full" in env["SPRING_DATASOURCE_URL"]
                assert env["SPRING_KAFKA_SECURITY_PROTOCOL"] == "SASL_SSL"
            else:
                assert env["KAFKA_BOOTSTRAP_SERVERS"] == "b-flash-kafka:9092"
                assert env["SPRING_DATASOURCE_URL"] == f"jdbc:postgresql://{name}-db:5432/{key}"
        if production:
            assert resources["HorizontalPodAutoscaler", name]["spec"]["scaleTargetRef"]["name"] == name
    assert images == set(SERVICES)
    for key in ("inventory", "catalog", "checkout", "notifications"):
        assert config["gateway"][key.upper() + "_URL"] == f"http://b-flash-{key}:" + config[key]["SERVER_PORT"]
    assert config["checkout"]["CHECKOUT_INVENTORY_URL"] == config["gateway"]["INVENTORY_URL"]
    assert config["inventory"]["INVENTORY_OUTBOX_ENABLED"] == config["checkout"]["CHECKOUT_OUTBOX_ENABLED"] == "true"
    assert config["catalog"]["SPRING_DATA_REDIS_HOST"] != config["gateway"]["SPRING_DATA_REDIS_HOST"]
    assert config["checkout"]["CHECKOUT_MOCK_CALLBACKS"] == str(not production).lower()
    if production:
        ingress = resources["Ingress", "b-flash-gateway"]["spec"]
        paths = ingress["rules"][0]["http"]["paths"]
        assert len(paths) == 1 and paths[0]["path"] == "/api"
        assert paths[0]["backend"]["service"]["name"] == "b-flash-gateway"
    else:
        assert not counts["Ingress"]
        job = resources["Job", "b-flash-kafka-topics-1"]
        script = job["spec"]["template"]["spec"]["containers"][0]["args"][0]
        assert all(t in script for t in ("blinkut.inventory.v1", "blinkut.orders.v1", "--if-not-exists"))
    print(profile, len(resources), "resources verified")


def reject(option, expected):
    result = subprocess.run(["helm", "template", "flash", CHART, "--set", option],
                            capture_output=True, text=True)
    assert result.returncode and expected in result.stderr, result.stderr


if __name__ == "__main__":
    if not __debug__:
        raise SystemExit("Run Python without the -O flag so assertions are active.")
    inspect("private")
    inspect("evaluation", "-f", CHART / "values-dev.yaml")
    inspect("production", "-f", CHART / "values-prod.yaml", "--set",
            "ingress.enabled=true,ingress.host=test.example.com,ingress.className=test,ingress.tlsSecret=cert")
    reject("profile=evaluation,ingress.enabled=true,ingress.host=test.example.com,ingress.className=test,ingress.tlsSecret=cert",
           "Ingress is restricted")
    reject("profile=production", "Production requires")
    reject("services.inventory.replicas=0", "Invalid replica range")
    reject("profile=typo", "Unknown profile")
    print("Unsafe configurations rejected.")
