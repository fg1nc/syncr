package io.fginc.syncr.engine;

import io.fginc.syncr.storage.spi.Capabilities;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.OutputStream;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * A backend that is not contacted until something needs it (SYN-050).
 *
 * <p>A hybrid root keeps its own history locally and publishes it to a server afterwards. Opening
 * the server while opening the folder made the folder depend on it: a provider that reaches out at
 * open time, as every network one does, meant that a server which was down stopped the folder being
 * opened at all. Nothing could then be captured, verified or served to a peer, and the outage of
 * one destination became the outage of the whole root, which is the opposite of what a second
 * destination is for.
 *
 * <p>So the backend opens on first use. A failure then belongs to the operation that needed it —
 * delivery reports it as work owed, discovery as a poll that did not happen — and neither of them
 * is reached by capture, by verification against retained history, or by a peer session.
 *
 * <p>This is only for roots that have somewhere else to keep their history. A backend-only root
 * has nothing to do without its provider, so it still opens eagerly and fails immediately, which
 * is the honest answer there.
 */
final class LazyBackend implements StorageProvider {
    private final Supplier<StorageProvider> opener;
    private volatile StorageProvider delegate;
    private volatile boolean closed;

    LazyBackend(Supplier<StorageProvider> opener) {
        this.opener = java.util.Objects.requireNonNull(opener, "opener");
    }

    private StorageProvider get() {
        StorageProvider opened = delegate;
        if (opened != null) return opened;
        synchronized (this) {
            if (closed) throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "the backend is closed");
            if (delegate == null) {
                try {
                    delegate = opener.get();
                } catch (RuntimeException e) {
                    // Whatever went wrong, this root has its history locally and the caller asking
                    // is one that can carry on without a server. Reporting it as transient is what
                    // lets them: the callers that must not proceed blindly, like publication's
                    // epoch fence, already distinguish "the server says no" from "the server did
                    // not answer", and this is the second. The reason is kept verbatim, so a
                    // misconfigured location still reads as one in status.
                    // The provider's own detail, not its formatted message: re-wrapping that
                    // would say RETRYABLE_TRANSPORT and the original kind in one breath, with
                    // both pieces of advice after it.
                    String because = e instanceof StorageException classified
                            ? classified.detail()
                            : e.getMessage() == null ? e.toString() : e.getMessage();
                    throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, because, null, e);
                }
            }
            return delegate;
        }
    }

    @Override
    public Capabilities capabilities() {
        return get().capabilities();
    }

    @Override
    public int parallelTransfers() {
        return get().parallelTransfers();
    }

    @Override
    public ListPage list(String namespace, Optional<String> pageToken) {
        return get().list(namespace, pageToken);
    }

    @Override
    public long get(ObjectKey key, OutputStream destination, long maxLength) {
        return get().get(key, destination, maxLength);
    }

    @Override
    public PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
        return get().put(key, source, length);
    }

    @Override
    public void delete(ObjectKey key) {
        get().delete(key);
    }

    @Override
    public Optional<String> changeToken(String namespace) {
        return get().changeToken(namespace);
    }

    @Override
    public Optional<String> changeCursor(String namespace) {
        return get().changeCursor(namespace);
    }

    @Override
    public boolean awaitChange(String cursor, Duration timeout) {
        return get().awaitChange(cursor, timeout);
    }

    /** Closing something never opened must not open it, or closing a root would contact a server. */
    @Override
    public void close() {
        StorageProvider opened;
        synchronized (this) {
            closed = true;
            opened = delegate;
            delegate = null;
        }
        if (opened != null) opened.close();
    }
}
