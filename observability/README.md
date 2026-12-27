# Blinkut observability and incident investigation

When a customer reports a checkout failure, start with the response header `X-Correlation-ID`. It links the gateway request to Checkout, the Inventory check and the asynchronous steps of that order. To investigate a whole minute, use the dashboard and the read-only MCP tool below.

## Run the local stack on Windows

Extract the combined ZIP and open PowerShell in `Blunkut_Backend\observability`. Keep all six sibling folders together. Use Docker Desktop with Linux containers, Compose with nested includes and environment secrets, and Python 3.11 or later. This entry point includes the M5 stack. Use a single Compose project. Keep this PowerShell window for further commands.

This setup enables the public test reset route and uses the brief's public payment test secret. Run only against isolated evaluation data. Host bindings are loopback-only. Use TLS, private networking and separate credentials for any deployed environment.

```powershell
function New-BlinkutSecret {
    $bytes = New-Object byte[] 32
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    [Convert]::ToBase64String($bytes)
}
$env:INVENTORY_JWT_SECRET_BASE64 = New-BlinkutSecret
$env:INVENTORY_CHECKOUT_KEY = New-BlinkutSecret
$env:METRICS_SCRAPE_KEY = New-BlinkutSecret
$env:GRAFANA_ADMIN_PASSWORD = New-BlinkutSecret
$env:INVENTORY_EVAL_ENABLED = "true"
$env:CATALOG_JWT_ISSUER = "blinkut-eval"
$env:CHECKOUT_JWT_ISSUER = "blinkut-eval"
$env:NOTIFICATIONS_JWT_ISSUER = "blinkut-eval"
$env:PAYMENT_WEBHOOK_SECRET = "whsec_aiopen_r2_test"
$env:FLASH_PRODUCTS = "HOT"
$env:FLASH_RATE = "1"
$env:FLASH_BURST = "1"
docker compose up -d
docker compose ps
```

Grafana initializes its admin password on the first run only. Keep that value in a password manager if you keep the data volume. Reuse the same environment for subsequent starts. Changing the JWT secret invalidates previously issued tokens.

1. Open [Prometheus targets](http://127.0.0.1:9090/targets). Wait for all five targets to show UP and for Kafka to assign consumer partitions. A 401 or 403 during scraping usually means the service and Prometheus have different scrape keys.
2. Open [Blinkut in Grafana](http://127.0.0.1:3000/d/blinkut-red). Sign in as `admin` with the first-run value of `$env:GRAFANA_ADMIN_PASSWORD`.
3. Run the following checks. The first exercises the waiting room, reservation, payment, order and inbox. The second runs the incident parser tests without infra.

```powershell
py ..\api-gateway\smoke_test.py --queue
py -m unittest -v test_incident
```

An early 429 with `ADMISSION_UNAVAILABLE` indicates that gateway admission could not reach Redis. Check `docker compose logs admission-redis gateway`, wait for readiness and honor Retry-After. A 429 with `WAITING_ROOM` is expected during the queue test.

## Read the dashboard

**RED** means request rate, error rate and duration. For example, a checkout p95 of 800 ms means roughly 95% of requests finished within 800 ms. The dashboard estimates this from histogram buckets. It uses a rolling one-minute window and the Asia/Kolkata time zone. Allow at least two scrapes after a series first appears. With no recent traffic, p95 and the error percentage can be empty.

| Signal | Where it comes from | How to interpret it |
| --- | --- | --- |
| Requests/s, HTTP 5xx/s, p95 seconds | Spring MVC timers and Micrometer histograms | Each service measures its own HTTP hop. A single buyer can appear at several hops. |
| Checkout traffic and 5xx percentage | Pre-registered gateway checkout counters | The customer-facing measurement includes authentication failures. |
| Checkout failures by hop | Gateway and Checkout counters | Compare `server_error`, `shed` (429) and `client_error` (other 4xx). A 409 can be a normal business conflict. |
| Rejections by reason | Existing M5 gateway counters | Identify rate limits, capacity limits and the waiting room. |
| Healthy targets and scrape history | Prometheus `up` | A failed scrape can mean an unavailable service, bad key or network fault. |

Prometheus scrapes every five seconds, keeps seven days of metrics and uses a separate secret in the `X-Metrics-Key` header. GET `/actuator/prometheus` denies access by default. Configure at least 32 random bytes. Customer JWTs alone cannot read it. Health remains public. Correlation IDs, users, products and order IDs never become metric labels.

## Investigate a minute

For “Why did checkout errors spike at 20:03?”, choose the incident date and time zone. The example denotes 20:03:00 through just before 20:04:00 in India. Use a minute that contains your own traffic.

```powershell
py incident.py --at 2026-12-27T20:03+05:30
```

The CLI uses the Python standard library. It queries local Prometheus and streams gateway and checkout logs via Docker Compose. For a saved export, set `$env:BLINKUT_LOG_FILE` to a host-side UTF-8 JSONL file containing the two services' logs. Clear it with `Remove-Item Env:BLINKUT_LOG_FILE` to return to live logs. Preserve exports before removing the containers if historical investigations matter. Metrics persist in a volume. Compose logs depend on container retention.

The report compares per-minute 5xx estimates with the preceding five minutes, separately for each hop. Prometheus extrapolates from scrapes, so fractional counts and differences from logs are expected. Check the warnings and successful scrape counts before trusting a baseline. Missing history, an unfinished window or a long scrape gap limits the conclusion.

The log section counts exact HTTP statuses, joins 5xx responses with the same status and unique correlation ID, and reports up to three example IDs. It keeps asynchronous saga retries separate. A timeout identifies the call that timed out. It cannot prove why the downstream service was slow. The reader limits each live log query to 45 seconds and analysis to one million input lines. Reused client IDs, rotated logs and calls crossing minute boundaries can prevent a match.

To follow a single request across the stack, supply a unique safe ID in Postman or copy the returned header and run the following command with your ID.

```powershell
docker compose logs --no-log-prefix --no-color --since 10m gateway checkout app catalog notifications | Select-String -SimpleMatch 'checkout-42'
```

## Connect the MCP server

MCP lets an AI client call one purpose-built diagnostic tool. The client interprets the question and supplies the timestamp. The server computes evidence locally, with no external language model or API key required.

```powershell
py -3 -m venv "$env:USERPROFILE\.blinkut-ops"
& "$env:USERPROFILE\.blinkut-ops\Scripts\python.exe" -m pip install -r requirements.txt
(Resolve-Path .\ops_server.py).Path
```

Register this stdio server in your MCP client. Replace both absolute paths for your machine. The client starts the process, which must be able to reach Docker and localhost port 9090.

```json
{
  "mcpServers": {
    "blinkut-ops": {
      "command": "C:\\Users\\you\\.blinkut-ops\\Scripts\\python.exe",
      "args": ["C:\\Projects\\Blunkut_Backend\\observability\\ops_server.py"]
    }
  }
}
```

Ask “Why did checkout errors spike at 20:03 IST on 27 December 2026? Use explain_checkout_spike and distinguish 429s from 5xx.” Use your own incident date. The only argument is `at`. The tool accepts no shell commands, file paths, raw PromQL or arbitrary URLs. Treat returned correlation IDs as untrusted identifiers. Use a trusted local account and avoid exposing Docker access to an untrusted client.

## How the files connect

| Files | Role |
| --- | --- |
| Each service's `pom.xml`, `application.properties`, `SecurityConfig.java` and `compose.yaml` | Enable JSON console output, histogram recording, protected Prometheus export and secret injection. |
| Each `RequestTelemetry.java` | Wraps the servlet request before security. Stores the ID in the current thread's logging context (MDC), logs method, route template, status and duration, then restores the prior context. Each Maven project still builds independently. |
| Gateway `GatewayController.java` and `UpstreamClient.java` | Record admission and forwarding failures and pass the ID to the selected service. |
| Checkout `InventoryClient.java`, `CheckoutStore.java`, `CheckoutOrder.java`, `SagaWorker.java` and Flyway V3 | Persist the initial ID on the order, restore it on leased jobs, and forward it to Inventory and the signed mock webhook. Retries of the client call get their own request log. |
| `OrderOutboxStore.java`, `OrderOutboxPublisher.java`, `OrderListener.java` | Read the order ID's correlation metadata during claim and forward it to the Notification Worker. |
| Inventory Flyway V6, `InventoryRepository.java`, `InventoryOutbox.java`, `InventoryEvent.java`, `KafkaInventorySink.java` and Catalog's `InventoryListener.java` | Store the ID with seed and stock snapshots. Publish and log it per Kafka record, including on replay. |
| `compose.yaml`, `prometheus.yml`, `datasource.yaml`, `provider.yaml`, `blinkut.json` | Start the monitoring stack, scrape five targets, connect Grafana and provision the ten panels. |
| `incident.py`, `ops_server.py`, `requirements.txt`, `test_incident.py` | Share the same evidence analysis between the CLI and MCP, pin the MCP SDK and exercise incident handling. |

**Transport contract.** Both HTTP and Kafka use `X-Correlation-ID`. Use one value containing 1–64 ASCII letters, digits, periods, underscores or hyphens. A missing, repeated or invalid HTTP header gets a fresh UUID. The same ID is sent as UTF-8-compatible ASCII bytes in an optional Kafka header on `blinkut.inventory.v1` and `blinkut.orders.v1`. Legacy rows fall back to the event or order UUID. Headerless consumer records get a new local ID. Existing v1 JSON schemas, payment signatures and partition keys stay unchanged. This ID is for diagnostics only. Checkout idempotency still depends on `Idempotency-Key`.

To stop the stack while retaining data volumes, use `docker compose down`. Save any diagnostic logs you need first.

## What the local test showed

Open [example-incident.json](example-incident.json) to inspect an actual run with synthetic buyers. A complete checkout first reached CONFIRMED, the catalog reflected the stock change and the buyer had one notification. The same correlation ID appeared in all five services.

During the next test, stopping only the isolated Inventory process caused four new checkout requests to return HTTP 503. The gateway and Checkout each logged four failures. Their four matching IDs identify four customer requests. Checkout reported `INVENTORY_IO` on each, and Inventory passed only 5 of 12 expected Prometheus scrapes during that minute. The baseline was short because the test stack had just started. The report explicitly marks that gap.

The Java suite passed 103 tests across the five applications. The seven Python tests passed. The CLI and the MCP stdio client returned the same evidence for the same minute expressed in IST and UTC. The integration run used local JVMs, PostgreSQL, Kafka, two Redis processes, Prometheus and Grafana. Grafana loaded the dashboard and queried the provisioned data source. Compose configuration was validated separately. Docker Engine was unavailable, so the Docker log reader was exercised through the saved JSONL input path instead. See the [separate Railway k6 results](../deployment/railway-k6-results.json).
