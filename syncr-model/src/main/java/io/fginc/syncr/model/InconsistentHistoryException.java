package io.fginc.syncr.model;

/**
 * A version contradicts what a history already holds: a reused operation
 * identity with a different record, equal vectors on distinct versions, or a
 * child whose vector does not descend from a named parent. The engine
 * quarantines such records; it never applies or deletes anything because of
 * them.
 */
public final class InconsistentHistoryException extends RuntimeException {

    public InconsistentHistoryException(String message) {
        super(message);
    }
}
