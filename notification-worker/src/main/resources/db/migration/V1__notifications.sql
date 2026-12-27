-- Writing an inbox item *is* the delivery. The same insert is the deduplication barrier.
create table notification (
    id bigint generated always as identity primary key,
    event_id uuid not null unique,
    order_id uuid not null,
    order_sequence integer not null check (order_sequence > 0),
    buyer_id varchar(128) not null,
    event_type varchar(24) not null check (event_type in ('OrderConfirmed', 'OrderCancelled', 'OrderRefunded')),
    message varchar(256) not null,
    occurred_at timestamptz not null,
    delivered_at timestamptz not null default clock_timestamp(),
    unique (order_id, order_sequence),
    unique (order_id, event_type)
);
create index notification_inbox on notification (buyer_id, id desc);

-- Raw bytes also cover tombstones and malformed UTF-8. Only operators access this table.
create table notification_dead_letter (
    id bigint generated always as identity primary key,
    topic varchar(249) not null,
    partition_id integer not null,
    offset_id bigint not null,
    original_key bytea,
    original_value bytea,
    reason varchar(40) not null,
    rejected_at timestamptz not null default clock_timestamp(),
    replayed_at timestamptz,
    replay_event_id uuid references notification(event_id),
    unique (topic, partition_id, offset_id)
);
