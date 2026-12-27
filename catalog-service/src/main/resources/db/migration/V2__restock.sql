-- One finalized reservation sells its entire quantity once, even on Kafka redelivery.
CREATE TABLE catalog_sale (
    reservation_id uuid PRIMARY KEY,
    store_id varchar(64) NOT NULL,
    product_id varchar(64) NOT NULL,
    inventory_version bigint NOT NULL CHECK (inventory_version >= 0),
    occurred_at timestamptz NOT NULL,
    qty integer NOT NULL CHECK (qty > 0),
    UNIQUE (store_id, product_id, inventory_version)
);

-- Read one store's rolling window without scanning old sales or other stores.
CREATE INDEX catalog_sale_store_time ON catalog_sale (store_id, occurred_at)
    INCLUDE (product_id, inventory_version, qty);

-- An evaluation seed starts a new baseline even if a later snapshot arrives first.
CREATE TABLE catalog_restock_baseline (
    store_id varchar(64) NOT NULL,
    product_id varchar(64) NOT NULL,
    seed_version bigint NOT NULL CHECK (seed_version >= 0),
    PRIMARY KEY (store_id, product_id)
);
