# Blinkut Checkout Service

Checkout turns one existing reservation into one order. It coordinates payment and Inventory using an **orchestrated saga**. A saga is a sequence of local commits. Each service owns its own database. If a later step fails, Checkout requests a new action that compensates for an earlier commit.

## Start with the lost response

Suppose Inventory has one unit. Reserving it leaves zero available, one reserved and zero sold. The mock payment succeeds. Inventory commits the sale and sends the reply, but the connection drops.

Checkout sees a timeout. At that point the stock might already be sold. **Keep the order in `CONFIRMING` and retry the same reservation ID.** Inventory returns the stored result under its reservation lock. A retry that sees `CONFIRMED` completes the order without selling again. A retry that sees `EXPIRED` or `RELEASED` starts a refund. Refunding immediately on timeout could give the buyer both the goods and their money back.

A Spring `@Transactional` method can roll back local PostgreSQL changes. It cannot roll back a committed remote HTTP request. Checkout therefore saves the next action before sending it. A worker can recover that action even if the Java process stops.

## The flow

```mermaid
flowchart TD
    A[Check owner and active hold] --> B[Save order and payment job]
    B --> C{Payment result}
    C -->|On time| D[Confirm reservation]
    C -->|Failed or timed out| E[Release reservation]
    D -->|Reply lost| D
    D -->|Confirmed| F[CONFIRMED]
    D -->|Expired or released| G[Refund payment]
    E -->|Reply lost| E
    E -->|Unpaid| H[CANCELLED]
    E -->|Late payment| G
    H -->|Late payment| G
    G --> I[REFUNDED]
```

1. The buyer reserves stock using Inventory. Checkout only receives `reservation_id`. It never reserves that quantity again.
2. Checkout checks a previous key first. Otherwise it asks Inventory whether this buyer owns an active hold. This read cannot extend or guarantee the hold.
3. One transaction writes `checkout_order` in `PENDING_PAYMENT` and its `mock_payment` job. The API returns the order ID immediately. A worker later sends a signed HTTP webhook.
4. Checkout authenticates the exact request bytes and locks the order. The payment event, callback acknowledgement and next action commit together.
5. Another worker leases the next action, commits, calls Inventory outside the transaction, then records the result in a new transaction. The client polls the order. Inventory emits its existing stock events through the Kafka outbox. Catalog consumes these independently.

### States to look for

| Order state | Meaning and next action |
| --- | --- |
| `PENDING_PAYMENT` | Await a signed callback until the database deadline. |
| `CONFIRMING` | An on-time payment succeeded. Retry confirm on unknown outcomes even after the payment deadline. |
| `CONFIRMED` | Payment succeeded and Inventory reported a committed sale. |
| `RELEASING` | Payment failed or timed out. Repeat release until the stock outcome is known. |
| `RELEASING_PAID` | Success arrived after the deadline or during release. Finish release, then refund. |
| `CANCELLED` | No payment success recorded and stock returned. A later valid success still triggers a refund. |
| `REFUND_PENDING` | Payment succeeded but Inventory could not sell the hold. The refund job is durable. |
| `REFUNDED` | The simulated refund timestamp and the final order state were committed together. |
| `REVIEW_REQUIRED` | Inventory unexpectedly returned a committed sale during release. Inspect both records before taking action. |

## Run locally on Windows

Use the combined archive. Extract it into an empty directory. Keep `inventory-service`, `catalog-service` and `checkout-service` together under `Blunkut_Backend`. Open PowerShell in `checkout-service`. Use Docker Desktop with Linux containers and Compose supporting nested `include`. Stop any previous copy running on these ports.

**Use isolated test data.** Evaluation setup can reset stock without login. The webhook secret below is the public test secret from the brief. Anyone who knows it can sign test callbacks. Use a private key in a real deployment, block public access to `/internal/**` and use TLS between services. Keep credentials out of source control.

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
$env:CHECKOUT_JWT_ISSUER = "blinkut-eval"
$env:CATALOG_JWT_ISSUER = "blinkut-eval"
$env:PAYMENT_WEBHOOK_SECRET = "whsec_aiopen_r2_test"
docker compose up -d
docker compose logs -f app checkout catalog
```

Wait for Spring Boot startup, then leave the logs with Ctrl+C. Keep this PowerShell session for the examples. Compose starts Inventory on 8081, Catalog on 8082 and Checkout on 8083. Their independent PostgreSQL databases listen on host ports 5433, 5434 and 5435 respectively. The stack also includes Kafka, its topic setup and Redis. The Maven containers download dependencies on first run.

### Try a purchase by hand

Generate fresh evaluation users after upgrading. Older tokens lack the Checkout audience and scope. The following calls assume the default mock settings.

```powershell
$inventory = "http://127.0.0.1:8081"
$checkout = "http://127.0.0.1:8083"
Invoke-RestMethod "$inventory/actuator/health"
Invoke-RestMethod "$checkout/actuator/health"
$product = "P-" + [guid]::NewGuid().ToString("N")
$fixture = @{store_id="S001"; product_id=$product; stock=1; users=1} | ConvertTo-Json
$users = Invoke-RestMethod -Method Post -Uri "$inventory/api/eval/setup" -ContentType "application/json" -Body $fixture
$auth = @{Authorization = "Bearer " + $users.users[0].token}
$item = @{store_id="S001"; product_id=$product; qty=1} | ConvertTo-Json
$hold = Invoke-RestMethod -Method Post -Uri "$inventory/api/cart/reserve" -Headers $auth -ContentType "application/json" -Body $item
$headers = $auth.Clone()
$headers["Idempotency-Key"] = [guid]::NewGuid().ToString()
$payload = @{reservation_id=$hold.reservation_id} | ConvertTo-Json
$order = Invoke-RestMethod -Method Post -Uri "$checkout/api/checkout" -Headers $headers -ContentType "application/json" -Body $payload
$order
Start-Sleep -Seconds 3
Invoke-RestMethod -Uri "$checkout/api/orders/$($order.id)" -Headers $auth
$retry = Invoke-RestMethod -Method Post -Uri "$checkout/api/checkout" -Headers $headers -ContentType "application/json" -Body $payload
$retry.id -eq $order.id
```

The first response normally shows `PENDING_PAYMENT`. Repeat GET until `CONFIRMED`. The comparison should print `True`. Reusing the key for another reservation or another key for this reservation returns HTTP 409. The GET endpoint returns 404 to a different buyer.

### Repeat the automated checks

```powershell
docker compose --profile test run --rm checkout-tests
docker compose --profile test run --rm tests
python smoke_test.py
```

The Java suites use separate test schemas. The Checkout suites truncate their four test tables in `checkout_test` and `checkout_outbox_test`. The optional Python 3.9+ smoke test uses the public APIs, generates a fresh one-unit evaluation fixture and issues 24 checkout attempts with the same key. It checks buyer isolation, order ID reuse and stock after settlement. A successful reservation used to verify returned stock expires automatically.

To exercise compensation, change the variables in the same session, run `docker compose up -d checkout` and wait for Checkout to become healthy after **each** configuration change. The settings affect new orders.

| Scenario | PowerShell settings | Verification |
| --- | --- | --- |
| Decline every payment | `$env:CHECKOUT_MOCK_FAILURE_PERCENT = "100"` | `python smoke_test.py --expect CANCELLED` |
| Delayed success after timeout | Set failure percentage back to `"0"`, then set `$env:CHECKOUT_PAYMENT_TIMEOUT = "2s"` and `$env:CHECKOUT_MOCK_DELAY = "4s"` | `python smoke_test.py --expect REFUNDED` |
| Missing callback | `$env:CHECKOUT_MOCK_CALLBACKS = "false"` with a two-second timeout | `python smoke_test.py --expect CANCELLED` |

For intermittent failures choose a percentage between 1 and 99. Defaults are 0% failure, callbacks enabled, one-second mock delay and two-minute payment timeout. Inventory independently enforces its five-minute hold from the original reservation. Restore those values and recreate Checkout for a regular run. Use `docker compose down` to stop the stack while keeping the data volumes.

## API and payment event

The Checkout OpenAPI document describes the three public endpoints and the `PaymentEvent` body. The Inventory OpenAPI document covers evaluation, reservation and private settlement commands. Configure the gateway to route each path to its owner in a deployment. Local examples call the services directly.

| Method and route | Authentication | Important behavior |
| --- | --- | --- |
| `POST /api/checkout` | Buyer JWT and one `Idempotency-Key` | Body contains `reservation_id`. The response contains `id` and `status`. |
| `GET /api/orders/{id}` | Buyer JWT | Only the original buyer may read the order. |
| `POST /api/payments/webhook` | `X-Signature` | Verifies a callback before parsing the body. Returns 200 after the transaction commits. |
| `POST /internal/reservations/{id}/{action}` | Private `X-Checkout-Key` | Inventory accepts `check`, `confirm` and `release` with the original buyer ID. |

The brief specifies a signature but leaves the payment payload open. This implementation uses one payment identity per order. Each outcome event has a stable UUID independent of its delivery attempts.

```json
{"event_id":"16d47237-9cb3-4eac-be11-ba6ada8b1cab","order_id":"d9479cff-50ba-4948-9491-ccbb56d01600","status":"SUCCESS"}
```

All three fields are required. The status is `SUCCESS` or `FAILED`. The sender computes `t=<unix seconds>,v1=<hex HMAC-SHA256(secret, t + "." + raw body)>`. The verifier accepts 300 seconds of clock skew. Keep the UTF-8 body bytes unchanged. Retries use the original event ID and a fresh signature. Event ID reuse with a different order or outcome returns 409. A fresh event ID carrying another success cannot trigger another sale. A later failure cannot undo an accepted success.

## How Hibernate and PostgreSQL protect the saga

| Table | Role and relationship |
| --- | --- |
| `checkout_order` | One row per unique `reservation_id`. The unique pair `(buyer, request_key)` protects retries. No cross-service foreign key. |
| `mock_payment` | One-to-one with an order using its primary key. Stores the outcome and next delivery time in the order creation transaction. This is the mock callback outbox. |
| `payment_event` | Many received events may refer to one order. A unique event ID protects against duplicate deliveries. This is the webhook inbox. |

- PostgreSQL `INSERT ... ON CONFLICT DO NOTHING` selects the winning checkout. A new read under `READ COMMITTED` retrieves its ID. Customer retries skip Inventory if the original key is already stored.
- Each webhook, settlement result or refund locks its order row using Hibernate `PESSIMISTIC_WRITE`. The order lock serializes concurrent transitions. A stale result is ignored if the action changed while the worker was calling Inventory.
- Workers claim up to 16 due rows using `FOR UPDATE SKIP LOCKED`. The five-second lease is committed before sending requests with a two-second HTTP timeout. A stopped worker leaves recoverable work. Several replicas can share the queue. Each loop drains up to 32 batches per pass using bounded groups of Java 21 virtual threads.
- A callback and a payment timeout may race. The database clock after acquiring the order lock determines whether the payment arrived on time. A late success always follows the compensation path. A prior on-time success keeps confirming even if the payment deadline has since passed.
- Inventory never trusts an old availability snapshot from Catalog. Its own reservation lock, counter updates and existing outbox decide the final sale.

## Source guide

Start with `CheckoutSaga.java`, then follow `CheckoutOrder.java` and `CheckoutStore.java`.

| Files | What they do together |
| --- | --- |
| `pom.xml`, `.gitignore`, `compose.yaml` | Java 21 and Spring Boot dependencies, local file exclusions and service wiring. |
| `CheckoutApplication.java`, `application.properties` | Start scheduling, create a shared HTTP client and configure ports, keys, database and timings. |
| `SecurityConfig.java`, `CheckoutController.java` | Validate buyer tokens, enforce scope, map requests, authenticate webhooks and return order views. |
| `CheckoutSaga.java`, `InventoryClient.java` | Coordinate admission, confirmation, release and refund. Only the client sends private Inventory commands. |
| `V1__checkout.sql`, `CheckoutOrder.java`, `CheckoutStore.java` | Flyway creates the tables. The entity defines valid transitions. The store owns transaction boundaries, uniqueness and row locks. |
| `MockPayment.java`, `PaymentEvent.java`, `WebhookSignature.java` | Persist the mock job, define the event body and sign or verify the raw payload. |
| `SagaWorker.java` | Claim callbacks and settlement work, then invoke the signer and saga outside the database transaction. |
| `CheckoutSagaTest.java`, `smoke_test.py` | Test the state machine, HTTP validation, races and recovery locally, then exercise the running services together. |
| `openapi.yaml`, `README.md` | Define API contracts and explain the design and local tests. |

Inventory adds `SettlementController.java` and an owner-aware check in `ReservationService.java`. Its `SecurityConfig.java` and `compose.yaml` protect these actions with a separate credential. `EvaluationService.java` includes the Checkout audience and scope. `EvaluationApiTest.java`, Inventory's OpenAPI document and README cover those changes. Catalog's source is unchanged.

## Order event outbox

After settlement, `CheckoutStore` calls `OrderOutboxStore.append` while holding the order lock.
Flyway creates `order_outbox` in `V2__order_outbox.sql`. Hibernate joins the existing transaction.
The versioned JSON payload in `OrderEvent.java` captures the original outcome. The relay never
reconstructs it from a later state. A rollback removes both the outcome and the event.

| Order transition | Kafka event |
| --- | --- |
| Confirmed after payment | `OrderConfirmed` |
| Stock released or expired following failed or missing payment | `OrderCancelled` |
| Mock refund completed | `OrderRefunded` |

A paid hold that expires can produce a refund directly. A late payment on a cancelled order
produces a second event with sequence 2. Pending payment, retries and review states do not notify buyers.
The first event for an order under this migration starts at sequence 1. Existing orders are not backfilled.

`OrderOutboxPublisher` sends the immutable payload to `blinkut.orders.v1` keyed by order UUID.
The contract for all three outcomes is in `order-event-v1.schema.json`. Batches contain up to 200
distinct orders. A pending earlier event blocks only its own order. The publisher leases rows
for 60 seconds using `SKIP LOCKED` and waits for broker acknowledgements outside the database
transaction. A failed batch retries with backoff from one to sixty seconds. A crash can repeat an
acknowledged event. The notification worker deduplicates using the original event ID.
Keep the outbox history for the lifetime of the order because it supplies the next sequence.

Compose provisions the topic and enables `CHECKOUT_OUTBOX_ENABLED=true`. A standalone JVM defaults
to recording without publishing. Set that flag plus `KAFKA_BOOTSTRAP_SERVERS` to start the relay.
Start the full development stack from the sibling `notification-worker` directory to include the buyer inbox.
`OrderOutboxTest.java` covers rollback, concurrent ownership, failure, stable retry IDs and Kafka ordering.

## Limits of this checkpoint

Payment capture and refunds are simulated locally. The callback is an actual HTTP request. A real payment provider needs its own idempotency contract, refund acknowledgement and reconciliation. Real-money integration, a public gateway and a deployment benchmark remain outside this checkpoint. Prolonged settlement errors keep retrying. Operators should investigate persistent retries or `REVIEW_REQUIRED` orders. The smoke test verifies behavior under duplicate requests and makes no throughput claim.
