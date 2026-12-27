-- Pre-migration events fall back to their existing event UUID in the relay.
ALTER TABLE inventory_outbox ADD COLUMN correlation_id varchar(64);
