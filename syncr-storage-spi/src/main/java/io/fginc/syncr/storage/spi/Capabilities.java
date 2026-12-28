package io.fginc.syncr.storage.spi;

/**
 * Optional abilities a provider advertises (STORAGE-PLUGINS.md). None is a
 * correctness requirement; each is an optimization the engine may use, and
 * advertising one means its conformance tests pass.
 */
public record Capabilities(
        boolean changeCursor,
        boolean longPoll,
        boolean rangeRead,
        boolean conditionalCreate,
        boolean atomicMove,
        boolean uploadSessions,
        boolean batchWrites,
        boolean delete) {

    /** The substrate every provider offers: nothing optional. */
    public static Capabilities minimum() {
        return new Capabilities(false, false, false, false, false, false, false, false);
    }
}
