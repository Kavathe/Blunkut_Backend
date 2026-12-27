-- The reservation belongs to Inventory. Uniqueness is enforced locally, without a cross-service FK.
create table checkout_order (
    id uuid primary key,
    buyer varchar(128) not null check (btrim(buyer) <> ''),
    request_key varchar(128) not null check (btrim(request_key) <> ''),
    reservation_id uuid not null unique,
    status varchar(24) not null check (status in (
        'PENDING_PAYMENT','CONFIRMING','CONFIRMED','RELEASING','RELEASING_PAID',
        'CANCELLED','REFUND_PENDING','REFUNDED','REVIEW_REQUIRED')),
    created_at timestamptz not null default clock_timestamp(),
    payment_deadline timestamptz not null,
    next_attempt_at timestamptz,
    unique (buyer, request_key),
    check ((next_attempt_at is null) = (status in ('CONFIRMED','CANCELLED','REFUNDED','REVIEW_REQUIRED')))
);
create index order_work on checkout_order(next_attempt_at, id) where next_attempt_at is not null;

-- One simulated payment per order. This is also the transactional outbox for its signed callback.
create table mock_payment (
    order_id uuid primary key references checkout_order(id),
    event_id uuid not null unique,
    outcome varchar(8) not null check (outcome in ('SUCCESS','FAILED')),
    next_delivery_at timestamptz,
    refunded_at timestamptz
);
create index payment_work on mock_payment(next_delivery_at, order_id) where next_delivery_at is not null;

-- Webhook inbox. Events with the same ID must agree on both order and outcome.
create table payment_event (
    event_id uuid primary key,
    order_id uuid not null references checkout_order(id),
    outcome varchar(8) not null check (outcome in ('SUCCESS','FAILED')),
    received_at timestamptz not null default clock_timestamp()
);
create index payment_history on payment_event(order_id, received_at);
