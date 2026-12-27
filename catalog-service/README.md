# Blinkut Catalog Service

Inventory accepts reservations on port 8081. Catalog answers
`GET /api/stores/{storeId}/products` on port 8082 from its own PostgreSQL read model.
The two services share a Kafka event contract. Catalog never queries Inventory's
database or makes an HTTP request to Inventory.

## Run both services on Windows

Extract the full archive into an empty directory. Keep `catalog-service` and
`inventory-service` beside each other. Open PowerShell in `catalog-service`.
Use Docker Desktop with Linux containers and Compose supporting `include`.
The Compose configuration includes the sibling Inventory stack and reuses
its project name, ports and volumes. Stop older copies before starting.

**Local evaluation only.** The setup endpoint is unauthenticated and can reset
stock. Use an isolated database. The commands generate a fresh signing key.
Keep this PowerShell session open. Never commit the key or share the tokens.

```powershell
$bytes = New-Object byte[] 32
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
$rng.GetBytes($bytes)
$rng.Dispose()
$env:INVENTORY_JWT_SECRET_BASE64 = [Convert]::ToBase64String($bytes)
$env:INVENTORY_EVAL_ENABLED = "true"
$env:CATALOG_JWT_ISSUER = "blinkut-eval"
$env:CATALOG_GENERATION = "v1"
docker compose up -d
docker compose logs -f app catalog
```

Wait for both Spring applications to start, then press Ctrl+C to leave the log viewer.
The first run downloads images and Maven dependencies. The one-shot `kafka-init`
container should exit successfully. The Kafka group may need a few seconds to join.

| Component | Host port | Purpose |
| --- | ---: | --- |
| Inventory | 8081 | Evaluation setup, writes and outbox |
| Catalog | 8082 | Authenticated product listing and operator reports |
| Inventory PostgreSQL | 5433 | Authoritative counters and reservations |
| Catalog PostgreSQL | 5434 | Projected availability, confirmed sales and event IDs |
| Redis | 6379 | Disposable listing cache |
| Kafka | 9092 | Committed inventory snapshots |

## Follow a stock change

Use a fresh product and fresh tokens from the updated Inventory Service.
Older tokens lack the Catalog audience and scope. In Postman, import this
folder's `openapi.yaml` for GET and the sibling Inventory specification for POST.

```powershell
$write = "http://localhost:8081"
$read = "http://localhost:8082"
Invoke-RestMethod "$write/actuator/health"
Invoke-RestMethod "$read/actuator/health"
$product = "P-" + [guid]::NewGuid().ToString("N")
$fixture = @{store_id="S001"; product_id=$product; stock=5; users=1} | ConvertTo-Json
$setup = Invoke-RestMethod -Method Post -Uri "$write/api/eval/setup" -ContentType "application/json" -Body $fixture
$auth = @{Authorization = "Bearer " + $setup.users[0].token}
$url = "$read/api/stores/S001/products"

function Wait-BlinkutStock([int]$expected) {
    $until = (Get-Date).AddSeconds(45)
    do {
        $listing = Invoke-RestMethod -Uri $url -Headers $auth
        $row = $listing.products | Where-Object { $_.product_id -eq $product }
        if ($null -ne $row -and $row.available -eq $expected) { return $row }
        Start-Sleep -Milliseconds 250
    } while ((Get-Date) -lt $until)
    throw "Expected $expected available units for $product. Check publisher and consumer logs."
}

Wait-BlinkutStock 5
$reserveHeaders = $auth.Clone()
$reserveHeaders["Idempotency-Key"] = [guid]::NewGuid().ToString("N")
$body = @{store_id="S001"; product_id=$product; qty=2} | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri "$write/api/cart/reserve" -Headers $reserveHeaders -ContentType "application/json" -Body $body
Wait-BlinkutStock 3
```

Expect availability 5 at version 0 and 3 at version 1. If the hold expires
after the default five minutes, availability returns to 5 at version 2.
Use a fresh key for a new purchase. Reusing the original key replays the hold.

For a store with only product P001 the GET response might be

```json
{"store_id":"S001","products":[{"product_id":"P001","available":3,"inventory_version":1}]}
```

A store with no projected rows returns 200 and an empty array. Sold-out products
stay visible. Names, prices and images are absent from the current event contract.
A successful GET only shows the last projected snapshot. Inventory's conditional
stock update remains the authority when reserving.

## Restock suggestions from sales velocity

An operator can call `GET /api/stores/{storeId}/restock-suggestions` through the gateway on port 8080. Catalog serves the same path directly on its local port 8082. This endpoint only returns a report. It never changes inventory or places purchase orders.

The operator JWT needs audience `blinkut-catalog`, scope `restock:read`, a nonblank subject, an expiry and the configured issuer. This scope grants access across stores. Grant it to trusted operations staff. Evaluation buyers and callers with only `catalog:read` receive HTTP 403. For a complete local test, start the [gateway stack](../api-gateway/README.md#start-on-windows) and run `python restock_test.py` in the gateway folder.

### Example calculation

A store starts with five packets of tea. A shopper reserves three, leaving two available. During the hold, the report shows zero units sold. Once the shopper pays and Inventory confirms the reservation, three units count as sales.

| Step | Formula | Example |
| --- | --- | --- |
| Confirmed units | Sum confirmed quantities in the lookback window | 3 units |
| Hourly velocity | Units sold × 60 ÷ window minutes | 3 units/hour |
| Target stock | Round up (units sold × cover minutes ÷ window minutes) | 6 units for the next 120 minutes |
| Suggested quantity | Max of zero and target stock minus available stock | 6 − 2 = **4 units** |

```json
{
  "store_id": "S001",
  "as_of": "2026-12-27T14:33:00Z",
  "window_minutes": 60,
  "cover_minutes": 120,
  "products": [
    {
      "product_id": "tea",
      "available": 2,
      "inventory_version": 2,
      "units_sold": 3,
      "units_per_hour": 3.0,
      "target_stock": 6,
      "suggested_qty": 4
    }
  ]
}
```

The report includes all projected products at the requested store. It sorts by suggested quantity descending and breaks ties by product ID. An unknown store returns an empty list. The hourly rate is rounded to four decimal places for display. The target uses exact quantities before rounding up, so a display rounding error cannot cause an extra unit to be suggested.

| Environment variable | Default | Meaning |
| --- | ---: | --- |
| `RESTOCK_WINDOW_MINUTES` | 60 | Count confirmed units in the last hour |
| `RESTOCK_COVER_MINUTES` | 120 | Plan for two hours of demand |

Both values are positive whole minutes up to 10080 (seven days). For a faster-moving sale, the following PowerShell example uses a 30-minute lookback and 45 minutes of coverage. Run from the same Compose directory and shell you used to start the stack.

```powershell
$env:RESTOCK_WINDOW_MINUTES = "30"
$env:RESTOCK_COVER_MINUTES = "45"
docker compose up -d --no-deps --force-recreate catalog
```

### From Kafka record to report

1. Inventory already publishes `blinkut.inventory.v1` using the transactional outbox. Its existing schema and partition key are unchanged. `InventorySnapshot.java` preserves event type, quantity, reservation ID and the original UTC timestamp after validation.
2. In `CatalogProjection.java`, one PostgreSQL statement commits the inbox, sales, seed baselines and latest available stock. Every newly accepted `InventoryConfirmed` contributes its quantity, even if several sales arrive in one batch or a newer stock version has already arrived. Holds, releases and expiries can affect availability but never increase sales.
3. Flyway `V2__restock.sql` creates `catalog_sale` and `catalog_restock_baseline`. The inbox rejects duplicate event IDs. Each sold reservation has a unique ID and each store/product/version can contribute only once. The highest evaluation seed version starts a fresh sales baseline so a late event from an earlier test cannot inflate the report.
4. `ProductRepository.java` uses one Hibernate native query for both availability and confirmed units. A store/time index narrows the scan. It includes sale times strictly after the lower bound and up to and including `as_of`, with no future events. The query runs against Catalog's own database without an Inventory call.
5. `RestockService.java` calculates the forecast. `CatalogController.java` returns it with `Cache-Control: no-store`. The report bypasses the product-listing cache because a sale can leave the time window without another stock event. The existing listing still uses Redis.
6. `CatalogIntegrationTest.java` checks real Kafka deliveries, redelivery, event time, late events, evaluation resets, rollback and authorization. `RestockServiceTest.java` checks rounding, policy bounds, nonnegative quantities and ordering.

### Existing data and limits

- **Upgrading an existing Catalog** applies V2 without dropping products. Previously consumed events have inbox markers without sale quantities. Use the [fresh-generation replay procedure](#failure-checks-and-replay) to reconstruct retained history immediately, or let a full lookback window of new events accumulate. Reusing the previous consumer group alone cannot backfill old sales.
- The rate uses the full configured window. A newly opened or recently reset store has limited history, so the initial estimate may be low. Kafka lag also delays new sales. `as_of` is the query time and does not guarantee the consumer has caught up.
- Available stock already excludes active holds. The heuristic assumes recent sales continue. It cannot measure unmet demand after a stockout, incoming shipments, promotions or delivery lead-time variation. Zero confirmed sales give zero suggested units, even for a sold-out item.
- The query reads a bounded time window. The database retains projected sales until an operator archives or removes them. Plan storage and retention for the longest lookback and replay requirements.

## How CQRS works here

1. Inventory writes stock, reservation and outbox in one transaction. Its publisher
   emits `blinkut.inventory.v1` records. The contract is in the sibling
   `inventory-service/inventory-event-v1.schema.json`.
2. `InventoryListener` reads committed batches of up to 500 records. Two consumer
   threads share the group with other replicas. `InventorySnapshot` validates the
   v1 JSON and checks the store/product Kafka key. Seed, reserve, confirm, release
   and expiry carry absolute availability.
3. `CatalogProjection` uses Hibernate's EntityManager to run one PostgreSQL
   statement for valid snapshots in a batch. A unique `catalog_inbox.event_id`
   handles redelivery. The statement applies only the highest new version per
   product. The conditional upsert rejects older or equal versions already in
   `catalog_product`. Version 0 is valid. Skipping intermediate versions is
   safe for availability because the snapshot carries absolute stock. The sales
   projection processes every new confirmation before reducing stock snapshots.
4. Malformed records are logged and their topic, partition and offset go to
   `catalog_rejected` in the same database transaction. Inspect them in Kafka
   before retention expires. These coordinates do not constitute a payload DLQ.
   A database error rolls back the inbox and projection together. The listener
   retries failed batches and commits Kafka offsets only after successful return.
5. After the transaction commits, the listener invalidates affected stores.
   `CatalogController` reads through `CatalogCache`. On a miss, `ProductRepository`
   uses the Hibernate entity `CatalogProduct` to read one store's sorted products.
   `StoreListing` is the JSON response.
6. Redis keys include the generation and store. A miss creates a short-lived
   token. A Redis Lua script accepts a cache fill only if the token still exists
   and matches. This prevents a previously started read from refilling an
   invalidated cache. The two-second TTL also bounds staleness from a missed
   invalidation after a crash. It does not bound Kafka or publisher lag.
7. On each Catalog replica, concurrent misses for the same store and token
   share one in-flight database read. Invalidation changes the token, so a new
   request never joins the old read after a successful invalidation. The map
   entry is removed after success or failure. This prevents a burst of identical
   queries while keeping different stores independent.

   Redis errors temporarily bypass the cache. The read database remains required
   on misses. A database failure on a miss returns 503.

For product listings, SecurityConfig validates HS256 JWTs with a subject, expiry, configured issuer,
audience `blinkut-catalog` and scope `catalog:read`. Wrong credentials give 401,
missing permission gives 403. The local Compose stack shares the evaluation
secret for both audiences. For a separate deployment set `CATALOG_JWT_SECRET_BASE64`
and `CATALOG_JWT_ISSUER` for the trusted issuer. Keep evaluation disabled outside
isolated runs. Use HTTPS and secured data services in deployment.

## Failure checks and replay

To check independence, run these commands immediately after reserving, while
the token and hold are valid. The service names refer to this Compose project.

```powershell
docker compose stop app
Start-Sleep -Seconds 3
Wait-BlinkutStock 3
docker compose stop redis
Wait-BlinkutStock 3
docker compose start redis
```

The listing remains available from Catalog. Inventory cannot process expiry or
new commands until you restart it. To rebuild without deleting the current model,
choose a never-used generation. This changes the Flyway schema, Hibernate schema,
Kafka group and Redis namespace together. Use lowercase letters, digits and
underscores, start with a letter and limit the name to 32 characters.

```powershell
$previous = $env:CATALOG_GENERATION
$env:CATALOG_GENERATION = "replay_" + (Get-Date -Format "yyyyMMddHHmmss")
docker compose up -d --no-deps --force-recreate catalog
docker compose logs -f catalog
```

Wait for startup and partition assignment, then press Ctrl+C. Inspect the
group until lag is zero, and verify the rebuilt listing.

```powershell
docker compose exec kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server kafka:29092 --describe --group "blinkut-catalog-$env:CATALOG_GENERATION"
Wait-BlinkutStock 3
docker compose start app
```

A new group starts at the earliest retained offset. Local retention is seven
days. If no snapshot for a quiet product remains, the rebuild cannot recover
that product without an archived event or a baseline. This local recreation
can expose empty or incomplete listings during replay. For production, run
a second generation separately, compare lag and listings, then switch traffic.
To reuse the old generation, restore `$env:CATALOG_GENERATION = $previous` and
recreate Catalog. The old group resumes from its own offsets. Do not truncate
the read tables while reusing committed offsets. Old schemas and the inbox are
retained until an operator archives them.

## Tests and shutdown

```powershell
docker compose run --rm catalog-tests
docker compose run --rm tests
docker compose down
```

Catalog tests use real Redis, a dedicated PostgreSQL test schema and embedded
Kafka. They cover duplicate and stale messages, ordering within a batch,
malformed records, rollback, shared cache misses, invalidation races, reads across stores,
and JWT permissions. The second command runs Inventory's suite.

For an IDE run, use JDK 21 and Maven 3.9. Start the dependencies with
`docker compose up -d catalog-db redis postgres kafka kafka-init`. Set
`$env:CATALOG_JWT_SECRET_BASE64 = $env:INVENTORY_JWT_SECRET_BASE64` in addition
to the evaluation settings above. Run `mvn clean test` and `mvn spring-boot:run`
in this directory. In another terminal with the same environment, enable
`INVENTORY_OUTBOX_ENABLED=true` and launch Inventory from its own directory.
