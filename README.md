# Blinkut flash sale backend

**Live API** [https://blinkut-backend-production.up.railway.app](https://blinkut-backend-production.up.railway.app) · [Health check](https://blinkut-backend-production.up.railway.app/actuator/health) · [OpenAPI](api-gateway/openapi.yaml) · [Inventory events](inventory-service/inventory-event-v1.schema.json) · [Order events](checkout-service/order-event-v1.schema.json)

[Architecture and data model](ARCHITECTURE.md) · [Railway variables](.env.example) · [Test login and checkout](#try-the-api)

## Feature status

| Area | Implementation and evidence |
|---|---|
| API and authentication | The gateway exposes the [OpenAPI routes](api-gateway/openapi.yaml). Open the health link to check availability. The API root can return 401. |
| Inventory and checkout | Railway runs TTL reservations, idempotent checkout and signed mock payments. The recorded runs below cover successful purchases and sold-out responses. Use the local checks for failures and compensation. |
| Event delivery | Kafka carries outbox events to the catalog projection and notification worker. The [trace below](#observability-verification) follows one paid order. |
| Spike protection | Redis admission controls, waiting room and catalog cache are implemented. Neither recorded run triggered throttling. |
| Operations | Railway provides application logs. Grafana, Prometheus and the MCP tool `explain_checkout_spike` run separately. |
| Extras | Nearest-store reservations and restock suggestions are in the API contract. The recorded load tests do not cover these routes. |

## Railway results, 27 December 2026

[Recorded k6 results](deployment/railway-k6-results.json) · [Test script](deployment/flash.js) · [Reproduction commands](#smoke-and-load-checks)

| Buyers | Virtual users | Stock | Confirmed | Sold out | HTTP requests | HTTP RPS | p95 ms | Unexpected errors | Oversell |
|---|---|---|---|---|---|---|---|---|---|
| 24 | 8 | 4 | 4 | 20 | 33 | 1.923 | 1968.446 | 0% | 0 |
| 240 | 24 | 12 | 12 | 228 | 265 | 15.841 | 782.861 | 0% | 0 |

Both runs targeted a single store and product per run. Neither returned 429. HTTP RPS includes setup and payment waits. The p95 covers all HTTP requests. These runs verify oversell behavior at the tested load. Sustained capacity at 3,000 RPS remains unverified.

## Try the API

**Test login** — Send `POST /api/eval/setup` without authentication. Take `users[0].token` from the response and select Bearer Token in Postman for buyer requests. No fixed login is required. The payment webhook uses its own signature.

Run in Bash with curl and jq. This creates a unique test store. Keep the buyer token private.

```bash
set -euo pipefail
base=https://blinkut-backend-production.up.railway.app
store="demo-$(date +%s)-$RANDOM"
post() { curl -fsS -H 'Content-Type: application/json' "$@"; }
token=$(post "$base/api/eval/setup" -d "{\"store_id\":\"$store\",\"product_id\":\"HOT\",\"stock\":1,\"users\":2}" | jq -er '.users[0].token')
auth="Authorization: Bearer $token"
curl -fsS -H "$auth" "$base/api/stores/$store/products"
hold=$(post "$base/api/cart/reserve" -H "$auth" -H "Idempotency-Key: cart-$store" -d "{\"store_id\":\"$store\",\"product_id\":\"HOT\",\"qty\":1}" | jq -er .reservation_id)
buy() { post "$base/api/checkout" -H "$auth" -H "Idempotency-Key: buy-$store" -d "{\"reservation_id\":\"$hold\"}" | jq -er .id; }
order=$(buy)
test "$order" = "$(buy)"
status=PENDING_PAYMENT
for i in {1..30}; do
  status=$(curl -fsS -H "$auth" "$base/api/orders/$order" | jq -er .status)
  echo "$order $status"
  if [ "$status" = CONFIRMED ]; then break; fi
  sleep 1
done
test "$status" = CONFIRMED
curl -fsS -H "$auth" "$base/api/stores/$store/products"
curl -fsS -H "$auth" "$base/api/notifications"
```

Catalog and notifications consume Kafka events. Repeat their GETs after a few seconds if needed. Expect zero available and one confirmation. A new reservation with a different key should return 409 SOLD_OUT. On 429 wait the Retry-After interval and retry the same request with the same key.

**Payment webhook.** Automatic mock failure rate is **0%** for deterministic grading. Checkout sends a signed SUCCESS after about one second. POST `/api/payments/webhook` accepts JSON with UUID fields `event_id`, `order_id` and status `SUCCESS` or `FAILED`. Sign the exact bytes with the brief's test secret. See [executable signing and compensation checks](deployment/check_flow.py). Use [the local runner](deployment/run-checks.cmd) for controlled failure, duplicate delivery, tampering, timeout and late-payment tests without racing the live mock.

**Bonus checks.** The [nearest-store test](api-gateway/nearest_store_test.py) seeds coordinates and calls POST `/api/cart/reserve/nearest`. [Restock tests](api-gateway/restock_test.py) use GET `/api/stores/{storeId}/restock-suggestions` with an operator token. Buyer tokens should receive 403. See [Helm chart](deployment/helm/blinkut) and [consumer recovery and dead-letter replay](notification-worker/README.md).

## Observability verification

Railway returned 200 UP from the health endpoint and 401 for an anonymous Prometheus scrape. Both echoed the supplied X-Correlation-ID. In Railway logs on 27 December 2026, search for `5d23bf0c-c168-4090-9ee6-678dde5206bd`. The payment webhook returned 200 at 17:49:36.845 UTC, Inventory confirmed at 17:49:37.072, Catalog committed at 17:49:37.192 and the worker processed the order at 17:49:37.210.

The [Grafana dashboard](observability/blinkut.json), Prometheus and [MCP incident tool](observability/README.md) run separately in the local monitoring stack. They are not hosted on this Railway deployment. [Example incident](observability/example-incident.json) uses synthetic local traffic.

## Railway evaluation deployment

Use [.env.example](.env.example) as a template for Railway Variables. Set the role and port per service using the table below. The launcher reads the process environment directly.

This repository builds one image with three Railway roles. Each role runs in its own service. Keep the repository root as the build context. Set the same random BLINKUT_SECRET (at least 32 random bytes encoded as hex) on each service via Railway variables. Keep it stable across restarts. Never commit it.

| Railway service | BLINKUT_ROLE | PORT | Processes | Storage |
|---|---|---|---|---|
| blinkut-backend | gateway | 8080 | API Gateway, PostgreSQL, admission Redis, Kafka | One persistent volume at /data |
| blinkut-write | write | 8081 | Inventory and Checkout on 8081 and 8083 | Stateless |
| blinkut-read | read | 8082 | Catalog and notification worker on 8082 and 8084, local Redis cache | Disposable cache |

1. Connect each service to the same main branch. Set the variables before starting. Start the gateway role first. All roles use one replica each. The data volume must start empty on first deployment.
2. Use the default Railway private DNS names or set CORE_HOST, WRITE_HOST and READ_HOST to the respective private hostnames. Keep this project isolated. The Kafka listener trusts the private network. Never expose internal ports through TCP proxies.
3. Generate a public domain only on blinkut-backend, targeting 8080. Check GET /actuator/health and then exercise the business endpoints below. A healthy gateway alone does not verify the other services. Submit the base URL without a path. The API has no home page.
4. Keep the environment funded through judging. Monitor the trial memory and volume limits. Remove public access after evaluation.

The root Dockerfile packages all five Spring services. deployment/trial.py reads deployment/compose.check.yaml for local defaults and deployment/check-databases.sql for the database layout. It overrides passwords, brokers, hosts and memory settings for Railway. It supervises the selected group of processes and exits on failure for Railway to restart. On this single-node broker the two topics have three partitions each and 24-hour retention. These resource-saving settings limit replay and availability. The observability dashboard runs separately. See observability/README.md.

**Use disposable evaluation data only.** The unauthenticated setup endpoint can change stock and issue tokens. The evaluation webhook secret is public. Mock payments succeed after one second unless a signed failure arrives first. Do not use real customer or payment data.

## Smoke and load checks

Run from the repository root in Windows CMD. Use only an authorized evaluation deployment. The k6 container runs only the test client. The hosted backend remains available when you turn off your laptop.

```cmd
set "BASE_URL=https://blinkut-backend-production.up.railway.app"
curl.exe -fsS "%BASE_URL%/actuator/health"
docker run --rm -v "%cd%/deployment:/tests:ro" -e BASE_URL -e K6_NO_USAGE_REPORT=true grafana/k6:1.2.3 run --quiet /tests/flash.js
```

The script seeds a fresh store with 12 units and 240 distinct buyers at 24 virtual users. Each buyer attempts one unit once. Holders check out and poll the order. Valid sold-out conflicts and throttles with Retry-After are reported separately. Success requires every attempt, exactly 12 holds, 12 confirmations and zero unexpected errors. Oversell counts accepted units above initial stock. HTTP RPS includes setup, polling and payment waits. Use the reported numbers from your own deployment for M6.

For optional local tests use deployment\\run-checks.cmd on Windows with Docker Desktop. It starts a separate Compose project with a slower mock payment, runs flow checks, k6 and timeout checks, then restores callbacks. See deployment/README.md for the lighter inventory lab and Kubernetes. Each service folder contains its own contracts and documentation.

## Separate local results

The local process run on 27 December 2026 used Java 21, Kafka 4.2.2, PostgreSQL 17, Redis 7.4 and k6 1.2.3. It used a four-second payment delay and tested the waiting room separately on HOT.

| Buyers | VUs | Units | Confirmed | 409 | 429 | HTTP RPS | p95 ms | Unexpected errors | Oversell |
|---|---|---|---|---|---|---|---|---|---|
| 240 | 24 | 12 | 12 | 228 | 0 | 47.289 | 662.346 | 0% | 0 |
| 1000 | 48 | 30 | 30 | 682 | 288 | 106.58 | 924.256 | 0% | 0 |

The larger run reconciled 30 confirmed orders, 30 notifications and 61 published inventory events. A separate worker interruption during an insert recovered one notification after restart. Catalog replay rebuilt 11 products from 119 events. These measurements do not establish deployed capacity or sustained 3000 RPS.

## AI usage log

| Stage | Assistance |
|---|---|
| Design and implementation | ChatGPT and Codex helped design the service boundaries, generate Spring Boot code and migrations, and reason through reservation races and payment retries. |
| Testing and deployment | AI assisted with Docker and Railway troubleshooting, test scripts, and interpretation of test output. The linked k6 report records the measured results. |
| Documentation | AI helped draft the API instructions, architecture diagrams and submission checklist. |
