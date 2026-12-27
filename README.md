# Blinkut flash sale backend

## Railway evaluation deployment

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

Run from the repository root in Windows CMD. Replace the example URL with your own authorized Railway evaluation URL. The k6 container runs only the test client. The hosted backend remains available when you turn off your laptop.

```cmd
set "BASE_URL=https://YOUR-DOMAIN.up.railway.app"
curl.exe -fsS "%BASE_URL%/actuator/health"
docker run --rm -v "%cd%/deployment:/tests:ro" -e BASE_URL -e K6_NO_USAGE_REPORT=true grafana/k6:1.2.3 run --quiet /tests/flash.js
```

The script seeds a fresh store with 12 units and 240 distinct buyers at 24 virtual users. Each buyer attempts one unit once. Holders check out and poll the order. Valid sold-out conflicts and throttles with Retry-After are reported separately. Success requires every attempt, exactly 12 holds, 12 confirmations and zero unexpected errors. Oversell counts accepted units above initial stock. HTTP RPS includes setup, polling and payment waits. Use the reported numbers from your own deployment for M6.

For optional local tests use deployment\\run-checks.cmd on Windows with Docker Desktop. It starts a separate Compose project with a slower mock payment, runs flow checks, k6 and timeout checks, then restores callbacks. See deployment/README.md for the lighter inventory lab and Kubernetes. Each service folder contains its own contracts and documentation.

## Local evidence only

The local process run on 27 December 2026 used Java 21, Kafka 4.2.2, PostgreSQL 17, Redis 7.4 and k6 1.2.3. It used a four-second payment delay and tested the waiting room separately on HOT.

| Buyers | VUs | Units | Confirmed | 409 | 429 | HTTP RPS | p95 ms | Unexpected errors | Oversell |
|---|---|---|---|---|---|---|---|---|---|
| 240 | 24 | 12 | 12 | 228 | 0 | 47.289 | 662.346 | 0% | 0 |
| 1000 | 48 | 30 | 30 | 682 | 288 | 106.58 | 924.256 | 0% | 0 |

The larger run reconciled 30 confirmed orders, 30 notifications and 61 published inventory events. A separate worker interruption during an insert recovered one notification after restart. Catalog replay rebuilt 11 products from 119 events. These measurements do not establish deployed capacity or sustained 3000 RPS.
