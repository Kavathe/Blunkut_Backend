-- One immutable payload per customer-visible outcome. Do not reconstruct it
-- from checkout_order later. CANCELLED can subsequently become REFUNDED.
create table order_outbox (
    event_id uuid primary key,
    order_id uuid not null references checkout_order(id),
    order_sequence integer not null check (order_sequence > 0),
    event_type varchar(24) not null check (event_type in ('OrderConfirmed', 'OrderCancelled', 'OrderRefunded')),
    payload text not null,
    occurred_at timestamptz not null,
    published_at timestamptz,
    ready_at timestamptz default clock_timestamp(),
    claim_id uuid,
    attempts integer not null default 0,
    unique (order_id, order_sequence),
    unique (order_id, event_type),
    check ((published_at is null) = (ready_at is not null)),
    check (published_at is null or claim_id is null)
);
create index order_outbox_ready on order_outbox(ready_at, event_id) where published_at is null;
create index order_outbox_pending on order_outbox(order_id, order_sequence) where published_at is null;
create index order_outbox_claim on order_outbox(claim_id) where claim_id is not null;
