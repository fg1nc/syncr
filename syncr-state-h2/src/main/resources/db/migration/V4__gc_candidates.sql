-- Objects a collector found unreferenced, and when it first saw them so (SYN-028).
-- An object is only deleted once it has been unreferenced for the whole grace period.
CREATE TABLE gc_candidate (
    namespace  VARCHAR(256) NOT NULL,
    name       VARCHAR(64)  NOT NULL,
    first_seen TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (namespace, name)
);
