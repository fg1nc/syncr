-- Schema version 3: what is known about every actor's commits, and the object
-- addresses behind every file version, so restore works from any client and
-- indexing is idempotent.

CREATE TABLE remote_commit (
    actor_id   VARCHAR(64)   NOT NULL,
    seq        BIGINT        NOT NULL,
    wire_hash  VARCHAR(64),
    state      VARCHAR(24)   NOT NULL,
    detail     VARCHAR(4096),
    updated_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL,
    PRIMARY KEY (actor_id, seq)
);

CREATE TABLE version_object (
    version_id    VARCHAR(128) NOT NULL REFERENCES version (id),
    ordinal       INT          NOT NULL,
    object_name   VARCHAR(64)  NOT NULL,
    object_offset INT          NOT NULL,
    object_length INT          NOT NULL,
    object_hash   VARCHAR(64)  NOT NULL,
    PRIMARY KEY (version_id, ordinal)
);
