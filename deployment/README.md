# Blinkut local testing and Kubernetes

## Start here on an 8 GB Windows laptop

Use the lightweight Inventory test first. It runs PostgreSQL, the real Spring Boot Inventory service and a temporary Python test client in Docker Desktop. Docker builds Java 21 with Maven. All three tools run inside containers so the only local prerequisite is Docker Desktop with Linux containers and Docker Compose v2. Leave Docker Desktop's Kubernetes feature off for this test.

1. Extract the **full project ZIP** to a fresh folder. Open the inner **Blunkut_Backend** directory in File Explorer. Type `powershell` in the address bar and press Enter.
2. Start Docker Desktop and wait for its engine. Confirm the Docker context is your local engine. Close any unrelated memory-intensive programs.

```powershell
docker context show
docker info --format '{{.OSType}}'
docker compose version
Test-Path .\deployment\compose.lite.yaml
```

Expect `linux`, a Compose version and `True`. If Docker cannot connect, check Docker Desktop before continuing. If the path returns False, check that your current folder contains both deployment and inventory-service.

3. Run the following command. The first build downloads the base images and Maven dependencies. Leave the window open until the final result.

```powershell
docker compose -f .\deployment\compose.lite.yaml up --build --exit-code-from test
```

Look for **INVENTORY TEST PASSED**. Stopping the containers after the test exits is expected. This command is safe to repeat with a fresh test fixture. To remove the stopped test containers and their private network, run `docker compose -f .\deployment\compose.lite.yaml down`.

### What the first test proves

- The Inventory health endpoint responds. An anonymous reservation returns HTTP 401.
- Sixteen authenticated buyers compete for four units of the same product in the same store. Four distinct holds succeed and twelve attempts return HTTP 409 SOLD_OUT.
- Replaying the four successful requests with their original keys returns the same reservation IDs.
- A new request for all four units fails initially. The client retries until the scheduled expiry worker returns all four units. This profile uses a 20-second reservation TTL. The normal five-minute setting remains unchanged.

The Compose file caps Inventory at 640 MiB, PostgreSQL at 256 MiB and the test client at 96 MiB. These runtime limits exclude Windows, WSL, Docker Desktop and the image build. The optional Maven build argument limits the compiler JVM heap to 384 MiB. The test client in **test_inventory.py** uses the private Docker network. No host ports are published. PostgreSQL uses temporary storage and its data disappears when it stops. Evaluation credentials are local to this test. The service generates a fresh signing key on startup.

Kafka publishing is disabled for this run. Inventory still writes its outbox records. Checkout, payment, Catalog, notifications, the API Gateway and deployed throughput are separate tests. The full Kubernetes instructions below require more memory.

If the run fails, capture the final error and check the container status. Avoid sharing credentials, tokens or environment dumps.

```powershell
docker compose -f .\deployment\compose.lite.yaml ps -a
docker compose -f .\deployment\compose.lite.yaml logs --tail 30 inventory db test
```

## Full Kubernetes deployment

Start here after extracting the full project. The commands below run in Windows PowerShell from the **Blunkut_Backend** directory containing all five application folders and this deployment directory. The same Python commands work in a shell on Linux or macOS with Docker running.

## Run the local evaluation

Use a dedicated local machine or Docker Desktop in Linux container mode. Install Python 3.10+, Docker with BuildKit, kind, kubectl and Helm 3. This project uses Java 21 inside Docker. For a first run, allow about 4 CPU cores, 8 GiB of Docker memory and space for images, Maven downloads and six volumes. Stop anything already listening on port 8080. The launcher only uses the Docker daemon selected on your machine. Check that it points to your local Docker engine.

```powershell
docker context show
docker info
kind version
kubectl version --client
helm version
python deployment/local.py
```

The launcher creates or reuses the kind cluster `blinkut-lab`, namespace `blinkut` and Helm release `flash`. It uses a temporary kubeconfig so your current Kubernetes context stays unchanged. It builds five service images with a fresh tag and loads them directly into kind. It creates the evaluation Secret once and reuses the credentials on upgrades. Then it waits for workloads and the Kafka topic Job, runs the Helm health test, forwards port 8080 temporarily and runs the waiting-room and checkout smoke test. The first build needs internet access for dependencies and images. The deployment timeout starts after image builds finish.

Success includes a waiting-room response, a sold-out response for the second buyer, a confirmed order and one notification. The cluster keeps running after the test. To reach it from Postman, keep this command running in a terminal.

```powershell
python deployment/local.py --forward
```

In another terminal, check the gateway and optionally exercise the eight-unit concurrency test and nearest-store flow.

```powershell
Invoke-RestMethod "http://127.0.0.1:8080/actuator/health/readiness"
python api-gateway/smoke_test.py --queue --burst
python api-gateway/nearest_store_test.py
```

Use Ctrl+C in the forwarding terminal to close the tunnel. Rerun the first command after source changes. Each new build gets a fresh image tag. Standard Helm history and the kind nodes retain old versions, so watch local disk space.

**Keep this cluster private.** The evaluation profile enables the unauthenticated stock reset and buyer token endpoint. It uses the public webhook test value from the brief, successful mock payments and one admission per second for HOT. Other secrets are random. Neither evaluation nor private mode permits Ingress. Use only disposable data. The NetworkPolicy adds isolation when the local networking plugin enforces it. The local databases, broker and Redis instances are for a trusted lab.

## Inspect or troubleshoot

Use these PowerShell commands in a separate terminal to target only the lab. Keep the temporary config private and remove it when done.

```powershell
$lab = Join-Path $env:TEMP ("blinkut-" + [guid]::NewGuid() + ".yaml")
kind export kubeconfig --name blinkut-lab --kubeconfig $lab
kubectl --kubeconfig $lab -n blinkut get pods,services,pvc,jobs
kubectl --kubeconfig $lab -n blinkut get events --sort-by=.metadata.creationTimestamp
kubectl --kubeconfig $lab -n blinkut logs deployment/b-flash-inventory --tail=50
helm --kubeconfig $lab -n blinkut history flash
Remove-Item -LiteralPath $lab
```

- **Pending volumes** — check the default dynamic StorageClass. Local mode needs four PostgreSQL claims plus one each for Kafka and admission Redis.
- **ImagePullBackOff** — check connectivity to the image registry. **ErrImageNeverPull** on a Java Pod means its local tag is missing in kind. Rerun the launcher.
- **Missing Secret** — keep the original database credentials alongside their PVCs. The launcher refuses to generate fresh passwords over existing volumes.
- **Cold start** — initial Flyway migrations, Kafka assignments and JVM warmup can delay the first requests. The smoke test retries temporary upstream errors on the product read. Review the logs for ongoing failures.
- **Port conflict** — close an earlier tunnel or stop Compose before forwarding the gateway.

Only when you want to discard the entire disposable lab, including its databases and volumes, run `kind delete cluster --name blinkut-lab`. A Helm uninstall alone can leave StatefulSet volumes and the separately created Secret behind.

## How the files work together

| File in deployment | Role |
|---|---|
| Dockerfile and Dockerfile.dockerignore | Build one Maven project per context. The final non-root Java image contains the executable JAR. Run tests separately before publishing images. |
| local.py | Builds and loads images, creates credentials and runs the evaluation release and tests. |
| helm/blinkut/Chart.yaml and values.yaml | Define the chart and private defaults. The default profile disables evaluation and expects the Secret named b-RELEASE-private. |
| values-dev.yaml and values-prod.yaml | Override the default settings for the isolated evaluation or external infrastructure. |
| templates/_helpers.tpl | Generates release-scoped names, selectors, volume claims and secret references. Rejects unsafe profile combinations. |
| configmap.yaml | Sets bind addresses, ports, internal Service URLs, database URLs, JWT issuers, outbox publishers, waiting room and restock settings. |
| deployment.yaml and service.yaml | One Deployment and internal Service per application. Each Pod reads its ConfigMap and selected Secret keys. A configuration checksum triggers rollouts. |
| local-postgres.yaml | Gives Inventory, Checkout, Catalog and Notifications separate PostgreSQL databases and storage. Flyway runs in each app. |
| local-kafka.yaml | Starts a single KRaft broker and an idempotent topic Job. Both event streams have 12 partitions and seven days of retention in the lab. |
| local-redis.yaml and local-network.yaml | Separate evictable catalog cache and persistent admission queues. Limit local Pod ingress to the same release where supported. |
| scaling.yaml and ingress.yaml | Configure CPU autoscaling, disruption budgets and optional TLS routing of /api to the gateway. |
| test.yaml and verify.py | Check service readiness from inside the cluster and validate chart wiring offline. |

In the service projects, the five Spring Security configurations permit GET on the exact liveness and readiness paths. Startup and liveness check the application process. Readiness also checks the service database where applicable. Redis and Kafka outages do not trigger liveness restarts. Broker lag still needs monitoring. The existing Prometheus endpoint requires the X-Metrics-Key header. The Compose observability stack remains separate.

## Validate without a cluster

Install the optional validation dependencies in an isolated Python environment. Helm must be on PATH.

```powershell
python -m pip install PyYAML kubernetes-validate
python deployment/verify.py
helm template flash deployment/helm/blinkut -f deployment/helm/blinkut/values-dev.yaml
```

The verifier checks all three profiles against strict Kubernetes 1.33 schemas, validates selectors, ports, database credentials, route destinations, topic creation and evaluation settings, and rejects invalid configurations. Helm test uses a short-lived Pod to check all five readiness endpoints when a real cluster is available.

## External infrastructure profile

The production values file is a starting configuration. Replace its example DNS and registry names in your environment override. Use a dedicated namespace and separate credentials. Review the limits and connection budgets against measured traffic.

1. Build each image with the same Dockerfile and its own service context. Publish the five immutable images to your registry with a shared release tag. Set `image.prefix`, `image.tag` and, if needed, `image.pullSecrets` as a list of name objects. For example, a single local image build is `docker build -f deployment/Dockerfile -t blinkut/inventory-service:0.1.0 inventory-service`.
2. Provision four PostgreSQL databases and matching users named inventory, checkout, catalog and notifications. Allow Flyway migrations including schema creation for Catalog. Provide TLS endpoints trusted by the Java runtime. The profile uses full hostname verification. Set the four hosts under `external.databaseHosts`.
3. Prepare an external Kafka cluster with transactional producers and read-committed consumers. Pre-create blinkut.inventory.v1 and blinkut.orders.v1 with 12 partitions, suitable replication, delete retention and sufficient replay history. Configure SASL over TLS, producer transaction permissions and consumer group ACLs. Set `external.kafka`.
4. Supply independent Redis TLS endpoints under `external.redisHosts.gateway` and `external.redisHosts.catalog`. Use persistent noeviction admission storage and a separate evictable cache. The profile uses password authentication for the default Redis users.
5. Provision the Secret described below through your secret manager. Set up a trusted issuer for buyer tokens with issuer blinkut. The production configuration disables mock callbacks. The application still implements a mock payment saga. A trusted external payment integration must deliver signed webhooks to confirm orders. Without callbacks, pending payments time out.
6. Provide a CPU metrics API for HPA and a gateway Ingress controller if exposing the API. Set `ingress.enabled`, `ingress.className`, `ingress.host` and `ingress.tlsSecret` together. Configure HTTPS enforcement on that controller, private networking and access policies for all internal traffic. Application-to-application HTTP needs a trusted network or service mesh. The chart never routes /internal or /actuator through the Ingress.

### Secret contract

Use one Secret in the release namespace. Production defaults to `blinkut-production`. All values below describe the decoded strings, equivalent to Kubernetes stringData. Do not commit them or pass them through Helm values. Restart the affected Deployments after external credential rotation. Coordinate database password rotations with PostgreSQL.

| Key | Contents |
|---|---|
| jwt | Base64 representation of at least 32 random bytes shared by the current HS256 services |
| metrics | Independent random scrape key of at least 32 characters |
| checkout-key | Independent random Inventory to Checkout authentication key of at least 32 characters |
| webhook | Payment provider webhook secret. Use a private value outside evaluation. |
| inventory-db, checkout-db, catalog-db, notifications-db | The four PostgreSQL passwords |
| gateway-redis, catalog-redis | External profile only. Separate Redis passwords |
| inventory-kafka-json, checkout-kafka-json, catalog-kafka-json, notifications-kafka-json | External profile only. Per-service Spring application JSON for Kafka authentication. Restrict write access to this Secret because Spring configuration can override application settings. |

For a SASL SCRAM deployment, each Kafka JSON string follows this structure with its own injected credentials. Adjust it to your broker and JVM trust settings.

```json
{
  "spring.kafka.properties[sasl.mechanism]": "SCRAM-SHA-512",
  "spring.kafka.properties[sasl.jaas.config]": "org.apache.kafka.common.security.scram.ScramLoginModule required username=\"USER\" password=\"PASSWORD\";"
}
```

After configuring your target, review the rendered manifests before installing. Use your actual context, prepared namespace and deployment-specific values file. Never reuse the lab Secret.

```powershell
helm template flash deployment/helm/blinkut -f deployment/helm/blinkut/values-prod.yaml -f site-values.yaml
helm upgrade --install flash deployment/helm/blinkut --kube-context YOUR_CONTEXT -n blinkut -f deployment/helm/blinkut/values-prod.yaml -f site-values.yaml --wait --timeout 15m
helm test flash --kube-context YOUR_CONTEXT -n blinkut --logs
```

HPA owns the Deployment replica count when enabled. The configured minima and maxima are starting values. Budget ten JDBC connections per database-backed replica plus rollout surge. Scale ahead of a scheduled flash sale. Additional consumers are bounded by partition count, and a single hot inventory row still serializes conflicting writes. Plan a separate deployed load test before making throughput claims.
