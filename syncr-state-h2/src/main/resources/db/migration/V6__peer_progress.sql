-- Remote observations are scoped to both peer identity and retained generation.
-- Discovery rows themselves live in peer_history (V7), so resetting a cursor
-- cannot remove queued work or imply deletion.
CREATE TABLE peer_cursor (
    device_id VARCHAR(64) NOT NULL,
    store_generation VARCHAR(32) NOT NULL,
    after_offset BIGINT NOT NULL DEFAULT 0 CHECK (after_offset >= 0),
    through_offset BIGINT CHECK (through_offset >= after_offset),
    PRIMARY KEY (device_id, store_generation)
);
CREATE TABLE peer_status_cursor (
    device_id VARCHAR(64) NOT NULL,
    store_generation VARCHAR(32) NOT NULL,
    trust_epoch INT NOT NULL CHECK (trust_epoch BETWEEN 1 AND 1024),
    after_offset BIGINT NOT NULL DEFAULT 0 CHECK (after_offset >= 0),
    PRIMARY KEY (device_id, store_generation, trust_epoch)
);
CREATE TABLE peer_receipt (
    repo_id VARCHAR(32) NOT NULL,
    device_id VARCHAR(64) NOT NULL,
    store_generation VARCHAR(32) NOT NULL,
    trust_epoch INT NOT NULL CHECK (trust_epoch BETWEEN 1 AND 1024),
    namespace VARCHAR(256) NOT NULL,
    name VARCHAR(128) NOT NULL,
    wire_size INT NOT NULL,
    wire_hash VARCHAR(64) NOT NULL,
    receipt_state VARCHAR(32) NOT NULL,
    retained BOOLEAN NOT NULL,
    indexed BOOLEAN NOT NULL,
    projection_token VARCHAR(64),
    application_state VARCHAR(32),
    pending_paths BIGINT CHECK (pending_paths >= 0),
    error_code VARCHAR(32),
    PRIMARY KEY (repo_id, device_id, store_generation, trust_epoch, namespace, name, wire_size, wire_hash)
);
CREATE TABLE peer_projection (
    singleton INT PRIMARY KEY CHECK (singleton = 1),
    revision BIGINT NOT NULL DEFAULT 0 CHECK (revision >= 0),
    scan_generation BIGINT NOT NULL DEFAULT 0 CHECK (scan_generation >= 0),
    repaired BOOLEAN NOT NULL DEFAULT FALSE,
    baseline_ready BOOLEAN NOT NULL DEFAULT TRUE,
    pending_paths BIGINT NOT NULL DEFAULT 0 CHECK (pending_paths >= 0)
);
INSERT INTO peer_projection(singleton) VALUES (1);
CREATE TABLE peer_observation (
    path VARCHAR(4096) PRIMARY KEY,
    signature VARCHAR(256) NOT NULL,
    seen_revision BIGINT NOT NULL
);
