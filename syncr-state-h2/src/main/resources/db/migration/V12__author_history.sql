-- What is known of each author's history beyond its single commits.
CREATE TABLE author_history (
    actor_id          VARCHAR(64) PRIMARY KEY,
    -- Commits from this sequence on must state that they use only their author's objects.
    own_objects_from  BIGINT,
    -- The latest checkpoint written by this device, or accepted from another one.
    checkpoint_number BIGINT,
    checkpoint_seq    BIGINT,
    checkpoint_hash   VARCHAR(64)
);
ALTER TABLE peer_history_root ADD COLUMN own_objects BOOLEAN DEFAULT FALSE NOT NULL;
