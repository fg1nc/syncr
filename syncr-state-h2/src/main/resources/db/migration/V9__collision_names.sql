-- Where a repository path lives on disk when the volume cannot give it its own name (NS-03).
-- Absent rows mean the path has its own name. Only the last segment differs, so the descendants
-- of a renamed directory need no row. While moving is true a rename from name to next_name was
-- started: which of the two exists on disk says whether it happened.
CREATE TABLE collision (
    path       VARCHAR(4096) PRIMARY KEY,
    name       VARCHAR(255),
    next_name  VARCHAR(255),
    moving     BOOLEAN DEFAULT FALSE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL
);
