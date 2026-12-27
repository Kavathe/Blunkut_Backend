"""Deploy only to a dedicated local kind cluster. No registry pushes or cloud credentials."""
import argparse
import base64
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile
import urllib.request

HERE = Path(__file__).resolve().parent
CHART = HERE / "helm" / "blinkut"
CLUSTER = "blinkut-lab"
NAMESPACE = "blinkut"
RELEASE = "flash"
SECRET = "b-flash-evaluation"
SERVICES = ("inventory-service", "catalog-service", "checkout-service", "notification-worker", "api-gateway")


def run(*args, capture=False, data=None):
    p = subprocess.run(args, check=True, input=data, text=True,
                       stdout=subprocess.PIPE if capture else None)
    return p.stdout.strip() if capture else None


def setup_cluster(forward_only):
    # KUBECONFIG points at an empty temporary location throughout this process.
    if CLUSTER not in run("kind", "get", "clusters", capture=True).splitlines():
        if forward_only:
            raise SystemExit("Run the deployment first.")
        run("kind", "create", "cluster", "--name", CLUSTER, "--wait", "180s")
    run("kind", "export", "kubeconfig", "--name", CLUSTER)
    if run("kubectl", "config", "current-context", capture=True) != "kind-" + CLUSTER:
        raise SystemExit("Unexpected Kubernetes context. Stopping.")


def evaluation_secret():
    def key():
        return base64.b64encode(secrets.token_bytes(32)).decode("ascii")
    values = {k: key() for k in ("jwt", "metrics", "checkout-key", "inventory-db",
                                "checkout-db", "catalog-db", "notifications-db")}
    values["webhook"] = "whsec_aiopen_r2_test"
    return {"apiVersion": "v1", "kind": "Secret", "metadata": {"name": SECRET},
            "type": "Opaque", "stringData": values}


def provision():
    if not run("kubectl", "get", "namespace", NAMESPACE, "--ignore-not-found", "-o", "name", capture=True):
        run("kubectl", "create", "namespace", NAMESPACE)
    kubectl = ("kubectl", "-n", NAMESPACE)
    if not run(*kubectl, "get", "secret", SECRET, "--ignore-not-found", "-o", "name", capture=True):
        if run(*kubectl, "get", "pvc", "-o", "name", capture=True):
            raise SystemExit("Existing volumes found without their database credentials. Restore the evaluation Secret.")
        # Send the generated credentials on stdin. Never pass them as command arguments.
        run(*kubectl, "create", "-f", "-", data=json.dumps(evaluation_secret()))


def deploy():
    tag = "dev-" + secrets.token_hex(5)
    values = ("-f", CHART / "values-dev.yaml", "--set-string", "image.tag=" + tag)
    run("helm", "lint", "--strict", CHART, *values)
    images = []
    for service in SERVICES:
        image = "blinkut/" + service + ":" + tag
        run("docker", "build", "-f", HERE / "Dockerfile", "-t", image, HERE.parent / service)
        images.append(image)
    run("kind", "load", "docker-image", "--name", CLUSTER, *images)
    provision()
    run("helm", "upgrade", "--install", RELEASE, CHART, "-n", NAMESPACE, *values,
        "--wait", "--wait-for-jobs", "--timeout", "15m", "--history-max", "5")
    run("helm", "test", RELEASE, "-n", NAMESPACE, "--logs", "--timeout", "4m")
    run("kubectl", "-n", NAMESPACE, "get", "pods")


def forward(test):
    command = ["kubectl", "-n", NAMESPACE, "port-forward", "--address", "127.0.0.1",
               "service/b-flash-gateway", "8080:8080"]
    # Fail before seeding if the port belongs to another application.
    with subprocess.Popen(command, stdout=subprocess.PIPE, text=True) as proc:
        try:
            line = proc.stdout.readline()
            if "127.0.0.1:8080 ->" not in line:
                raise SystemExit("Cannot forward the gateway. Check local port 8080 and the gateway Pod.")
            print(line, end="", flush=True)
            if test:
                with urllib.request.urlopen("http://127.0.0.1:8080/actuator/health/readiness", timeout=8) as reply:
                    if reply.status != 200 or proc.poll() is not None:
                        raise SystemExit("Gateway unavailable.")
                run(sys.executable, "-B", HERE.parent / "api-gateway" / "smoke_test.py", "--queue")
                print("Evaluation passed. The cluster stays running. Use --forward to reconnect.")
            else:
                print("Gateway available at http://127.0.0.1:8080. Press Ctrl+C to close the tunnel.", flush=True)
                for line in proc.stdout:
                    print(line, end="", flush=True)
                if proc.wait():
                    raise SystemExit("Port forwarding stopped. Check the gateway Pod.")
        finally:
            if proc.poll() is None:
                proc.terminate()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--forward", action="store_true", help="Only open a tunnel to an existing lab.")
    args = parser.parse_args()
    required = ["kind", "kubectl", "docker"] + ([] if args.forward else ["helm"])
    missing = [tool for tool in required if not shutil.which(tool)]
    if missing:
        raise SystemExit("Install the missing tools first — " + ", ".join(missing))
    with tempfile.TemporaryDirectory() as directory:
        os.environ["KUBECONFIG"] = str(Path(directory) / "config")
        os.environ["KIND_EXPERIMENTAL_PROVIDER"] = "docker"
        # Helm respects these overrides even when KUBECONFIG is set.
        for name in ("HELM_KUBEAPISERVER", "HELM_KUBECONTEXT", "HELM_KUBETOKEN",
                     "HELM_KUBECAFILE", "HELM_KUBEINSECURE_SKIP_TLS_VERIFY"):
            os.environ.pop(name, None)
        run("docker", "info", capture=True)
        setup_cluster(args.forward)
        if not args.forward:
            deploy()
        forward(test=not args.forward)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit(130)
    except subprocess.CalledProcessError as error:
        sys.exit(error.returncode)
