package io.fginc.syncr.storage.spi;

import java.io.ByteArrayOutputStream;
import java.util.Optional;

/**
 * The contract a storage plugin implements (STORAGE-PLUGINS.md). A provider
 * moves opaque bytes under opaque names. It offers eventual discovery and
 * retrievability of successfully stored objects and nothing more: no locks,
 * no atomic rename, no conditional writes, no ordered listings. Anything
 * beyond that is an optional {@link Capabilities capability} the provider
 * must prove with the conformance suite before advertising it.
 *
 * <p>Rules every implementation follows:
 * <ul>
 *   <li>A name is never repurposed. Putting different bytes under an existing
 *       name is refused with {@link FailureKind#INTEGRITY_FAILURE}; putting the
 *       same bytes again is an idempotent retry.</li>
 *   <li>{@link PutOutcome#UNKNOWN} means the bytes may already be there. The
 *       caller retries with identical bytes or reads the object back.</li>
 *   <li>Reads are bounded: an object longer than the caller allows is an
 *       integrity failure, never an allocation.</li>
 *   <li>Listings are observations, not snapshots.</li>
 *   <li>Credentials and payloads never reach logs.</li>
 * </ul>
 */
public interface StorageProvider extends AutoCloseable {

    Capabilities capabilities();

    /**
     * How many {@link #get} and {@link #put} calls this provider serves well at the same time, each
     * for a different key. The engine never runs more than this against one session. One, the
     * default, means calls are made one after the other; a larger number is a promise that they
     * can overlap, including while the session is being re-established or a namespace created.
     */
    default int parallelTransfers() {
        return 1;
    }

    /** Lists names in a namespace, one page at a time; {@code pageToken} is empty for the first page. */
    ListPage list(String namespace, Optional<String> pageToken);

    /**
     * Streams a complete object into {@code destination}.
     *
     * @param maxLength the most bytes the caller accepts; longer objects fail with {@link FailureKind#INTEGRITY_FAILURE}
     * @return the number of bytes written
     * @throws StorageException with {@link FailureKind#NOT_FOUND} when absent or not yet visible
     */
    long get(ObjectKey key, java.io.OutputStream destination, long maxLength);

    /**
     * Uploads exactly {@code length} bytes from a source that can be reopened
     * for retries. Retries after {@link PutOutcome#UNKNOWN} reuse the same
     * source and key.
     */
    PutOutcome put(ObjectKey key, ReplayableSource source, long length);

    /** Optional; only when {@link Capabilities#delete()} is advertised. Unused before the maintenance milestone. */
    default void delete(ObjectKey key) {
        throw new StorageException(FailureKind.UNSUPPORTED, "delete is not supported by this provider");
    }

    /**
     * A cheap opaque token that changes whenever a direct child of
     * {@code namespace} is added, removed or replaced: a directory's
     * modification time, a collection's ETag. Empty when the backend cannot
     * tell without a listing, or when the namespace does not exist. Two
     * tokens are only ever compared for equality. A change may be reported
     * slightly early or, on backends with coarse timestamps, missed; callers
     * still enumerate at a longer interval.
     */
    default Optional<String> changeToken(String namespace) {
        return Optional.empty();
    }

    /**
     * For providers whose {@link Capabilities#longPoll()} is true: a cursor
     * covering {@code namespace} and everything beneath it, to hand to
     * {@link #awaitChange}. Empty otherwise.
     */
    default Optional<String> changeCursor(String namespace) {
        return Optional.empty();
    }

    /**
     * Blocks until something beneath the cursor's namespace changes or
     * {@code timeout} passes; true when there is something new to list.
     */
    default boolean awaitChange(String cursor, java.time.Duration timeout) {
        throw new StorageException(FailureKind.UNSUPPORTED, "long polling is not supported by this provider");
    }

    @Override
    void close();

    /** Convenience for small objects; the same bounded semantics as {@link #get}. */
    default byte[] getBytes(ObjectKey key, int maxLength) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        get(key, out, maxLength);
        return out.toByteArray();
    }

    /** Convenience for small objects. */
    default PutOutcome put(ObjectKey key, byte[] bytes) {
        return put(key, ReplayableSource.of(bytes), bytes.length);
    }
}
