-- Keep existing orders readable. Older jobs use the order UUID as a stable fallback.
ALTER TABLE checkout_order ADD COLUMN correlation_id varchar(64);
