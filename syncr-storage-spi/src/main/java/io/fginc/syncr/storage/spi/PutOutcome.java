package io.fginc.syncr.storage.spi;

/**
 * The three outcomes of an upload (STORAGE-PLUGINS.md, "Completion, retries
 * and discovery"). {@code UNKNOWN} means the bytes may already be there: the
 * caller retries with identical bytes or reads the object back; it never
 * allocates a new identity.
 */
public enum PutOutcome {
    CONFIRMED,
    FAILED,
    UNKNOWN
}
