-- Competing attempts must agree on a single ID before touching inventory.
-- Only the foreign key waits for Hibernate to insert the hold before commit.
CREATE TABLE reservation_request (
    user_id varchar(128) NOT NULL,
    idempotency_key varchar(128) NOT NULL CHECK (btrim(idempotency_key) <> ''),
    reservation_id uuid NOT NULL UNIQUE,
    PRIMARY KEY (user_id, idempotency_key),
    FOREIGN KEY (reservation_id) REFERENCES reservation(id)
        DEFERRABLE INITIALLY DEFERRED
);
