-- Schema version 2: observed versus applied local state, scans, objects, conflicts.
-- path_head from LOCAL-STATE.md is not a table: heads are derived by syncr-model
-- from version, version_clock and version_parent.

-- What the last apply put on disk versus what the scanner currently sees.
CREATE TABLE local_materialization (
    path               VARCHAR(4096) PRIMARY KEY,
    applied_version_id VARCHAR(128),
    applied_digest     VARCHAR(256),
    observed_digest    VARCHAR(256),
    observed_size      BIGINT,
    observed_mtime     BIGINT,
    updated_at         TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL
);

CREATE TABLE path_entry (
    path            VARCHAR(4096) PRIMARY KEY,
    display_name    VARCHAR(4096),
    kind            VARCHAR(16)   NOT NULL,
    size            BIGINT,
    mtime           BIGINT,
    scan_generation BIGINT        NOT NULL,
    fingerprint     VARCHAR(256)
);

CREATE TABLE scan_run (
    generation   BIGINT        PRIMARY KEY,
    scope        VARCHAR(4096) NOT NULL,
    complete     BOOLEAN       DEFAULT FALSE NOT NULL,
    inaccessible VARCHAR(8192),
    started_at   TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL,
    finished_at  TIMESTAMP WITH TIME ZONE
);

CREATE TABLE object_cache (
    object_id       VARCHAR(128) PRIMARY KEY,
    expected_length BIGINT       NOT NULL,
    expected_digest VARCHAR(256) NOT NULL,
    spool_path      VARCHAR(4096),
    state           VARCHAR(16)  NOT NULL
);

CREATE TABLE conflict (
    path             VARCHAR(4096) NOT NULL,
    version_id       VARCHAR(128)  NOT NULL,
    artifact_path    VARCHAR(4096),
    resolution_state VARCHAR(16)   NOT NULL,
    PRIMARY KEY (path, version_id)
);
