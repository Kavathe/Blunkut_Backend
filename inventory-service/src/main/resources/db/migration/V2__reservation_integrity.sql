-- Give each hold its own optimistic lock, independent of the inventory counter.
ALTER TABLE reservation
    ADD COLUMN version bigint NOT NULL DEFAULT 0,
    ADD CONSTRAINT reservation_version_nonnegative CHECK (version >= 0),
    ADD CONSTRAINT reservation_event_identity UNIQUE (id, store_id, product_id, qty);

-- This outbox currently represents whole-reservation events. An event must
-- identify the correct hold and reproduce the immutable parts of that hold.
-- PostgreSQL requires a matching unique key on the referenced column list.
ALTER TABLE inventory_outbox
    ADD CONSTRAINT outbox_matches_reservation
        FOREIGN KEY (reservation_id, store_id, product_id, qty)
        REFERENCES reservation (id, store_id, product_id, qty),
    ADD CONSTRAINT outbox_available_nonnegative CHECK (available >= 0),
    ADD CONSTRAINT outbox_version_nonnegative CHECK (inventory_version >= 0);

-- The composite FK above already checks the reservation ID.
ALTER TABLE inventory_outbox DROP CONSTRAINT inventory_outbox_reservation_id_fkey;

CREATE INDEX outbox_pending_idx ON inventory_outbox (occurred_at, event_id)
    WHERE published_at IS NULL;
