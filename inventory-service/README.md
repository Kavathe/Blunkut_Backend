# Blinkut inventory service

## Run on Windows with Docker Desktop

Use Linux containers. Extract the ZIP into an empty folder. Open PowerShell
inside `inventory-service`, beside `compose.yaml` and `pom.xml`. Keep the same
terminal open for the examples. The first run downloads images and dependencies.

**Use a disposable, isolated evaluation database.** When enabled, the public
setup endpoint can replace stock and issue buyer credentials without a login.
Keep it disabled on live services. The Compose ports bind to localhost.

### Start a local evaluation run

Generate a random 256-bit signing key. All replicas of one environment must use
the same key. Keep it out of source control, clients, screenshots and logs.

```powershell
$bytes = New-Object byte[] 32
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
$rng.GetBytes($bytes)
$rng.Dispose()
$env:INVENTORY_JWT_SECRET_BASE64 = [Convert]::ToBase64String($bytes)
$env:INVENTORY_EVAL_ENABLED = "true"
docker compose up -d
docker compose logs -f app
```

Wait for `Started InventoryApplication` and press Ctrl+C. The app, PostgreSQL and Kafka
use host ports 8081, 5433 and 9092. The web service requires a Base64-encoded
secret containing at least 32 random bytes and fails to start without one.

```powershell
$base = "http://localhost:8081"
Invoke-RestMethod "$base/actuator/health"
docker compose run --rm tests
```

Look for `UP` and 54 passing tests. Tests configure their own keys and use the
`inventory_test`, `inventory_worker_test`, `inventory_schedule_test` and
`inventory_outbox_test` schemas.
The lock tests require at least two connections. The deliberate outbox and
server-failure tests log expected exceptions.

### Seed stock and get two users

Import `openapi.yaml` into Postman or run this PowerShell example. Use a fresh
product on each run. The setup call needs no Authorization header.

```powershell
$product = "P-" + [guid]::NewGuid().ToString("N")
$fixture = @{store_id="S001"; product_id=$product; stock=2; users=2} | ConvertTo-Json
$setup = Invoke-RestMethod -Method Post -Uri "$base/api/eval/setup" -ContentType "application/json" -Body $fixture
$setup.users | Select-Object id
```

`POST /api/eval/setup` accepts a nonnegative 32-bit stock count and a user count
of 1 to 50,000. Both identifiers are nonblank strings up to 64 characters. Each
call returns a fresh set of UUID buyer identities and signed credentials. No
user table is necessary for these temporary identities. The response has
`Cache-Control: no-store`. The following values illustrate the response shape.

```json
{"users":[{"id":"<buyer-1-uuid>","token":"<jwt-1>"},{"id":"<buyer-2-uuid>","token":"<jwt-2>"}]}
```

A fresh product starts with version 0. Reseeding a settled product replaces
total and available, zeros sold and reserved, and increments the version.
Prior holds, request keys and events remain in history. If any units are
reserved, setup returns 409 `ACTIVE_RESERVATIONS` without changing stock.
Use a fresh product or wait for settlement. A setup call creates a new fixture
and does not invalidate earlier tokens or restrict buyers to one product.

### Reserve with both identities

```powershell
$url = "$base/api/cart/reserve"
$headers = @{
  Authorization = "Bearer " + $setup.users[0].token
  "Idempotency-Key" = [guid]::NewGuid().ToString("N")
}
$body = @{store_id="S001"; product_id=$product; qty=1} | ConvertTo-Json
$first = Invoke-RestMethod -Method Post -Uri $url -Headers $headers -ContentType "application/json" -Body $body
$retry = Invoke-RestMethod -Method Post -Uri $url -Headers $headers -ContentType "application/json" -Body $body
$first.reservation_id -eq $retry.reservation_id
$headers.Authorization = "Bearer " + $setup.users[1].token
$second = Invoke-RestMethod -Method Post -Uri $url -Headers $headers -ContentType "application/json" -Body $body
$first.reservation_id -ne $second.reservation_id
docker compose exec -T postgres psql -U inventory -d inventory -c "SELECT available, reserved, version FROM inventory WHERE store_id='S001' AND product_id='$product';"
```

Both comparisons should be `True`. The same user and key replay the first ID.
The other buyer can use the same key independently. Before expiry expect 0
available, 2 reserved and version 2. A new attempt then receives 409 `SOLD_OUT`.

### Authentication and authorization

- Spring Security verifies the HS256 signature, issuer, audience
  `blinkut-inventory`, expiry and nonblank subject. It checks the
  `inventory:reserve` scope before forwarding the request to Spring MVC.
  The buyer is the verified `sub` claim. A custom user header cannot change it.
  Missing or invalid credentials return 401. Insufficient scope returns 403.
- In evaluation mode, the issuer is `blinkut-eval`. The tokens last one hour.
  Evaluation tokens also carry audiences `blinkut-catalog`, `blinkut-checkout` and
  `blinkut-notifications` with scopes `catalog:read`, `checkout:order` and
  `notifications:read`. Generate fresh test users after upgrading.
  A token's lifetime is separate from the five-minute reservation TTL.
  The signing key must never be sent in place of a buyer token.
- With `INVENTORY_EVAL_ENABLED=false` (default), setup is absent and POST returns
  404. The service accepts tokens from issuer `blinkut` only. A trusted external
  issuer must supply such credentials. This project has no production login
  endpoint. Use different databases and keys across environments, distribute
  secrets through a secret manager and use HTTPS outside localhost. Rotating
  the single key invalidates existing credentials.
- The filter chain is stateless. Buyers authenticate with the Authorization header. Sessions and
  form login are not used. Health is public. Other routes are denied unless
  explicitly authorized. The old single-buyer development token has been removed.

To disable local evaluation, change the flag and recreate the app container.
For an actual live environment, use a separate deployment with its own secrets.

```powershell
$env:INVENTORY_EVAL_ENABLED = "false"
docker compose up -d --force-recreate app
```

For Java changes, run `docker compose restart app`. To stop the stack, run
`docker compose down`. The database, Kafka and Maven cache volumes are retained.

### Reservation HTTP contract

`POST /api/cart/reserve` consumes and produces `application/json`. Send
`Authorization: Bearer <token>` and an optional `Idempotency-Key`.

```json
{"store_id":"S001","product_id":"P001","qty":2}
```

```json
{"reservation_id":"4d8eb2e9-b78b-40e3-9cc6-a1a6b82482a9"}
```

| HTTP | Result |
| --- | --- |
| 200 | Original or replayed reservation ID |
| 400 | `VALIDATION_FAILED` for invalid fields or key, `INVALID_JSON` for malformed or ambiguous input |
| 401 | `UNAUTHENTICATED` with a Bearer challenge |
| 403 | `FORBIDDEN` when the token lacks reservation permission |
| 409 | `SOLD_OUT` for unknown stock or insufficient units, `IDEMPOTENCY_CONFLICT` for a changed payload |
| 415 | Unsupported request content type |
| 429 | `OVERLOADED` with `Retry-After: 1` |
| 500 | `INTERNAL_ERROR` without exception details |
| 503 | `SERVICE_UNAVAILABLE` for temporary database failures |

For example, submitting zero units produces a field error.

```json
{"code":"VALIDATION_FAILED","message":"Invalid request.","fields":{"qty":"must be greater than 0"}}
```

### Nearest-store reservation

`POST /api/cart/reserve/nearest` chooses a store during the reservation transaction. Use the same buyer token, `inventory:reserve` scope and optional `Idempotency-Key` as a fixed-store request. The original fixed-store endpoint keeps its request and response unchanged.

```json
{"product_id":"P001","qty":2,"location":{"latitude":18.5204,"longitude":73.8567}}
```

An example success response follows.

```json
{"reservation_id":"4d8eb2e9-b78b-40e3-9cc6-a1a6b82482a9","store_id":"S002"}
```

Pass only `reservation_id` to checkout. The hold already references its selected inventory row. Confirmation, release, expiry and Kafka stock events all use that row.

#### Store coordinates

Flyway V7 adds `store_location(store_id, latitude, longitude)`. One location applies to all products at a store. Coordinates use signed decimal degrees, latitude from −90 to 90 and longitude from −180 to 180. In an isolated evaluation environment, add the optional store location to `POST /api/eval/setup`.

```json
{"store_id":"S002","product_id":"P001","stock":2,"users":1,"location":{"latitude":18.55,"longitude":73.8567}}
```

Setup saves location, inventory and the seed event in one transaction. Omitting the field preserves existing coordinates. A newly seeded store without coordinates can still accept fixed-store requests. An unsuccessful reset cannot move a store. Outside evaluation, provision the store directory through a trusted data import. For example, the following SQL registers one store.

```sql
INSERT INTO store_location (store_id, latitude, longitude)
VALUES ('S002', 18.55, 73.8567)
ON CONFLICT (store_id) DO UPDATE
SET latitude = excluded.latitude, longitude = excluded.longitude;
```

#### Selection and concurrency

1. The service claims the buyer's idempotency key when supplied. A successful retry returns the original hold and store before checking current stock. The original deadline still applies. Changing the product, quantity, delivery point or reservation mode with that key returns HTTP 409 `IDEMPOTENCY_CONFLICT`.
2. `StoreLocationRepository.lockNearest` joins live Inventory to the store directory by store ID. It excludes unmapped stores and requires the entire quantity at a single store. If none qualifies, the transaction rolls back with HTTP 409 `SOLD_OUT`. The failed attempt leaves the key available.
3. The query ranks candidates by the haversine formula for great-circle distance. It sorts on the monotonic part of that formula and breaks equal scores by store ID in PostgreSQL C collation. The product-first index narrows the scan to stores for this product. No PostGIS extension is needed. There is no delivery-radius cutoff, routing by road time or order splitting.
4. `LIMIT 1 FOR UPDATE OF i` locks the chosen stock row. If a competing transaction wins, PostgreSQL rechecks the available quantity after waiting under READ COMMITTED. A now-ineligible row is passed over. A store that becomes eligible after the statement snapshot can be picked by the next request.
5. The original guarded update checks the counter again, then Hibernate persists the reservation and the existing outbox event in the same transaction. A database timeout is a temporary failure. Retry with the original key.

Only keyed nearest requests store a location fingerprint in `reservation_request`. A null fingerprint denotes an explicit-store request. The digest includes the buyer, key and normalized coordinates. Treat it as sensitive metadata. Delivery coordinates are omitted from reservation rows, Kafka events and request logs.

#### Files and relationships

| Files | Responsibility |
| --- | --- |
| `V7__nearest_store.sql`, `StoreLocation.java`, `GeoPoint.java` | Store directory, product-first lookup index and request fingerprint. Hibernate embeds the coordinate pair in each mapped store. |
| `EvaluationController.java`, `EvaluationService.java` | Accept optional store coordinates and seed them atomically. |
| `NearestReserveRequest.java`, `NearestReserveResponse.java`, `ReservationController.java` | Accept a buyer location and return the selected store and hold. Both endpoints share one concurrency cap. |
| `SecurityConfig.java`, `ApiExceptionHandler.java`, `openapi.yaml` | Enforce buyer permissions and document the payloads, status codes and validation. |
| `ReservationService.java`, `ReservationRepository.java`, `StoreLocationRepository.java` | Match retries, lock the nearest eligible row and call the existing stock mutation and outbox code. |
| `NearestStoreTest.java` | PostgreSQL concurrency, nearest choice, date-line distance, retries, invalid input, stock and event rollback. |

Run `mvn -Dtest=NearestStoreTest test` against the isolated development database. The combined archive also includes a full-stack check in `api-gateway/nearest_store_test.py`.

### Follow a request through the code

1. Spring MVC binds the body to `ReserveRequest`. Bean Validation checks
   nonblank identifiers up to 64 characters and a positive 32-bit integer.
   The JSON configuration rejects unknown and repeated properties, trailing
   JSON, fractional quantities and quoted quantities.
2. `ReservationController` asks `ReservationBuyer` for the identity and
   validates the optional key. The controller tries to take one local
   concurrency permit before entering the transactional service.
3. `ReservationService.reserve` replays a saved ID or allocates stock, creates a
   hold and records its event. `ReserveResponse` exposes only the UUID. The
   controller releases the permit on both success and failure.
4. `ApiExceptionHandler` maps errors to `ApiError` using public JSON field
   names. Clients can branch on the code. Retry temporary failures with the
   same key. After an ambiguous timeout without a key, another request could
   duplicate a committed hold.

`inventory.reserve-max-in-flight` defaults to 32 simultaneous service calls per
instance. This is a starting value for load testing. It does not coordinate
per-user rates across replicas or implement a waiting room.

Run the 18 API and security tests separately with the following command.

```powershell
docker compose run --rm tests mvn -B "-Dtest=ReservationApiTest,EvaluationApiTest" test
```

## Run from IntelliJ or Maven instead

Set the signing key and evaluation flag as above in your terminal or IDE run
configuration. With JDK 21 and Maven 3.9, start the database and broker. If the Docker app is
running, first use `docker compose stop app` to free port 8081.

```powershell
docker compose up -d postgres kafka kafka-init
mvn clean test
$env:INVENTORY_OUTBOX_ENABLED = "true"
mvn spring-boot:run
```

For IntelliJ, open `pom.xml` and run `InventoryApplication` instead of the
last command. Stop the local app before starting the containerized app again.

## Package layout

The Spring Boot entry point stays in `com.blinkut.inventory` for component scanning.

| Package | Responsibility |
| --- | --- |
| `security` | Stateless JWT verification, reserve authorization, conditional evaluation signing and JSON access errors |
| `api` | HTTP controller, trusted buyer resolution, request and response DTOs, validation and exception handling |
| `outbox` | PostgreSQL delivery claims, scheduled publisher, event contract and Kafka transactions |
| `entity` | Inventory, composite key, reservation and outbox mappings |
| `repository` | Request keys, conditional JPQL stock allocation, reservation locking and PostgreSQL expiry claims |
| `service` | Reservation lifecycle transactions and the per-replica scheduled expiry worker |

## Database schema and Hibernate relationships

```text
inventory  (store_id, product_id) PK
    1
    |  reservation.store_id + product_id
    *
reservation  id PK, qty, status, expires_at, version
    1
    |  inventory_outbox.reservation_id
    *
inventory_outbox  event_id PK, inventory_version, available, published_at
```

- `InventoryId` is a Java value object. `@EmbeddedId` makes its fields the
  inventory primary key. On the outbox, `@Embedded` stores the same two values
  as event data. The outbox has its own UUID primary key.
- `Reservation.inventory` uses a lazy many-to-one join on both key columns.
  `InventoryOutbox.reservation` uses a lazy many-to-one join by reservation UUID.
  No parent collection or cascade is required. Navigate lazy references inside a
  transaction. This service stores user, store and product IDs locally.
- The original Flyway migration V1 creates the tables. V2 adds a reservation
  version and enforces that each reservation event matches the hold's ID, store, product and
  quantity. The combined unique key on reservation supports that foreign key.
  This design assumes events refer to entire holds. An event for a partial release
  or a restock would need its own quantity semantics or a new event model.
- V2 also indexes unpublished events and guards against negative snapshot counters.
  Flyway will reject inconsistent existing events. Inspect and reconcile any such
  records before retrying the migration. Do not edit an already applied migration.
- V3 adds `reservation_request`. Its primary key is the pair of buyer and request
  key. Its unique foreign key points to one reservation. Existing reservations
  and calls without keys need no request row.
- V4 permits a null reservation only for `InventorySeeded`. Every outbox event
  references an inventory row. The seed SQL writes the stock row and snapshot
  in one statement, signing users before acquiring a stock lock.
- V5 tracks delivery attempts in the same outbox. An unpublished row has a
  `ready_at` timestamp. A claimed row has a `claim_id` until completion or retry.
- `inventory.version` orders stock changes for a store and product.
  `reservation.version` allows Hibernate to detect conflicting entity writes on
  one hold. The conditional inventory update remains responsible for preventing
  reservations above available stock. Version fields alone do not enforce valid
  status transitions or release expired holds.

For example, start at 5 units and reserve 2, then 1. The first event keeps
`available=3` and `inventory_version=1` while live inventory moves to 2 and
version 2. The database checks counter totals per row. The service transaction
coordinates those counters with individual reservations and outbox inserts.

## Follow one transaction

1. Open src/main/resources/db/migration/V1__inventory.sql. Flyway creates the three tables.
   The primary key identifies one product at one store. The inventory counters cannot be
   negative and must sum to total. Hibernate checks the mappings on startup.
2. Open InventoryId and Inventory in src/main/java/com/blinkut/inventory/entity. The embedded
   ID maps both columns. There are no cross-service joins to catalog or customer tables.
3. Read InventoryRepository.tryReserve. The conditional JPQL update moves units from
   available to reserved. A zero row count means that the row is absent or stock is insufficient.
   Because this is a bulk update, the query increments the version explicitly. The repository
   flushes and clears the persistence context so a subsequent read sees fresh state. Use this
   method at the start of a short transaction, since clearing also detaches other entities.
4. Follow ReservationService.reserve. Spring opens a transaction through the service proxy.
   For keyed calls the service claims the key first. Only new requests reach the
   update. Hibernate reads the new stock while PostgreSQL holds the row lock.
   The EntityManager persists a reservation and an unpublished event. Commit makes all
   changes visible together. An unchecked failure rolls back the entire transaction.
5. Read ReservationServiceTest. The concurrency test starts 20 callers at a barrier.
   Each caller enters the service in its own transaction. Database connection pooling can
   limit how many execute SQL simultaneously. The rollback test flushes the SQL to the
   database and then rolls back, showing why flush and commit are separate operations.

## Repository and concurrency control

`ReservationService.reserve` starts a READ COMMITTED transaction when called through
the Spring proxy, or participates in the caller's transaction. New transactions use a
five-second timeout by default. Set `inventory.reservation-timeout-seconds` to tune
it after testing. The timeout covers the database transaction, with enforcement
depending on the transaction manager and driver. It is a separate setting from
the five-minute hold TTL. Existing outer transactions supply their own settings.

`InventoryRepository.tryReserve` requires an existing transaction (MANDATORY).
The row count is the decision. A positive request can update one matching stock row
or none. Missing stock rows and insufficient quantity both mean unavailable.
Database failures, including timeouts, propagate separately. Only the service
coordinates the reservation and event inserts. Use the service for business calls.

The following is equivalent SQL. Hibernate can vary the aliases and bind order.

```sql
UPDATE inventory
SET available = available - :qty,
    reserved = reserved + :qty,
    version = version + 1
WHERE store_id = :store_id AND product_id = :product_id
  AND :qty > 0 AND available >= :qty;
```

The conditional update acquires a row lock for a successful change and retains it
until transaction completion. A second writer that saw the same last unit waits.
When the first commits, PostgreSQL rechecks the condition against zero available
units. When the first rolls back, the second writer can still reserve that unit.
A different store/product pair can proceed independently. The service reads the
updated row under the lock to construct the hold and event. Network calls and
Kafka publication stay outside the transaction.

### Reproduce the lock scenarios

From the folder containing compose.yaml, start the database and run the test class.

```powershell
docker compose up -d --wait postgres
docker compose run --rm tests mvn -B -Dtest=InventoryConcurrencyTest test
```

To see the SQL Hibernate actually emits, enable SQL logging for this run only.

```powershell
docker compose run --rm -e SPRING_JPA_SHOW_SQL=true tests mvn -B -Dtest=InventoryConcurrencyTest test
```

`InventoryConcurrencyTest` opens two PostgreSQL sessions. The first session checks
`pg_blocking_pids` to verify a genuine lock wait before committing or rolling back.
The waiting session uses a test-only local lock timeout so failures cannot block
the test indefinitely. The tests run on a local disposable PostgreSQL database.

| Test | Expected committed result |
| --- | --- |
| Direct repository update without an outer transaction | Spring rejects the call. One unit stays available. |
| A commits while B waits | A owns the one hold and event. B receives StockUnavailable. |
| A rolls back while B waits | B owns the one hold and event. A leaves no stock change. |
| Different stores, same product | Store B commits while A is still open. A then rolls back. |

A conventional read followed by a write can lose updates without version checks.
Managed changes to our versioned entity use optimistic locking. Under heavy
contention, the conditional update avoids a read before each allocation and
the need to retry stale versions just to decide whether stock remains.
Pessimistic locking would acquire the row before performing that check in Java.
The stock row is still a serialization point. Throughput needs a deployment load
test, bounded admission and monitoring of database connection waits.

## Reservation request idempotency

Suppose a buyer reserves two units and the response is lost after commit.
The client generates a key **once per intended reservation** and sends the same
key on every retry. A new purchase attempt needs a fresh key.

```java
InventoryId item = new InventoryId("S001", "P001");
UUID first = service.reserve(item, "buyer-7", 2, "cart-42");
UUID retry = service.reserve(item, "buyer-7", 2, "cart-42");
// first.equals(retry) is true. Only two units are held.
```

| Input | Service outcome |
| --- | --- |
| Three arguments or null key | Fresh attempt each time, preserving existing callers |
| Same buyer, key, store, product and quantity | Original UUID, unchanged deadline and no additional event |
| Same buyer and key, different store, product or quantity | `IdempotencyConflict`, intended for HTTP 409 |
| Different buyer or key | Independent attempt subject to stock availability |
| Blank key or more than 128 UTF-16 code units | `IllegalArgumentException`, intended for HTTP 400 |
| Failed allocation or transaction rollback | No committed key. The next attempt may succeed |

The reserve endpoint passes the optional `Idempotency-Key` header
unchanged and derives the buyer ID from authentication. Keys are case-sensitive.
The required checkout key has a separate scope. Avoid logging keys.

### Two simultaneous attempts

1. `ReservationService` proposes a UUID. `ReservationRepository.claimRequest`
   inserts the buyer, key and UUID using `ON CONFLICT DO NOTHING`. All replicas
   share the same PostgreSQL database and schema.
2. One inserted row allows the stock update. The same UUID goes into
   `Reservation`. The V3 foreign key is checked at commit so Hibernate can
   persist the hold after the key claim. The stock, key, hold and outbox
   event commit or roll back together.
3. A competing insert can wait. If the first transaction rolls back, the waiting
   transaction can take the key. If it commits, zero inserted rows trigger
   `findMatchingRequest` in a separate READ COMMITTED statement so it can see
   the committed reservation. Explicit-store requests compare store, product
   and quantity. Nearest-store requests compare product, quantity and the
   location fingerprint added in V7, then return the original store.
4. A replay skips stock allocation, including when stock is now zero. If a
   wait times out, retry with the same key. Keep callers at READ COMMITTED,
   including outer transactions that call the service.

Key retention follows the reservation record. There is no automatic key
cleanup. Expiry, release and confirmation preserve the mapping. A retry returns
the original ID and never reopens the hold. Checkout must still check its status.
Any future archival policy must preserve keys for the agreed client retry window.

### Run the nine idempotency tests

```powershell
docker compose up -d --wait postgres
docker compose run --rm tests mvn -B -Dtest=ReservationIdempotencyTest test
```

The suite covers lost responses, payload conflicts, buyer isolation, optional
keys, validation, terminal states, sold-out recovery and 20 concurrent callers.
Two tests require PostgreSQL to report a blocked retry before the first
transaction commits or rolls back. Successful duplicate attempts must leave
one allocation, one reservation and one InventoryReserved event.

## Confirm, release and check expiry

The sibling Checkout service calls `SettlementController` over the private network.
Set the same independent random `INVENTORY_CHECKOUT_KEY` on both services. Use
at least 32 random bytes encoded in Base64. An unset key disables access.
Keep these paths off public gateways and use TLS beyond local development.

`POST /internal/reservations/{id}/{action}` takes `X-Checkout-Key` and
`{"buyer":"<verified JWT subject>"}`. The action is `check`, `confirm` or `release`.
The response is `{"status":"ACTIVE"}` or the terminal status. A buyer token alone
cannot authorize these calls. An unknown hold and an ownership mismatch both return 404.

`check` reads the owner and deadline under the reservation lock. It may report
EXPIRED before cleanup has run. This snapshot never extends the TTL, reserves
more stock or guarantees a future confirmation. Each settlement command uses
one transaction in `ReservationService`.

| Call | Active before deadline | Active at or past deadline |
| --- | --- | --- |
| `confirm(id, userId)` | CONFIRMED | EXPIRED |
| `release(id, userId)` | RELEASED | EXPIRED |
| `expireIfDue(id)` | ACTIVE, no change | EXPIRED |

Every call on a terminal hold returns its stored state, even for a conflicting
request. For example, a confirm after release returns RELEASED. Checkout must
inspect the returned state. A successful payment with a RELEASED or EXPIRED
hold requires refund handling by checkout. A database timeout is an unknown
outcome. Retry with the same reservation ID before deciding on compensation.

Confirm and release check the stored owner. A missing reservation and an
incorrect owner produce the same ReservationNotFound exception. The caller must
supply a trusted user ID. expireIfDue is reserved for the internal worker.

### One transaction, two locks

1. `ReservationRepository.lockById` locks the hold. Terminal retries stop here.
2. The service retrieves the composite key from the lazy association and uses a
   pessimistic write lock on the inventory row. Different holds can share that row.
3. Read the PostgreSQL wall clock after acquiring both locks. The hold creation
   time also uses this clock. The deadline is exclusive. A confirm delayed past
   the deadline releases the units even if its request arrived earlier.
4. `Reservation.apply` selects the outcome. `Inventory.settleReserved` consumes
   the stored quantity, moving it from reserved to sold or available.
5. Hibernate flushes both versioned entities before `InventoryOutbox.settled`
   captures the new inventory version and remaining availability. A failed commit
   rolls back the reservation, stock and event together.

For a store with five units, reserving two gives (available 3, reserved 2, sold 0).
Confirmation gives (3, 0, 2). Release or expiry instead gives (5, 0, 0).
Both paths produce exactly one terminal outbox row per successful transition.

### Outbox event contract at this checkpoint

Reservation events describe a whole hold. Seed events describe a stock baseline. The columns below are stored
in `inventory_outbox`. They describe local event records before Kafka publishing.

| Columns | Type and meaning |
| --- | --- |
| event_id, reservation_id | UUID, unique event identity and related hold (null only for seeds) |
| event_type | InventorySeeded, InventoryReserved, InventoryConfirmed, InventoryReleased or InventoryExpired |
| store_id, product_id | Strings identifying the stock row |
| inventory_version | 64-bit stock revision after the change |
| qty, available | Hold quantity and available stock. For seeds both equal the initial available units. |
| occurred_at, published_at | UTC instants. Publication time is null until dispatched |

`InventorySeeded` is an absolute snapshot. Apply it in store/product version
order. Version 0 is valid for a fresh seed. The event contains no JWT or user
list. The V2 composite foreign key still enforces all reservation event links.

### Verify the lifecycle

```powershell
docker compose up -d --wait postgres
docker compose run --rm tests mvn -B -Dtest=ReservationLifecycleTest test
```

The eight new tests cover confirmation and release retries, early and late expiry,
owner validation, rollback, two competing command sequences and two holds sharing
one inventory row. The two race tests require PostgreSQL to report an actual waiter
before the first transaction commits. Nine earlier tests cover the original
reservation and concurrency paths.

## Automatic reservation expiry

Every enabled Inventory Service replica runs `ReservationExpiryWorker.poll()`.
PostgreSQL coordinates ownership. All replicas must connect to the same writable
database and schema. No leader, extra broker or external scheduler is required.

| Property | Development default | Meaning |
| --- | --- | --- |
| `inventory.reservation-ttl` | 5m | Duration of a new hold |
| `inventory.expiry.enabled` | true | Set false to disable polls on one replica |
| `inventory.expiry.batch-size` | 50 | Max attempts per pass per replica, range 1 to 1000 |
| `inventory.expiry.delay-ms` | 1000 | Delay after a completed pass before scheduling the next |
| `inventory.expiry.initial-delay-ms` | 1000 | Startup delay before the first pass |
| `inventory.reservation-timeout-seconds` | 5 | Transaction timeout per attempt, separate from TTL |

### One pass

1. Start a fresh READ COMMITTED transaction for one hold. The claim uses this
   PostgreSQL query with the application's configured Hibernate schema.

   ```sql
   SELECT r.id FROM reservation r
   WHERE r.status = 'ACTIVE' AND r.expires_at <= statement_timestamp()
   ORDER BY r.expires_at, r.id
   LIMIT 1 FOR UPDATE OF r SKIP LOCKED;
   ```

2. If no unlocked hold is due, end the pass. The partial index
   `reservation_expiry_idx` from V1 supports the active expiry range.
3. While the claim is locked, call `ReservationService.expireIfDue(id)`. This
   joins the transaction, rechecks the state and deadline, and obtains the
   inventory lock in the same order used by checkout. A successful transition
   changes ACTIVE to EXPIRED, restores the units and inserts InventoryExpired.
4. Commit before claiming another hold. Continue until the configured attempt
   limit or an empty result. Stock-row contention can still delay settlement.
   The polling interval is not a release-time guarantee. Checkout enforces the
   deadline even while a backlog exists.

### Failure and recovery

If one worker is processing R1, another skips it and can claim R2. A rollback
or a lost database session releases the claim. A subsequent pass can retry R1.
A committed hold has terminal status so another poll cannot release its units
again. A failed ID is logged and excluded for the rest of that pass to allow
other holds through. A scan failure ends the pass. Persistent failures require
operator attention and consume part of the batch budget on each retry.
If deadlines accumulate, check error logs, oldest overdue age and database lock
waits before increasing parallelism. These defaults have not been load tested.

### Run the six expiry tests

```powershell
docker compose up -d --wait postgres
docker compose run --rm tests mvn -B "-Dtest=ReservationExpiryWorkerTest,AutomaticExpiryTest" test
```

The worker test uses separate database sessions to simulate replicas. Its five
cases cover eligibility and repeat polls, the batch bound, skipping a held claim
and recovering after rollback, concurrent polls, and an outbox conflict. The last
test deliberately triggers a unique constraint error and verifies rollback and
retry. Its logged error is expected. The scheduler test uses a 500 ms hold and
100 ms poll delay, without invoking the worker directly. Existing tests disable
the schedule so they can control their own deadlines.

Inspect active overdue holds in the app database with the following query.

```sql
SELECT count(*) AS overdue, statement_timestamp() - min(expires_at) AS oldest_lag
FROM reservation
WHERE status = 'ACTIVE' AND expires_at <= statement_timestamp();
```

## Kafka outbox publisher

The inventory transaction already persists an outbox row with the original
stock change. It can commit during a Kafka outage. The publisher makes a
separate, asynchronous delivery attempt for committed rows. No API request
waits for a Kafka acknowledgment.

### Local broker and topic

Compose starts one Apache Kafka 4.2.2 KRaft node and a one-shot `kafka-init`
container that creates `blinkut.inventory.v1` with 12 partitions, replication
factor 1 and seven days of retention. An exit code of 0 for `kafka-init` is
expected. The app only depends on PostgreSQL. During initial startup an early
delivery can fail and retry after topic creation.

| Setting | Default and purpose |
| --- | --- |
| `INVENTORY_OUTBOX_ENABLED` | True in Compose. False for a standalone app unless explicitly enabled. |
| `KAFKA_BOOTSTRAP_SERVERS` | `kafka:29092` in Compose, `localhost:9092` from the host |
| `inventory.outbox.topic` | `blinkut.inventory.v1`. Provision it before using a separate cluster. |
| `inventory.outbox.batch-size` | Up to 200 events per store/product transaction, allowed range 1 to 1000 |
| `inventory.outbox.delay-ms` | 100 ms after each pass. A pass processes at most 20 batches. |
| `inventory.outbox.initial-delay-ms` | 1000 ms before the first pass |
| `inventory.outbox.lease-seconds` | 60 seconds. Allow enough time for Kafka initialization, sends and commit. |
| `spring.task.scheduling.pool.size` | 2 so expiry can run during a broker timeout |

For local testing the broker uses plaintext and binds its host listener to
localhost. A single node has no replica fault tolerance. For deployment use a
separate secured Kafka cluster, configure replication, in-sync replicas and
retention, and load-test the lag for a hot product before tuning the defaults.
Keep the partition count stable for this version of the topic. Changing it
can move an existing product to another partition.

### Follow one batch

1. `OutboxPublisher.poll` calls `OutboxStore.claim` in a short PostgreSQL
   transaction. V5 adds a claim UUID, attempt counter, next eligible time and
   indexes. Existing unpublished events become eligible automatically.
2. PostgreSQL locks the earliest eligible head of one store/product queue
   with `FOR UPDATE SKIP LOCKED`. The query also checks for **any** unpublished
   lower version, including one under lease or waiting to retry. Competing
   workers can take other products. The selected batch receives one claim
   UUID and a deadline. The transaction returns immutable snapshots ordered
   by inventory version and releases the database connection.
3. `KafkaInventorySink` uses Spring Kafka's local transaction for the batch.
   The producer enables idempotence and `acks=all`. It sends each record under
   the same product key in ascending version order and waits for every send
   and the Kafka commit. Each service process has its own transaction ID prefix.
4. After success, `OutboxStore.published` stamps `published_at` for rows still
   owned by this claim. A failed attempt releases its rows for retry after
   1, 2, 4, 8, 16, 32 and then 60 seconds. A failed pass stops early. Another
   pass can deliver other products. A persistent failure blocks later events
   for the affected product and needs operator attention.
5. If a process dies, a subsequent worker can reclaim the rows after the
   deadline. A stale completion cannot update rows under a new claim UUID.
   PostgreSQL and Kafka have independent commits. A crash after the Kafka
   commit can publish the same event again. This is **at-least-once delivery**.

### Consumer and replay contract

Use `isolation.level=read_committed`. Aborted producer batches must stay
invisible. The Kafka key is the unpadded Base64URL of the UTF-8 store ID,
a period and the unpadded Base64URL of the UTF-8 product ID. All new versions
of one stock row use one partition. Order between different products is
unspecified. The JSON value follows `inventory-event-v1.schema.json`.
The original event ID, timestamp, version and availability survive retries.
There are no user IDs, credentials or delivery metadata in the value.

The future catalog consumer should transactionally record each `event_id`
and replace the availability snapshot only if the received
`inventory_version` is greater than the stored one. Accept version 0 when
no row exists. Commit the consumer offset after the read-model commit.
A late duplicate of an earlier batch must never undo newer stock. Other
consumers that trigger side effects must deduplicate by event ID as well.

For example, a seed of 5, a hold of 2 and its expiry yield versions 0, 1, 2
with absolute availability 5, 3, 5. Confirmation would leave availability at
3 instead. Use a new consumer group starting at the earliest retained offset
to replay. A complete rebuild beyond the retention window needs a baseline
or archived events. Published outbox rows are retained here. Do not reset
their timestamps to replay into a live topic.

### Inspect and test

From PowerShell in the project root, inspect the topic and read committed
events. Run the evaluation and reservation examples above. Press Ctrl+C to
stop the console consumer. Starting it again replays retained events.

```powershell
docker compose ps -a
docker compose exec kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:29092 --describe --topic blinkut.inventory.v1
docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:29092 --topic blinkut.inventory.v1 --from-beginning --isolation-level read_committed --formatter-property print.key=true --formatter-property print.partition=true
```

To exercise broker recovery, first complete setup and confirm the initial
seed was delivered. Stop only the broker, then reserve a unit with a fresh
key. Use an unexpired token and a product with available stock.

```powershell
docker compose stop kafka
$headers["Idempotency-Key"] = [guid]::NewGuid().ToString("N")
Invoke-RestMethod -Method Post -Uri $url -Headers $headers -ContentType "application/json" -Body $body
$inspect = "SELECT inventory_version, event_type, available, attempts, ready_at, published_at FROM inventory_outbox WHERE store_id='S001' AND product_id='$product' ORDER BY inventory_version;"
docker compose exec -T postgres psql -U inventory -d inventory -c $inspect
docker compose start kafka
docker compose logs --tail 20 app
docker compose exec -T postgres psql -U inventory -d inventory -c $inspect
```

The hold should succeed while Kafka is down. Its row stays unpublished.
Wait for broker readiness and the next eligible retry before checking again.
The row should acquire a publication time. Use the console consumer to
verify the event. To prepare a fresh product for this exercise, repeat the
seed step and initialize the URL, headers and body without sending both
reservations from the earlier example.

Run the four publisher tests against PostgreSQL and an embedded Kafka broker.
The tests use the dedicated, disposable `inventory_outbox_test` schema and
clear that schema's outbox between cases. A separately running Kafka service
is unnecessary for the test suite.

```powershell
docker compose run --rm tests mvn -B -Dtest=OutboxPublisherTest test
```

The tests cover all five event types, partition ordering, replay, competing
claims, retry isolation and a simulated crash between the two commits.

## Inspect the actual test rows

```powershell
docker compose exec postgres psql -U inventory -d inventory -c "SELECT store_id, product_id, total, available, reserved, sold, version FROM inventory_test.inventory ORDER BY version DESC;"
```

These five outcomes belong to ReservationServiceTest. The four additional lock tests use store IDs starting with race- or other-.

| Exercise | Available | Reserved | Sold | Version |
| --- | ---: | ---: | ---: | ---: |
| 20 one-unit attempts | 0 | 5 | 0 | 5 |
| Reserve 3, reject another 3, reject negative quantity | 2 | 3 | 0 | 1 |
| Force rollback | 5 | 0 | 0 | 0 |
| Reload relationships after holds of 2 and 1 | 2 | 3 | 0 | 2 |
| Reject changes to an event’s store, product or quantity | 3 | 2 | 0 | 1 |

## Scope

This service implements authenticated reservations and optional evaluation
setup. It validates access tokens and mints them only for isolated evaluation.
The Kafka publisher is enabled in Compose. Catalog and Checkout run as sibling
services. In the combined archive, start the stack from the API Gateway directory
or use the observability directory to include Grafana and Prometheus. The gateway
handles distributed admission and the waiting room.
