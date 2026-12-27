# Blinkut spike protection · M5

The Spring Boot gateway listens on **port 8080**. Clients use the same paths, bearer tokens and request bodies as before. The gateway decides how much work can reach each service. Inventory remains the only service that decides whether stock can be reserved.

## Follow a reservation

Imagine that 100 buyers arrive at once for the same product in one store. The example below uses a small burst setting so the order of admission is easy to observe.

```mermaid
flowchart TD
    A[Authenticate buyer] --> B{Free reservation slot?}
    B -->|No| R[429 with Retry-After]
    B -->|Yes| C{Buyer token available?}
    C -->|No| R
    C -->|Yes| D{Flash product?}
    D -->|No| I[Inventory transaction]
    D -->|Yes| E{Product capacity available for this buyer?}
    E -->|Yes| I
    E -->|No| F[Keep one queue position per buyer]
    F --> R
    I -->|Stock available| G[200 reservation ID]
    I -->|Sold out| H[409 SOLD_OUT]
```

1. **Backpressure.** Each route has its own semaphore. `tryAcquire()` rejects excess work immediately. A reservation cannot take a Catalog, order polling or webhook slot. The gateway releases the slot in `finally`, including on timeouts.
2. **Buyer rate limiting.** A Redis token bucket accepts an initial burst, then replenishes tokens continuously. With rate 5 and burst 10, ten attempts can pass immediately when full, then one additional attempt earns capacity every 200 ms. All replicas use the same route and authenticated subject as the key.
3. **Waiting room.** Flash products also share a second bucket for each store and product. A Redis sorted set stores the order of arrival. The buyer's JWT subject identifies their place. A repeated request updates its expiry without allocating another position. No thread or HTTP connection waits in line.
4. **Admission.** With one available token only the first buyer may enter. With three tokens any of the first three can enter, preserving enough tokens for earlier positions. This lets several requests proceed concurrently. Actual completion order can differ. New arrivals cannot spend capacity owed to earlier waiters.
5. **Stock check.** An admitted request reaches the existing Inventory transaction and its independent concurrency guard. A waiting position grants no stock or extension of a reservation TTL.

The Lua script uses the Redis clock, integer token balances and atomic updates. A regular bucket and a flash bucket are evaluated in separate calls. Waiting-room polls count against the buyer's request budget. The queue, deadlines and product bucket share a Redis Cluster hash tag. Each call removes up to 128 expired entries plus the caller's stale position. Idle keys expire. For fixed-store reservations the queue limit is per store and product.

## Start on Windows

Extract the combined archive and keep the service and observability folders together under `Blunkut_Backend`. Open PowerShell in `api-gateway`. Use Docker Desktop with Linux containers and a Compose version supporting nested includes. Stop any older stack using the same ports. The first start downloads Maven dependencies and images.

**Local evaluation only.** The setup route can reset stock without authentication. Use isolated data and keep it disabled outside evaluation. The webhook test secret is public. Use independent production credentials, protected networks and TLS outside local development.

```powershell
function New-BlinkutSecret {
    $bytes = New-Object byte[] 32
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    [Convert]::ToBase64String($bytes)
}
$env:INVENTORY_JWT_SECRET_BASE64 = New-BlinkutSecret
$env:INVENTORY_CHECKOUT_KEY = New-BlinkutSecret
$env:INVENTORY_EVAL_ENABLED = "true"
$env:CATALOG_JWT_ISSUER = "blinkut-eval"
$env:CHECKOUT_JWT_ISSUER = "blinkut-eval"
$env:NOTIFICATIONS_JWT_ISSUER = "blinkut-eval"
$env:PAYMENT_WEBHOOK_SECRET = "whsec_aiopen_r2_test"
$env:INVENTORY_OUTBOX_ENABLED = "true"
$env:CHECKOUT_OUTBOX_ENABLED = "true"
$env:CHECKOUT_MOCK_CALLBACKS = "true"
$env:CHECKOUT_MOCK_FAILURE_PERCENT = "0"
$env:CHECKOUT_MOCK_DELAY = "1s"
$env:CHECKOUT_PAYMENT_TIMEOUT = "2m"
$env:FLASH_PRODUCTS = "HOT"
$env:FLASH_RATE = "1"
$env:FLASH_BURST = "1"
docker compose up -d
docker compose logs -f gateway app catalog checkout notifications
```

Wait for the five applications to start and for Kafka partitions to be assigned. Press Ctrl+C to leave the log viewer. Keep the same shell for later Compose commands. Topic initialization containers should exit successfully.

```powershell
Invoke-RestMethod "http://127.0.0.1:8080/actuator/health"
python smoke_test.py --queue --burst
```

Python 3.9+ and the standard library are sufficient. The first check creates two buyers and one unit. The first buyer reserves it. The second gets position 1 and retries after one second. Inventory then returns 409. The script checks checkout replay, payment confirmation, Catalog invalidation and the first buyer's inbox. The optional burst creates a separate regular product with eight units for 64 buyers. Reservations used for the burst expire automatically.

The one-per-second configuration is for demonstrating the queue. Restore the starting limits before broader testing.

```powershell
$env:FLASH_PRODUCTS = "*"
$env:FLASH_RATE = "100"
$env:FLASH_BURST = "100"
docker compose up -d gateway
```

To stop the stack while keeping the data volumes, use `docker compose down`.

## Nearest-store fulfillment

Use this option when the buyer supplies a delivery location. After starting the isolated evaluation stack above, run the following check from the gateway folder.

```powershell
python nearest_store_test.py
```

The script creates two stores with a unique product and the following inventory.

| Store | Initial units | What happens |
| --- | ---: | --- |
| A, closer | 1 | Fulfills the second order for one unit |
| B, farther | 2 | Fulfills the first order for two units |

Both orders pass through the gateway, signed mock payment and confirmation. The check also verifies hold retries, Catalog updates, two notifications and HTTP 409 after sellout. It uses the existing `smoke_test.py` HTTP helpers.

In Postman, use `POST http://127.0.0.1:8080/api/cart/reserve/nearest` with a buyer bearer token and a new `Idempotency-Key`. Seed the product with store coordinates first, as described in the [Inventory guide](../inventory-service/README.md#nearest-store-reservation).

```json
{"product_id":"P001","qty":2,"location":{"latitude":18.5204,"longitude":73.8567}}
```

A success includes both `store_id` and `reservation_id`. Send only `reservation_id` to checkout. Repeat a timed-out reservation with its original key and payload. Respect `Retry-After` on 429s.

`GatewayController` forwards both reservation paths through the same per-buyer rate limiter and in-flight semaphore. `SecurityConfig` requires the same audience and scope. For flash sales, `AdmissionControl` assigns one separate nearest-store waiting room per product because Inventory chooses the store after admission. All delivery points compete for that product's nearest-store budget. Fixed-store queues remain independent. Both paths can send traffic to the same stock row, so tune limits for their combined load. Redis keys contain no coordinates.

## Restock suggestions

Use `GET /api/stores/{storeId}/restock-suggestions` to see confirmed sales, units per hour, available stock and suggested replenishment. The [Catalog guide](../catalog-service/README.md#restock-suggestions-from-sales-velocity) explains the formula, configurable windows and how to rebuild historical sales on upgrade.

Start the local evaluation stack using the PowerShell instructions above. Keep successful mock payments enabled. From the same shell in `api-gateway`, run the following command.

```powershell
python restock_test.py
```

The script creates a unique local test store with five units, checks that a buyer is denied access, reserves three units and verifies that the hold does not count as a sale. It then checks out, waits for confirmation and verifies the forecast after an idempotent retry. Under the default policy, it should recommend four units. Reuse the printed store ID with `python restock_test.py --store STORE_ID` to read the report without creating new test data.

For this isolated test, the script signs a five-minute operator token in memory using the evaluation secret already in your environment. It only calls the local gateway. Never distribute the signing key to staff or embed it in a buyer application. A deployed operator should obtain a token from the trusted identity provider with audience `blinkut-catalog` and scope `restock:read`. The setup endpoint continues to issue buyer tokens only.

The gateway and Catalog both check the permission. `GatewaySettings.java` and `application.properties` configure a separate RESTOCK route. `GatewayController.java` forwards it to Catalog. `AdmissionControl.java` enforces operator-specific limits and returns 429 with Retry-After when admission Redis is unavailable. Buyer catalog reads retain their own capacity. Both gateway tests and full-stack tests use these paths. The two test scripts share HTTP helpers in `smoke_test.py`.

## Client contract

Import the self-contained gateway OpenAPI document in Postman. Use `http://127.0.0.1:8080` for all nine routes. The router only forwards listed public paths. Internal inventory settlement paths are denied. The gateway passes the allowed bearer credential, idempotency key, correlation ID and payment signature as applicable. A caller cannot supply a trusted buyer identity or private service credential through a custom header.

| Public route | Authorization | Rate / burst | In flight per gateway | Upstream deadline |
| --- | --- | ---: | ---: | ---: |
| POST /api/cart/reserve | inventory:reserve | 5 / 10 | 24 | 3 s |
| POST /api/cart/reserve/nearest | inventory:reserve | shared with reserve | shared with reserve | 3 s |
| POST /api/checkout | checkout:order | 3 / 6 | 48 | 4 s |
| GET /api/stores/{storeId}/products | catalog:read | 20 / 40 | 128 | 2 s |
| GET /api/stores/{storeId}/restock-suggestions | restock:read | 2 / 4 | 4 | 4 s |
| GET /api/orders/{id} | checkout:order | 10 / 20 | 48 | 2 s |
| GET /api/notifications | notifications:read | 5 / 10 | 24 | 2 s |
| POST /api/payments/webhook | Original raw body and X-Signature | 3000 / 3000 | 64 | 3 s |
| POST /api/eval/setup | Evaluation flag required | 1 / 3 | 1 | 60 s |

Rate is requests per second. Burst is the maximum accumulated request tokens. These are starting settings for local experiments. Buyer routes validate the JWT signature, issuer, scope and destination audience. Setup and webhook each use a separate aggregate bucket. Checkout verifies the webhook signature over the unchanged bytes. POST bodies over 8192 bytes receive 413.

A queued request returns HTTP 429 and `Retry-After: 1` with the following JSON.

```json
{"code":"WAITING_ROOM","position":1}
```

| Response | Client action |
| --- | --- |
| 429 WAITING_ROOM | Wait at least the indicated seconds, then POST the same request with the original buyer and key. Poll before the idle TTL expires. |
| 429 WAITING_ROOM_FULL | No position allocated. Back off and retry with jitter. |
| 429 RATE_LIMITED | The route bucket is empty. Wait before trying again. |
| 429 OVERLOADED | A local gateway or Inventory concurrency limit was reached. Respect Retry-After. |
| 429 ADMISSION_UNAVAILABLE | Shared admission state is unavailable. Retry after the delay. |
| 409 SOLD_OUT | Inventory checked stock and rejected the requested quantity. Stop polling. |
| 502 or 504 | The operation may have committed. Reuse the same key to reconcile. |

Checkout requires `Idempotency-Key`. Reservation keys remain optional for compatibility, but supplying a unique key for each purchase attempt makes a lost response safe to retry. The gateway never automatically repeats a business operation. A retry without a reservation key can create another hold. A place belongs to the buyer and product, so changing the key never creates extra queue positions.

## Configuration and failure boundaries

- `FLASH_PRODUCTS` accepts comma-separated product IDs. The default `*` protects every product during the sale. Set an explicit list to exempt ordinary products. `FLASH_RATE` and `FLASH_BURST` both default to 100 per store and product. Each request consumes one admission regardless of quantity.
- `QUEUE_CAPACITY` defaults to 5000 waiting buyers per queue. Fixed-store requests use one queue per store and product. Nearest-store requests use one separate queue per product. `QUEUE_TTL_SECONDS` defaults to 15 seconds of inactivity. A poll rejected before reaching the room cannot renew the position.
- `RESERVE_RATE`, `RESERVE_BURST`, `RESERVE_MAX_IN_FLIGHT`, `CHECKOUT_RATE`, `CHECKOUT_BURST` and `CHECKOUT_MAX_IN_FLIGHT` override the corresponding defaults in Compose. Keep settings consistent across replicas. Adding gateway replicas increases total local in-flight capacity. The Redis buckets remain shared.
- Admission Redis uses host port 6380, 256 MB with `noeviction` and append-only persistence. Catalog uses its own evictable Redis on port 6379. The gateway caps pending Redis commands and backs off for one second after a Redis failure. New reservations, checkout, restock reports and evaluation requests are shed. Product listings, status, inbox and signed callback traffic retain local concurrency protection. A single Redis instance can still fail. Restart or failover can lose recent queue state. Stock safety remains in Inventory.
- Each upstream route has a separate HTTP client. An in-flight cap limits calls from this replica. A timed-out upstream may keep processing until its own deadline. The original Inventory semaphore and database constraints remain necessary.
- Catalog serves its own PostgreSQL projection. Concurrent cache misses on one replica share a database read for the same store and Redis token. After Kafka commits a new version, invalidation removes that token. A subsequent read starts a new load even if the old query is still running. A stale fill cannot overwrite the newer value. The two-second TTL bounds cache lifetime. Kafka lag is separate.
- Use the gateway as the only ingress in deployment. The existing service ports remain bound to loopback for local debugging and bypass gateway policy when called directly. Keep the downstream services and Redis private in deployment. The local HS256 configuration shares the evaluation signing key. Keep evaluation disabled by default.
- Micrometer counters `gateway.rejected` and `gateway.redis.degraded` use bounded route and reason labels. Only the health endpoint is public. Health describes the gateway process and does not certify every upstream is ready.

## Code map

| Files | Responsibility |
| --- | --- |
| `GatewayApplication.java`, `GatewaySettings.java` | Start Spring Boot, bound the Redis command queue and validate per-route settings. |
| `SecurityConfig.java` | Check the signed JWT and route permissions before using a buyer's budget. |
| `GatewayController.java` | Allowlist nine routes, validate reservation fields, enforce semaphores and return retry responses. |
| `AdmissionControl.java`, `admit.lua` | Build buyer and product keys, execute atomic Redis operations, return queue positions and handle outages. |
| `UpstreamClient.java` | Forward allowed headers, preserve body bytes and downstream status codes, enforce deadlines. |
| `application.properties`, `compose.yaml`, `pom.xml`, `.gitignore` | Define limits, service addresses, the dedicated Redis, the Java 21 build and exclusions. |
| `AdmissionControlTest.java`, `GatewayHttpTest.java` | Test distributed budgets, expiry, fairness, concurrency, security, retries, timeouts and slow writes. |
| `smoke_test.py`, `openapi.yaml`, `README.md` | Run public API checks, import contracts and follow this guide. |
| Catalog's `CatalogCache.java`, `CatalogIntegrationTest.java` and README | Coalesce cache misses and verify isolation across an invalidation. |

## Verify locally

```powershell
docker compose --profile test run --rm gateway-tests
docker compose --profile test run --rm catalog-tests
```

The gateway tests run against their own Redis and local HTTP test servers. Catalog tests use Redis, PostgreSQL and embedded Kafka. For Maven directly, start a disposable Redis on port 6380, use JDK 21 and run `mvn clean test` from this directory.

Verification for this checkpoint used local JVMs with PostgreSQL, a Kafka broker and two Redis processes. All 12 gateway and 8 Catalog tests passed. Two gateway processes shared queue positions. During a real Inventory row lock, Catalog returned 200 before the lock was released and excess reservations returned 429 with a retry delay. With admission Redis stopped, reads and order polling succeeded while a new reservation received 429. The gateway resumed admission after Redis restarted.

One targeted regular-product run with 64 buyers and eight units returned 8 successful reservations, 16 sold-out responses and 40 overload responses. The database contained eight reserved units and zero remaining stock. A second run with the included smoke test again reserved exactly eight units. Its other 56 responses were 18 sold out and 38 overloaded. The exact 409 and 429 split varies with timing. The Compose configuration and the seven-route OpenAPI document were validated. The Windows and Docker commands were not executed here. A deployed k6, Locust or Gatling run with throughput, p95 and error metrics remains the M6 step.

## Nearest-store verification

The local regression run passed 65 Inventory tests and 16 gateway tests. With 40 simultaneous buyers requesting one unit each, four units were held at the nearer store and three at the farther store. The remaining 33 requests encountered insufficient stock. A second test sent 16 simultaneous retries under the same key and created one hold.

A full-stack run used the five Spring Boot applications with PostgreSQL, Kafka and separate Redis processes. The two-store script confirmed both purchases and delivered two inbox messages. Database reconciliation found one sold unit at A and two at B, with zero units left available or reserved. Inventory emitted two seed, two reservation and two confirmation events. The existing explicit-store waiting-room flow also passed. These checks cover correctness on a local stack. Deployment throughput remains to be measured in M6.
