package io.fginc.syncr.model;

/** What a version says about its path. A tombstone is a version, not an absence. */
public enum Kind {
    FILE,
    DIRECTORY,
    TOMBSTONE
}
