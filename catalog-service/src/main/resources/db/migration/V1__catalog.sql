CREATE TABLE catalog_product (
    store_id varchar(64) NOT NULL,
    product_id varchar(64) NOT NULL,
    available integer NOT NULL CHECK (available >= 0),
    inventory_version bigint NOT NULL CHECK (inventory_version >= 0),
    PRIMARY KEY (store_id, product_id)
);

CREATE TABLE catalog_inbox (
    event_id uuid PRIMARY KEY,
    processed_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

-- Keep bad record coordinates for inspection without copying arbitrary payloads.
CREATE TABLE catalog_rejected (
    topic text NOT NULL,
    partition_id integer NOT NULL,
    record_offset bigint NOT NULL,
    rejected_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (topic, partition_id, record_offset)
);
