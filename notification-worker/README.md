# Blinkut Notification Worker

The worker delivers **in-app order notifications**. A buyer reads their inbox through `GET /api/notifications` on port 8084. Saving a row in the worker's PostgreSQL database completes delivery. The project has no email, SMS or push provider and never sends messages outside the local system.

## Why a separate worker?

Suppose Inventory confirms a purchase and the notification database goes offline for two minutes. The customer should still get their order. Checkout commits the confirmed order and its event together. Kafka buffers the event until the worker can deliver it.

The critical failure happens when the worker commits the notification, then crashes before committing the Kafka offset. Kafka delivers the event again. A unique `event_id` makes that second attempt harmless. This gives **at-least-once transport and one durable inbox item per outcome**.

```mermaid
sequenceDiagram
    participant C as Checkout
    participant D as Checkout DB
    participant K as Kafka
    participant W as Notification Worker
    participant N as Inbox DB
    C->>D: Commit order and event together
    C->>D: Lease unpublished events
    C->>K: Publish with order ID as key
    K-->>C: Broker acknowledgement
    C->>D: Mark published
    K->>W: Deliver order event
    W->>N: Insert notification or detect duplicate
    N-->>W: Commit
    W->>K: Commit consumer offset
```

### What a buyer receives

| Checkout event | Customer message | When it is emitted |
| --- | --- | --- |
| `OrderConfirmed` | Your order is confirmed. | Inventory has confirmed an on-time payment. |
| `OrderCancelled` | Your order was cancelled. The reserved stock has been released. | A payment failed or timed out and stock was returned. |
| `OrderRefunded` | Your payment was refunded because the order could not be completed. | The mock refund committed. |

A cancelled order can later receive a successful payment callback. In that case the buyer receives two distinct updates, cancellation followed by refund. A payment that succeeds on time but encounters an expired hold can go straight to refund. Transitional states and repeated callbacks produce no extra messages.

## Run the full stack on Windows

1. Extract the combined archive to an empty directory. Keep all four service directories together under `Blunkut_Backend`.
2. Open PowerShell in `notification-worker`. Use Docker Desktop with Linux containers and Compose supporting nested includes. Stop older local copies using the same ports.
3. Run the commands below in one PowerShell session. The evaluation endpoint can reset stock, so use an isolated development database. The webhook secret is the public evaluation value from the brief. Never reuse it in production.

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
$env:NOTIFICATIONS_JWT_ISSUER = "blinkut-eval"
$env:PAYMENT_WEBHOOK_SECRET = "whsec_aiopen_r2_test"
$env:CHECKOUT_OUTBOX_ENABLED = "true"
$env:CHECKOUT_MOCK_FAILURE_PERCENT = "0"
$env:CHECKOUT_MOCK_CALLBACKS = "true"
$env:CHECKOUT_MOCK_DELAY = "1s"
$env:CHECKOUT_PAYMENT_TIMEOUT = "2m"
docker compose up -d
docker compose logs -f app checkout notifications
```

Allow time for Maven dependencies, Kafka and the Spring applications to start. Leave the log viewer with Ctrl+C. Both `kafka-init` and `orders-init` are expected to exit successfully. Compose reuses the same project name as the other services. Stop the stack with `docker compose down` to preserve the data volumes.

| Service | HTTP port | Host PostgreSQL port |
| --- | ---: | ---: |
| Inventory | 8081 | 5433 |
| Catalog | 8082 | 5434 |
| Checkout | 8083 | 5435 |
| Notifications | 8084 | 5436 |

Kafka uses port 9092 and Redis uses 6379. Only the notification database is accessible to the worker through its configured datasource. The local Kafka broker uses plaintext and one replica. For deployment, use broker access controls, encrypted connections, protected secrets and appropriate replication.

### Place an order and read the inbox

Generate a new evaluation token after upgrading. Older tokens lack the new audience and scope. Run in the same PowerShell session.

```powershell
$stock = "http://127.0.0.1:8081"
$orders = "http://127.0.0.1:8083"
$inbox = "http://127.0.0.1:8084/api/notifications"
$product = "P-" + [guid]::NewGuid().ToString("N")
$fixture = @{store_id="S001"; product_id=$product; stock=1; users=2} | ConvertTo-Json
$people = Invoke-RestMethod -Method Post -Uri "$stock/api/eval/setup" -ContentType "application/json" -Body $fixture
$auth = @{Authorization = "Bearer " + $people.users[0].token}
$item = @{store_id="S001"; product_id=$product; qty=1} | ConvertTo-Json
$hold = Invoke-RestMethod -Method Post -Uri "$stock/api/cart/reserve" -Headers $auth -ContentType "application/json" -Body $item
$headers = $auth.Clone()
$headers["Idempotency-Key"] = [guid]::NewGuid().ToString()
$body = @{reservation_id=$hold.reservation_id} | ConvertTo-Json
$order = Invoke-RestMethod -Method Post -Uri "$orders/api/checkout" -Headers $headers -ContentType "application/json" -Body $body
Start-Sleep -Seconds 4
Invoke-RestMethod -Uri "$orders/api/orders/$($order.id)" -Headers $auth
Invoke-RestMethod -Uri $inbox -Headers $auth | ConvertTo-Json -Depth 5
```

If the worker is joining its Kafka group, repeat the last GET. Delivery is asynchronous. The server derives the buyer from the signed JWT subject, validates the issuer, expiry, audience `blinkut-notifications` and scope `notifications:read`, and returns `Cache-Control: no-store`. A request without a valid token receives 401. A missing scope receives 403.

```json
{
  "notifications": [
    {
      "id": 81,
      "order_id": "c405513f-16f6-4bc5-882d-fad1bc9a18d4",
      "event_type": "OrderConfirmed",
      "message": "Your order is confirmed.",
      "occurred_at": "2026-12-25T14:30:01.012345Z",
      "delivered_at": "2026-12-25T14:30:01.145Z"
    }
  ],
  "next_before": null
}
```

The default page contains 20 items. To continue, request `GET /api/notifications?limit=20&before=81` using the previous page's non-null `next_before`. The maximum page size is 100. The API orders entries by descending inbox ID. The event time records when Checkout reached the outcome, while delivery time records when the worker inserted the message.

## How to test recovery

```powershell
docker compose --profile test run --rm notification-tests
docker compose --profile test run --rm checkout-tests
docker compose --profile test run --rm tests
python smoke_test.py
```

The smoke test needs Python 3.9 or later and only the standard library. It creates two fresh buyers, retries checkout, waits for confirmation and checks that only the first buyer can see the message. The Java tests use isolated PostgreSQL test schemas and embedded Kafka.

**Optional chaos test for the isolated Compose stack only.** This deliberately pauses inbox writes for up to 18 seconds and kills the local `notifications` container. Do not run against a shared environment. Use the default success settings and wait for the Kafka partitions to be assigned first.

```powershell
python smoke_test.py --chaos
```

The script locks the inbox table, starts a real checkout and waits for a notification insert to block. It kills the worker before the insert commits, waits for the lock to expire and restarts the container. After Kafka reassigns the partitions, the buyer should have one confirmation. If the test runner itself is interrupted, use `docker compose start notifications`.

### Verification performed for this checkpoint

| Check | Observed result |
| --- | --- |
| Inventory, Checkout and Notification Java suites | 55, 18 and 7 passed respectively. |
| 24 concurrent deliveries of one event | One insertion and 23 duplicate results. |
| Separate JVMs with Kafka and PostgreSQL | JWT-authorized checkout delivered a confirmation to its buyer. The second buyer had an empty inbox. |
| Worker killed during a blocked PostgreSQL insert | Zero partial rows. After restart the buyer saw one confirmation. |
| Same event deliberately published again | The inbox still contained one copy. |
| Late payment on a cancelled order | The inbox showed a refund and the earlier cancellation. |
| Broken Kafka record followed by a corrected CLI replay | The record was quarantined. Replay recognized the existing delivery and left one item. |

The process-level run used local JVMs, a Kafka broker and separate PostgreSQL databases. The Compose configuration was validated. The Docker-specific chaos wrapper and PowerShell examples were not run in this environment. Deployment load testing remains a separate step.

## Delivery, retries and dead letters

Checkout writes a versioned snapshot to `order_outbox` in its order transaction. The relay publishes to `blinkut.orders.v1`, keyed by order UUID, and marks rows published only after acknowledgement. The contract is in [order-event-v1.schema.json](../checkout-service/order-event-v1.schema.json). Events for one order use increasing `order_sequence` values. For a fixed partition count, the same order key routes to the same partition. The relay blocks later events until earlier ones are acknowledged.

Worker replicas use group `blinkut-notifications-v1`. Each listener processes a record through a separate transactional Spring bean. PostgreSQL enforces unique event IDs, one sequence number per order and one notification of each outcome per order. When a duplicate key arrives, the worker compares the original fields. Reused identifiers with conflicting content are quarantined. A database exception propagates to Kafka for retry. An unavailable database cannot silently lose a message.

The dead-letter queue is a PostgreSQL table. `notification_dead_letter` keeps the original bytes and the topic, partition and offset. Each Kafka position is quarantined once. The consumer advances only after this transaction commits, so an invalid record cannot keep the next valid record waiting forever. Operators should restrict access and set a retention policy because payloads contain buyer IDs.

Inspect metadata without printing customer payloads.

```powershell
docker compose exec -T notification-db psql -U notifications -d notifications -c "SELECT id, topic, partition_id, offset_id, reason, rejected_at FROM notification_dead_letter WHERE replayed_at IS NULL ORDER BY id LIMIT 20"
```

After resolving the cause, substitute the actual ID for `12`. The first command retries the original bytes. The second is an alternative for a malformed record, using a verified corrected event from the Checkout outbox saved as UTF-8 JSON.

```powershell
docker compose run --rm --no-deps notifications mvn -B spring-boot:run "-Dspring-boot.run.arguments=replay 12"
docker compose run --rm --no-deps -v "${PWD}/corrected.json:/tmp/corrected.json:ro" notifications mvn -B spring-boot:run "-Dspring-boot.run.arguments=replay 12 /tmp/corrected.json"
```

Replay runs without an HTTP port or Kafka consumer. It locks the letter, validates the payload, uses the normal insertion logic and records the replay result atomically. The original bytes remain intact. A failed replay rolls back. A successful retry of the same letter reports `ALREADY_REPLAYED`. This tool only repairs the local inbox. It cannot reissue an order, charge or refund a buyer.

To rebuild an empty inbox from Kafka, use a separate empty notification database and a fresh `SPRING_KAFKA_CONSUMER_GROUP_ID` with `auto-offset-reset=earliest`. Local topic retention is seven days. Older records require an archive or the retained Checkout outbox. Keep the source history until the recovery window is agreed.

## File map and reading order

| Files | Purpose and relationship |
| --- | --- |
| `NotificationApplication.java` | Starts the worker or the one-shot operator replay command. |
| `OrderListener.java`, `OrderEvent.java` | Consume Kafka records and validate the key, schema, IDs and outcome. The event type selects the buyer message. |
| `NotificationStore.java`, `Notification.java` | Execute the transactional insert, deduplication, quarantine, replay and buyer-scoped read. Hibernate maps the stored message and returns a public view. |
| `V1__notifications.sql` | Creates the inbox and dead-letter tables, uniqueness rules and buyer pagination index. |
| `SecurityConfig.java`, `InboxController.java` | Authenticate a buyer and return only that subject's inbox. |
| `application.properties`, `pom.xml`, `compose.yaml`, `.gitignore` | Configure Spring Boot, Hibernate, Kafka, PostgreSQL, the dev stack and local exclusions. |
| `NotificationWorkerTest.java`, `smoke_test.py` | Exercise concurrent redelivery, failed transactions, malformed payloads, replay, JWT authorization, pagination and end-to-end recovery. |
| `openapi.yaml`, `README.md` | Document the endpoint, setup, tests and operational steps. |

### Existing service changes

| Service | Changes |
| --- | --- |
| Checkout | `V2__order_outbox.sql` and the producer's `OrderEvent.java` define the outbox and payload. `CheckoutStore.java` writes through `OrderOutboxStore.java`. `OrderOutboxPublisher.java` leases and publishes events. The schema, build, configuration, Compose topic setup, README and tests cover the new path. |
| Inventory | `EvaluationService.java` adds the new JWT audience and scope. `EvaluationApiTest.java`, the OpenAPI file and README document and verify those claims. |
| Catalog | No changes. Stock events stay on the existing Inventory topic. |
