CREATE TABLE inventory (
    store_id varchar(64) NOT NULL,
    product_id varchar(64) NOT NULL,
    total integer NOT NULL CHECK (total >= 0),
    available integer NOT NULL CHECK (available >= 0),
    reserved integer NOT NULL CHECK (reserved >= 0),
    sold integer NOT NULL CHECK (sold >= 0),
    version bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (store_id, product_id),
    CHECK (available + reserved + sold = total)
);

CREATE TABLE reservation (
    id uuid PRIMARY KEY,
    store_id varchar(64) NOT NULL,
    product_id varchar(64) NOT NULL,
    user_id varchar(128) NOT NULL,
    qty integer NOT NULL CHECK (qty > 0),
    status varchar(16) NOT NULL CHECK (status IN ('ACTIVE', 'CONFIRMED', 'RELEASED', 'EXPIRED')),
    expires_at timestamptz NOT NULL,
    FOREIGN KEY (store_id, product_id) REFERENCES inventory(store_id, product_id)
);

CREATE INDEX reservation_expiry_idx ON reservation (expires_at) WHERE status = 'ACTIVE';

-- Typed outbox records keep the event data in the same commit as the stock change.
CREATE TABLE inventory_outbox (
    event_id uuid PRIMARY KEY,
    event_type varchar(48) NOT NULL,
    store_id varchar(64) NOT NULL,
    product_id varchar(64) NOT NULL,
    inventory_version bigint NOT NULL,
    reservation_id uuid NOT NULL REFERENCES reservation(id),
    qty integer NOT NULL,
    available integer NOT NULL,
    occurred_at timestamptz NOT NULL,
    published_at timestamptz,
    UNIQUE (store_id, product_id, inventory_version)
);
