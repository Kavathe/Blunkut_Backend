-- Seed snapshots have no buyer or reservation. The V2 composite foreign key
-- continues to check every non-null reservation against its immutable inputs.
ALTER TABLE inventory_outbox
    ALTER COLUMN reservation_id DROP NOT NULL,
    ADD CONSTRAINT outbox_stock_exists FOREIGN KEY (store_id, product_id)
        REFERENCES inventory (store_id, product_id),
    ADD CONSTRAINT outbox_seed_shape CHECK (
        (event_type = 'InventorySeeded' AND reservation_id IS NULL AND qty = available)
        OR (event_type <> 'InventorySeeded' AND reservation_id IS NOT NULL)
    );
