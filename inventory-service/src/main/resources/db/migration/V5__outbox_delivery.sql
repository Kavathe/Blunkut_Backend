-- A fresh attempt gets a unique owner. A crashed worker loses ownership at ready_at.
ALTER TABLE inventory_outbox
    ADD COLUMN claim_id uuid,
    ADD COLUMN attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    ADD COLUMN ready_at timestamptz;
UPDATE inventory_outbox SET ready_at = occurred_at WHERE published_at IS NULL;
ALTER TABLE inventory_outbox ALTER COLUMN ready_at SET DEFAULT clock_timestamp();
ALTER TABLE inventory_outbox ADD CONSTRAINT outbox_delivery_state CHECK (
    (published_at IS NULL AND ready_at IS NOT NULL)
    OR (published_at IS NOT NULL AND claim_id IS NULL)
);

DROP INDEX outbox_pending_idx;
CREATE INDEX outbox_due_idx ON inventory_outbox (ready_at, occurred_at, event_id)
    WHERE published_at IS NULL;
CREATE INDEX outbox_unsent_version_idx ON inventory_outbox (store_id, product_id, inventory_version)
    WHERE published_at IS NULL;
CREATE INDEX outbox_claim_idx ON inventory_outbox (claim_id) WHERE claim_id IS NOT NULL;
