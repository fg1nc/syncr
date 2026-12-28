-- Presence is independent of publication. Only retained_root is advertisable.
CREATE TABLE retained_store (
    singleton INT PRIMARY KEY CHECK (singleton = 1),
    generation VARCHAR(32) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    high_water BIGINT NOT NULL DEFAULT 0 CHECK (high_water >= 0)
);
CREATE TABLE retained_object (
    namespace VARCHAR(256) NOT NULL,
    name VARCHAR(128) NOT NULL,
    wire_size INT NOT NULL,
    wire_hash VARCHAR(64) NOT NULL,
    PRIMARY KEY (namespace, name)
);
CREATE TABLE retained_root (
    catalog_offset BIGINT PRIMARY KEY CHECK (catalog_offset > 0),
    namespace VARCHAR(256) NOT NULL,
    name VARCHAR(128) NOT NULL,
    UNIQUE (namespace, name),
    FOREIGN KEY (namespace, name) REFERENCES retained_object(namespace, name)
);
CREATE TABLE retained_dependency (
    root_offset BIGINT NOT NULL REFERENCES retained_root(catalog_offset),
    namespace VARCHAR(256) NOT NULL,
    name VARCHAR(128) NOT NULL,
    PRIMARY KEY (root_offset, namespace, name),
    FOREIGN KEY (namespace, name) REFERENCES retained_object(namespace, name)
);
