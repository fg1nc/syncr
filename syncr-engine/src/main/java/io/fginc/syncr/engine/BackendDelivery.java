package io.fginc.syncr.engine;

import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Delivers retained history to the backend of a hybrid root (SYN-050).
 *
 * <p>A hybrid root has two destinations for one history: peers, which need both devices awake, and
 * a backend, which holds the same commits for a device that was asleep. Publication retains and
 * advertises first, exactly as a P2P root does, and this walks what was retained and puts it on the
 * backend afterwards. That order is what keeps the two independent: a backend outage leaves work
 * here, and nothing about it stops capture or peer delivery, which is the difference between a
 * second destination and a second master.
 *
 * <p>Progress is one durable watermark over the retained catalog. The catalog is append-only and
 * already ordered, so everything at or below the watermark is on the backend and everything above
 * it is what a restart must finish. Re-delivering an object is harmless: the bytes are the same
 * bytes under the same name, which is the property that makes both routes carry one history.
 */
public final class BackendDelivery {

    /** One bounded pass. {@code pending} counts retained roots the backend has not confirmed. */
    public record Status(long delivered, long pending, int objects, String detail) {
        public boolean complete() {
            return pending == 0;
        }
    }

    /** Roots per pass. Delivery is background work and must not hold the root lock for long. */
    private static final int MAX_ROOTS = 8;

    /** The retained store pages dependencies, and refuses a page larger than its own limit. */
    private static final int MAX_DEPENDENCIES = RetainedStore.MAX_PAGE;

    private final Workspace ws;

    public BackendDelivery(Workspace ws) {
        this.ws = java.util.Objects.requireNonNull(ws, "ws");
        if (!ws.config().hybrid()) {
            throw new IllegalArgumentException("backend delivery requires a root with both destinations");
        }
    }

    /** True for a root that publishes to a backend and retains its history for peers. */
    public static boolean applies(Workspace ws) {
        return ws.config().hybrid();
    }

    public Status status() {
        var snapshot = ws.state().reader().delivery();
        long high = ws.retainedStore().orElseThrow().acknowledgedHeight(snapshot.highWater());
        return new Status(snapshot.through(), Math.max(0, high - snapshot.through()), 0, snapshot.error());
    }

    /**
     * Puts the next retained roots on the backend, oldest first. Each root's closure goes up
     * before the root itself, so a commit is never reachable on the backend before the objects it
     * names: an interrupted pass leaves unreferenced objects, never a dangling commit.
     */
    public Status deliver() {
        long through = watermark();
        RetainedStore store = ws.retainedStore().orElseThrow();
        StorageProvider backend = ws.provider();
        int objects = 0;
        long delivered = 0;
        try {
            // The bootstrap and the membership records belong to the repository rather than to any
            // one commit, and a backend without them is not a repository anyone can join. They go
            // up before the first root, and are re-checked whenever there is work, which is what
            // makes an interrupted attachment recover.
            if (pending(through) > 0) {
                Optional<String> refusal = ws.writeRefusal();
                if (refusal.isPresent()) return new Status(through, pending(through), 0, refusal.get());
            }
            if (pending(through) > 0 && ws.bulkReview().forwardingBlocked()) {
                return new Status(through, pending(through), 0, "Incoming bulk changes await review before forwarding");
            }
            if (through == 0 || pending(through) > 0) {
                for (RetainedStore.Ref control : RetainedClosure.controls(ws, store)) {
                    if (put(store, backend, control)) objects++;
                }
            }
            for (RetainedStore.Entry entry : roots(store, through)) {
                List<RetainedStore.Ref> closure = closure(store, entry.offset());
                RetainedStore.Ref root = entry.root();
                int count = (int) closure.stream()
                                .filter(r -> !r.equals(root))
                                .distinct()
                                .count()
                        + 1;
                try (var task = ws.activity.start("backend", "Delivering", "objects", count, (long) count * root.B())) {
                    for (RetainedStore.Ref ref : closure) {
                        if (ref.equals(root)) continue;
                        if (put(store, backend, ref)) objects++;
                        task.finished(ref, ref.B());
                    }
                    if (put(store, backend, root)) objects++;
                    task.finished(root, root.B());
                }
                through = entry.offset();
                record(through, null);
                delivered++;
            }
        } catch (IOException | RuntimeException e) {
            // The watermark already names everything confirmed, so the failure costs the pass and
            // not the progress. The reason is kept where status can report it.
            record(through, diagnostic(e));
            return new Status(through, pending(through), objects, "backend delivery deferred: " + diagnostic(e));
        }
        return new Status(
                through,
                pending(through),
                objects,
                delivered == 0 ? detail() : delivered + " commits published to the backend");
    }

    /** True when the object was written here rather than already present with identical bytes. */
    private boolean put(RetainedStore store, StorageProvider backend, RetainedStore.Ref ref) throws IOException {
        ws.requirePublishing();
        ObjectKey key = ref.key();
        if (present(backend, key, ref)) return false;
        java.nio.file.Path staged =
                java.nio.file.Files.createTempFile(Config.stateDirectory(ws.root()), "delivery-", ".obj");
        try {
            try (InputStream in = store.openExact(ref)) {
                java.nio.file.Files.copy(in, staged, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            long length = java.nio.file.Files.size(staged);
            backend.put(key, ReplayableSource.of(staged), length);
            if (!present(backend, key, ref)) {
                throw new EngineException("the backend did not retain " + key + " after it was written");
            }
            return true;
        } finally {
            java.nio.file.Files.deleteIfExists(staged);
        }
    }

    /**
     * Reads the object back rather than trusting the write, and refuses different bytes under a
     * used name. Only absence means "not there yet": a transport failure is reported as itself,
     * because treating it as absence would turn every outage into a silent re-upload.
     */
    private boolean present(StorageProvider backend, ObjectKey key, RetainedStore.Ref ref) throws IOException {
        java.io.ByteArrayOutputStream read = new java.io.ByteArrayOutputStream();
        try {
            backend.get(key, read, ws.config().size().b());
        } catch (io.fginc.syncr.storage.spi.StorageException e) {
            if (e.kind() == io.fginc.syncr.storage.spi.FailureKind.NOT_FOUND) return false;
            throw e;
        }
        String hash = Sha256.hex(Sha256.of(read.toByteArray()));
        if (!hash.equals(ref.hash())) {
            throw new EngineException(
                    "the backend holds different bytes under " + key + "; refusing to overwrite a published object");
        }
        return true;
    }

    private List<RetainedStore.Entry> roots(RetainedStore store, long after) {
        return store.inventory(store.generation(), after, null, MAX_ROOTS, 65_536)
                .entries();
    }

    private List<RetainedStore.Ref> closure(RetainedStore store, long offset) {
        List<RetainedStore.Ref> all = new ArrayList<>();
        ObjectKey after = null;
        while (true) {
            List<RetainedStore.Ref> page = store.dependencies(offset, after, MAX_DEPENDENCIES);
            if (page.isEmpty()) return List.copyOf(all);
            all.addAll(page);
            after = page.getLast().key();
            if (page.size() < MAX_DEPENDENCIES) return List.copyOf(all);
        }
    }

    private long watermark() {
        return ws.state().transaction(tx -> {
            try (var p = tx.connection()
                            .prepareStatement("SELECT through_offset FROM backend_delivery WHERE singleton=1");
                    var rs = p.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        });
    }

    private String detail() {
        return ws.state().transaction(tx -> {
            try (var p = tx.connection().prepareStatement("SELECT last_error FROM backend_delivery WHERE singleton=1");
                    var rs = p.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        });
    }

    private void record(long through, String error) {
        ws.state().transaction(tx -> {
            try (var p = tx.connection()
                    .prepareStatement(
                            "MERGE INTO backend_delivery(singleton,through_offset,attempts,last_error,updated_at) "
                                    + "KEY(singleton) VALUES (1,?,COALESCE((SELECT attempts FROM backend_delivery WHERE singleton=1),0)+1,?,CURRENT_TIMESTAMP)")) {
                p.setLong(1, through);
                p.setString(2, error);
                p.executeUpdate();
            }
            return null;
        });
    }

    private long pending(long through) {
        RetainedStore store = ws.retainedStore().orElseThrow();
        return Math.max(0, store.catalogHeight() - through);
    }

    private static String diagnostic(Throwable error) {
        String text = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        text = text.replaceAll("[\\r\\n\\t]", " ").strip();
        return text.length() <= 512 ? text : text.substring(0, 512);
    }

    /**
     * Puts only the repository's own records there: the bootstrap and the membership chain. This
     * is what attaching a backend does, because attaching is configuration and not a transfer. It
     * leaves a location a second device can join, while the history it is owed goes up in bounded
     * passes afterwards rather than holding up the command.
     */
    public void deliverControls() throws IOException {
        RetainedStore store = ws.retainedStore().orElseThrow();
        for (RetainedStore.Ref control : RetainedClosure.controls(ws, store)) {
            put(store, ws.provider(), control);
        }
    }

    /**
     * Repeats {@link #deliver()} until the backend owes nothing or stops making progress. A pass
     * is bounded so that a long backlog does not hold the root's lock in one go; a caller who
     * asked for a sync is waiting for the server copy, so it repeats here rather than leaving the
     * rest to the next poll. It stops on the first pass that delivers nothing, because a backend
     * that refused once will refuse the next twenty times in the same second.
     */
    public Status deliverAll() {
        Status status = status();
        for (int pass = 0; pass < MAX_PASSES && !status.complete(); pass++) {
            Status next = deliver();
            boolean stalled = next.pending() >= status.pending();
            status = next;
            if (stalled) break;
        }
        return status;
    }

    private static final int MAX_PASSES = 64;

    /** Kept so a caller can ask for delivery without knowing whether this root has two destinations. */
    public static Optional<BackendDelivery> of(Workspace ws) {
        return applies(ws) ? Optional.of(new BackendDelivery(ws)) : Optional.empty();
    }
}
