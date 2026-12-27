# Blinkut · Flash sale architecture

[API contract](api-gateway/openapi.yaml) · [Run a checkout](README.md#try-the-api) · [Live health](https://blinkut-backend-production.up.railway.app/actuator/health) · [Load test evidence](deployment/railway-k6-results.json)

**Only Inventory can promise a unit.** Catalog serves a cached view of stock. If two buyers see the last unit, PostgreSQL decides which reservation succeeds. Checkout turns that reservation into a sale only after payment succeeds.

## 1. System overview

Five Spring Boot applications run on Java 21. Solid arrows show requests and data access. Dashed arrows show asynchronous Kafka events.

```mermaid
flowchart TD
    Client["Buyer or evaluator"] -->|HTTPS| G["API Gateway"]
    G -->|Rate limits and waiting room| R["Admission Redis"]
    G -->|Reserve| I["Inventory"]
    G -->|Checkout and order status| O["Checkout"]
    G -->|Products| C["Catalog"]
    G -->|Inbox| N["Notification worker"]
    O -->|Check, confirm or release| I
    O -->|Payment request| P["Mock payment provider"]
    P -->|Signed callback| O
    I --> IDB[("Stock, holds and outbox")]
    O --> ODB[("Orders, payments and outbox")]
    IDB -.->|Inventory relay| K["Kafka"]
    ODB -.->|Order relay| K
    K -.->|Stock snapshots| C
    K -.->|Order outcomes| N
    C --> CDB[("Product and sales projections")]
    C --> Cache["Catalog Redis"]
    N --> NDB[("Inbox and dead letters")]
```

Each cylinder represents a separate PostgreSQL database. The two outbox relays run inside Inventory and Checkout. The mock payment provider runs inside Checkout. Only the gateway has a public domain.

### Data model

The diagram follows a stock row through checkout. The dotted line represents a logical reference across service databases. Checkout enforces uniqueness on `reservation_id` locally.

```mermaid
erDiagram
    inventory ||--o{ reservation : holds
    inventory ||--o{ inventory_outbox : emits
    reservation ||--o{ reservation_request : resolves
    reservation ||..o| checkout_order : becomes
    checkout_order ||--o| mock_payment : schedules
    checkout_order ||--o{ payment_event : receives
    checkout_order ||--o{ order_outbox : emits
```

| Owner | Keys and guarantees |
|---|---|
| [Inventory](inventory-service/src/main/resources/db/migration) | One row per `(store_id, product_id)`. Each reservation records quantity, owner, status and expiry. A buyer's `(user_id, idempotency_key)` maps a retry to the original hold. Seed events can exist without a reservation. |
| [Checkout](checkout-service/src/main/resources/db/migration) | Each order has a unique `(buyer, request_key)`. The mock payment uses the order ID as its primary key. Payment callbacks are deduplicated by event ID. |
| [Catalog](catalog-service/src/main/resources/db/migration) | `catalog_product` stores the projection per store and product. `catalog_inbox` tracks event IDs and `catalog_sale` tracks sales by reservation ID for restock estimates. |
| [Notifications](notification-worker/src/main/resources/db/migration) | `notification` records processed events. `notification_dead_letter` retains failed records and can link a replay to the resulting notification. |

## 2. The last-unit race

For every `(store_id, product_id)`, PostgreSQL enforces nonnegative quantities and the invariant **available + reserved + sold = total**.

| Transition | Available | Reserved | Sold |
|---|---:|---:|---:|
| Reserve quantity q | −q | +q | 0 |
| Confirm a paid hold | 0 | −q | +q |
| Release or expire a hold | +q | −q | 0 |

The [reservation update](inventory-service/src/main/java/com/blinkut/inventory/repository/InventoryRepository.java) combines the availability check and decrement in one statement. Here is the equivalent SQL.

```sql
UPDATE inventory
SET available = available - :qty,
    reserved  = reserved + :qty,
    version   = version + 1
WHERE store_id = :store_id AND product_id = :product_id
  AND :qty > 0 AND available >= :qty;
```

When two transactions compete for one unit, the second waits for the first. If the first commits, PostgreSQL rechecks the condition and the second updates zero rows. The API returns `409 SOLD_OUT`. If the first rolls back, the second can reserve the unit.

The stock update, reservation, request-key mapping when supplied, and inventory event commit together. A retry with the same buyer and key returns the original reservation. A scheduled worker claims expired holds in batches using `SKIP LOCKED`. Confirmation and expiry lock the reservation and check its status and deadline against database time. Only one transition can consume an active hold.

## 3. Checkout saga

```mermaid
sequenceDiagram
    autonumber
    participant B as Buyer via gateway
    participant I as Inventory
    participant C as Checkout
    participant P as Mock payment
    B->>I: Reserve one unit
    I-->>B: Reservation ID with a five-minute hold
    B->>C: Checkout with Idempotency-Key
    C->>I: Check ownership and active hold
    I-->>C: Active
    C->>P: Persist order and schedule payment
    C-->>B: Order ID and PENDING_PAYMENT
    alt Signed success before deadline
        P->>C: SUCCESS webhook
        C->>I: Confirm reservation
        I-->>C: Stored reservation outcome
        alt Hold confirmed
            C->>C: CONFIRMED and order outbox event
        else Hold expired or released
            C->>P: Refund once
        end
    else Failure or payment timeout
        C->>I: Release reservation
        I-->>C: Release outcome
        C->>C: CANCELLED after release
    end
    B->>C: GET /api/orders/{id}
    C-->>B: Current order status
```

**The hardest case is a lost confirmation response.** Inventory may have committed the sale before Checkout timed out. Checkout keeps the order in `CONFIRMING` and retries the same reservation ID. Inventory returns the stored result. An immediate refund could give the buyer both the goods and their money back.

- Unique constraints on buyer plus checkout key and on reservation ID prevent duplicate orders. Workers lease work in short transactions and call Inventory outside database transactions.
- Checkout verifies HMAC-SHA256 over the timestamp and exact raw body, checks timestamp freshness and deduplicates payment event IDs. A late success after cancellation triggers a refund.
- The evaluation mock uses a one-second delay and 0% random failures for repeatable grading. [Failure and timeout tests](deployment/check_flow.py) exercise compensation separately.

[Full saga states and recovery rules](checkout-service/README.md)

## 4. Event delivery and read consistency

Kafka provides partition ordering, independent consumer groups and retained events for replay. Each producer writes an outbox row in the same transaction as its business change. A relay publishes committed rows and marks them published after acknowledgement. A crash between those steps can cause redelivery.

| Topic and schema | Ordering key | Consumer behavior |
|---|---|---|
| [blinkut.inventory.v1](inventory-service/inventory-event-v1.schema.json) | Store and product | Catalog deduplicates event IDs and applies newer absolute stock versions. Every distinct confirmation contributes to sales velocity. |
| [blinkut.orders.v1](checkout-service/order-event-v1.schema.json) | Order ID | The notification worker stores each outcome once. Malformed messages go to a durable dead-letter table. |

The inventory relay keeps earlier unpublished versions ahead of later ones for the same product. Consumers commit their database changes before advancing offsets. [Catalog replay](catalog-service/README.md#failure-checks-and-replay) rebuilds a fresh projection and consumer group from retained events. A complete rebuild requires a baseline and all subsequent changes. The trial broker retains only 24 hours of history.

## 5. Surviving a spike

| Pressure or failure | Response |
|---|---|
| Many buyers target one product | Redis maintains waiting positions and admission tokens. A throttled request receives HTTP 429 and Retry-After. Retry with the same buyer and request key. |
| An upstream service slows down | Per-route concurrency caps and deadlines bound outstanding work. Catalog reads its own projection without calling Inventory. |
| A cache read races a stock change | Catalog invalidates the store after projection commit. A token check prevents an older read from refilling the invalidated cache. |
| Catalog Redis fails | Reads fall back to the projection database. A two-second cache TTL limits missed invalidations, while broker lag can still delay visibility. |
| A consumer stops mid-write | Uncommitted work rolls back. Kafka redelivers after restart. The [chaos test and replay tool](notification-worker/README.md) cover recovery. |

## 6. Railway deployment and operations

The [root Dockerfile](Dockerfile) builds all five JARs. The [startup script](deployment/trial.py) groups them into three Railway services to fit the trial memory budget.

| Railway service | Components | Access |
|---|---|---|
| **blinkut-backend** | Gateway, PostgreSQL, Kafka and admission Redis | Public HTTP gateway on port 8080. Persistent data at `/data`. |
| **blinkut-write** | Inventory on 8081 and Checkout on 8083 | Private network |
| **blinkut-read** | Catalog on 8082, notifications on 8084 and cache Redis | Private network |

Buyers obtain a one-hour JWT from `POST /api/eval/setup`. Services validate issuer, audience and scope. Checkout authenticates internal Inventory commands with a separate key. The setup endpoint and public test webhook secret are for disposable evaluation data only.

**Incident investigation.** Follow `X-Correlation-ID` through JSON logs, saga work and Kafka. The [monitoring stack](observability/README.md) provides Prometheus request rate, error and duration metrics, a [Grafana dashboard](observability/blinkut.json) and an [MCP tool](observability/ops_server.py) that compares logs and metrics for a requested minute. These monitoring tools run separately from Railway. See the [example incident](observability/example-incident.json).

**Optional features.** [Nearest-store fulfillment](api-gateway/nearest_store_test.py) selects a store with enough stock for the entire quantity. [Restock suggestions](api-gateway/restock_test.py) use confirmed sales over a lookback window. [Helm manifests](deployment/helm/blinkut) describe the Kubernetes deployment.

## 7. Evidence and scaling limits

In the [deployed k6 run](deployment/railway-k6-results.json), 240 buyers using 24 virtual users competed for 12 units. All 12 purchases confirmed, 228 attempts returned sold out and oversell was zero. Across 265 HTTP requests the run measured 15.841 requests/s, 782.861 ms p95 and 0% unexpected errors. This test includes payment waits and does not establish sustained 3,000 RPS capacity.

At 10× traffic, the likely first bottleneck for one hot product is serialized updates to its stock row. For a broader sale, watch connection pool waits, gateway saturation and consumer lag. The trial gateway, database and single broker share one failure domain. The next steps are to isolate stateful infrastructure, replicate Kafka, scale stateless workers independently and tune admission against measured database capacity.
