-- An exact parent key also distinguishes docs from docs-old and docs/deep.
ALTER TABLE version ADD COLUMN parent_directory VARCHAR(4096)
    GENERATED ALWAYS AS (REGEXP_REPLACE(path, '[^/]+$', ''));
CREATE INDEX version_by_directory ON version(parent_directory, path);
CREATE INDEX journal_by_state ON apply_journal(state);
