-- Existing stores without coordinates remain available for explicit-store reservations.
CREATE TABLE store_location (
    store_id varchar(64) PRIMARY KEY CHECK (btrim(store_id) <> ''),
    latitude double precision NOT NULL CHECK (latitude BETWEEN -90 AND 90),
    longitude double precision NOT NULL CHECK (longitude BETWEEN -180 AND 180)
);

-- Scan only the requested product across the store network. Avoid indexing hot counters.
CREATE INDEX inventory_product_store_idx ON inventory (product_id, store_id);

-- NULL denotes the original explicit-store request, including all pre-migration keys.
ALTER TABLE reservation_request ADD COLUMN location_fingerprint varchar(64);
