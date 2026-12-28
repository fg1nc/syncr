-- How far the retained catalog has been delivered to the backend, for a root that has both
-- destinations. It is a watermark rather than a per-object record because the retained catalog
-- is already ordered and append-only: everything at or below the offset is on the backend, and
-- the rest is what a restart has to finish. Delivery to a peer is unaffected by this table.
CREATE TABLE backend_delivery (
    singleton INT PRIMARY KEY CHECK (singleton = 1),
    through_offset BIGINT NOT NULL DEFAULT 0 CHECK (through_offset >= 0),
    attempts INT NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    last_error VARCHAR(1024),
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
