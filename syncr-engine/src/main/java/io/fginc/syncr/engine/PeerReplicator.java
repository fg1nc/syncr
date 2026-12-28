package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.engine.peer.PeerException;
import io.fginc.syncr.engine.peer.PeerRepository;
import io.fginc.syncr.engine.peer.PeerSession;
import io.fginc.syncr.engine.peer.PeerWire;
import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.state.h2.CommitLog;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pull-based peer replication over an already authenticated session. Each call advances one
 * inventory page, bounded durable dependency work, and one fair STATUS page. A daemon may call
 * this on either end independently; reconnect always resumes from durable discovery and receipts.
 * Network serving never takes the root coordinator lock, so opposite-direction pulls cannot
 * deadlock each other. Local capture, receiving/indexing, and application share that lock.
 * A paused folder still serves its peers; {@link #automaticTurn} does nothing on it.
 */
public final class PeerReplicator {
    public record Report(
            int discovered,
            int downloaded,
            int retained,
            int indexed,
            int invalid,
            int pending,
            int receipts,
            boolean inventoryComplete) {}

    private static final long STATUS_INTERVAL_NANOS =
            java.time.Duration.ofSeconds(5).toNanos();
    private final Workspace ws;
    private final RetainedStore retained;
    private final PeerHistory history;
    private final PeerProgress progress;
    private final ReentrantLock lock;
    private final RootSession.Listener listener;
    private final Pause pause;
    private final Map<PeerSession, Long> statusPoll = new WeakHashMap<>();
    private boolean inventoryComplete;
    private volatile boolean retired;

    public PeerReplicator(Workspace ws) {
        this(ws, new ReentrantLock());
    }

    /** Supply the same lock to LocalSync when a coordinator runs capture and replication together. */
    public PeerReplicator(Workspace ws, ReentrantLock lock) {
        this(ws, lock, RootSession.Listener.NONE, new Pause(ws));
    }

    PeerReplicator(Workspace ws, ReentrantLock lock, RootSession.Listener listener, Pause pause) {
        this.pause = pause;
        this.listener = listener;
        this.ws = ws;
        this.retained = ws.retainedStore().orElseThrow(() -> new IllegalArgumentException("peer root required"));
        this.history = new PeerHistory(ws);
        this.progress = new PeerProgress(ws);
        this.lock = java.util.Objects.requireNonNull(lock);
    }

    /**
     * Refuses every later turn, including one already waiting for the root's lock. The peer
     * runtime keeps its own reference to this object, so closing the root has to end it here.
     */
    void retire() {
        retired = true;
    }

    private void requireHosted() {
        pause.requireHosted();
        if (retired) throw new EngineException(ws.root() + " is no longer hosted");
    }

    public PeerSession.ActiveHandler handler() {
        return this::handle;
    }

    private void requireSession(PeerSession session) throws PeerException {
        if (!session.authenticated()
                || !session.peerOpen().repoId().equals(ws.config().repoId().hex())) {
            throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
        }
        if (session.peerOpen().B() != ws.config().size().b()) {
            throw new PeerException(PeerException.Code.INVALID_OBJECT);
        }
    }

    private PeerSession.Reply handle(PeerSession session, Map<String, Object> request) throws IOException {
        requireSession(session);
        try {
            return switch (PeerWire.string(request, "op")) {
                case "INVENTORY" -> {
                    RetainedStore.Page page = retained.inventory(
                            retained.generation(),
                            decimal(request.get("after")),
                            nullableDecimal(request.get("through")),
                            session.limits().maxEntries(),
                            session.limits().maxFrameBytes());
                    if (!page.entries().isEmpty() && ws.bulkReview().forwardingBlocked()) {
                        throw new PeerException(PeerException.Code.RETRY_LATER);
                    }
                    yield new PeerSession.ControlReply(PeerWire.message(
                            "INVENTORY_PAGE",
                            "storeGeneration",
                            page.generation().hex(),
                            "through",
                            Long.toString(page.through()),
                            "entries",
                            page.entries().stream()
                                    .map(entry -> PeerWire.message(
                                            null,
                                            "offset",
                                            Long.toString(entry.offset()),
                                            "root",
                                            refJson(entry.root())))
                                    .toList(),
                            "next",
                            Long.toString(page.next()),
                            "done",
                            page.done()));
                }
                case "GET_OBJECT" -> {
                    RetainedStore.Ref ref = new RetainedStore.Ref(
                            new ObjectKey(PeerWire.string(request, "namespace"), PeerWire.string(request, "name")),
                            ws.config().size().b(),
                            PeerWire.string(request, "expectedHash"));
                    // Admission has already been reserved by PeerSession. Exact reads reject partial history.
                    var input = retained.openExact(ref);
                    yield new PeerSession.ObjectReply(
                            ref.key().namespace(),
                            ref.key().name(),
                            new PeerRepository.Control(ref.hash(), ref.B(), output -> {
                                try (input;
                                        var task = ws.activity.start("peer", "Sending", "objects", 1, ref.B())) {
                                    byte[] buffer = new byte[Math.min(256 * 1024, ref.B())];
                                    for (int count; (count = input.read(buffer)) >= 0; ) {
                                        if (count > 0) output.write(buffer, 0, count);
                                    }
                                    task.finished(ref, ref.B());
                                }
                            }));
                }
                case "STATUS" -> {
                    List<Map<String, Object>> entries = new ArrayList<>();
                    for (Object value : list(request.get("commits"))) {
                        RetainedStore.Ref ref = readRef(value);
                        if (ref.B() != ws.config().size().b())
                            throw new PeerException(PeerException.Code.INVALID_OBJECT);
                        entries.add(statusJson(ref));
                    }
                    yield new PeerSession.ControlReply(PeerWire.message(
                            "STATUS_RESULT",
                            "storeGeneration",
                            retained.generation().hex(),
                            "entries",
                            entries));
                }
                default -> throw new PeerException(PeerException.Code.NOT_FOUND);
            };
        } catch (IllegalArgumentException e) {
            throw new PeerException(PeerException.Code.INVALID_OBJECT);
        } catch (StorageException e) {
            throw new PeerException(
                    e.kind() == FailureKind.NOT_FOUND ? PeerException.Code.NOT_FOUND : PeerException.Code.RETRY_LATER);
        }
    }

    private Map<String, Object> statusJson(RetainedStore.Ref ref) {
        PeerHistory.Status status = history.status(ref);
        String state = status.state();
        boolean indexed = false;
        String error = status.error();
        if (ref.key().namespace().startsWith("commits/")) {
            ActorId actor = new ActorId(ref.key().namespace().split("/")[1]);
            long sequence = Long.parseLong(ref.key().name());
            Optional<CommitLog.Entry> known =
                    ws.state().transaction(tx -> tx.commitLog().get(actor, sequence));
            if (known.isPresent()
                    && known.get().wireHash().filter(ref.hash()::equals).isPresent()) {
                if (known.get().state() == CommitLog.State.INDEXED) {
                    indexed = true;
                    state = "INDEXED";
                    error = null;
                } else if (known.get().state() == CommitLog.State.INVALID) {
                    state = "INVALID";
                    error = "INVALID_OBJECT";
                }
            }
        }
        PeerProgress.Application application = indexed ? progress.application() : null;
        return PeerWire.message(
                null,
                "root",
                refJson(ref),
                "state",
                state,
                "retained",
                status.retained(),
                "indexed",
                indexed,
                "application",
                application == null
                        ? null
                        : PeerWire.message(
                                null,
                                "projectionToken",
                                application.projectionToken(),
                                "state",
                                application.state(),
                                "pendingPaths",
                                Long.toString(application.pendingPaths())),
                "error",
                error);
    }

    /** What one {@link #automaticTurn} received and applied. */
    record Turn(Report report, Applier.Report applied) {}

    /**
     * {@link #replicate} then {@link #apply} on the scheduler's own initiative; empty when the
     * folder is paused. A pause that arrives in between keeps the received history unapplied.
     */
    Optional<Turn> automaticTurn(PeerSession session, int maximumWork) throws IOException {
        Optional<Report> report = replicate(session, maximumWork, true);
        if (report.isEmpty()) return Optional.empty();
        return apply(true).map(applied -> new Turn(report.get(), applied));
    }

    private boolean held(boolean automatic) {
        return automatic && !pause.automaticAllowed();
    }

    /**
     * One bounded turn; retryable transport failures leave the exact durable work in place. This
     * is the turn a person asked for, so it runs whether or not the folder is paused.
     */
    public Report replicate(PeerSession session, int maximumWork) throws IOException {
        return replicate(session, maximumWork, false).orElseThrow();
    }

    @SuppressWarnings("try")
    private Optional<Report> replicate(PeerSession session, int maximumWork, boolean automatic) throws IOException {
        if (maximumWork < 1 || maximumWork > 128) throw new IllegalArgumentException("work budget must be 1..128");
        requireSession(session);
        lock.lock();
        try {
            requireHosted();
            if (held(automatic)) return Optional.empty();
            PeerProgress.Cursor cursor =
                    progress.cursor(session.peerDeviceId(), session.peerOpen().storeGeneration());
            Map<String, Object> response = null;
            try {
                response = session.request(PeerWire.message(
                        "INVENTORY",
                        "after",
                        Long.toString(cursor.after()),
                        "through",
                        cursor.through() == null ? null : Long.toString(cursor.through())));
            } catch (PeerException e) {
                if (e.code() == PeerException.Code.INVALID_OBJECT && cursor.after() > 0) {
                    progress.reset(session.peerDeviceId(), session.peerOpen().storeGeneration());
                    inventoryComplete = false;
                }
                if (e.code() != PeerException.Code.RETRY_LATER) throw e;
                // The sender may be indexing a retained chain or awaiting review.
                // Keep the cursor unchanged and the baseline incomplete. Both peers
                // must still advance previously discovered dependencies this turn.
                inventoryComplete = false;
            }
            int discovered = 0;
            if (response != null) {
                RetainedStore.Page page = inventoryPage(session, response);
                progress.discover(session.peerDeviceId(), session.peerOpen().storeGeneration(), page);
                inventoryComplete = page.done();
                discovered = page.entries().size();
            }
            PeerHistory.Step step;
            int indexed = 0;
            try (var task = ws.activity.unknown("peer", "Receiving");
                    var admission = session.reserveObjectWork()) {
                step = history.advance(
                        (ref, output) -> {
                            PeerSession.ObjectReceipt received = session.getObject(
                                    ref.key().namespace(), ref.key().name(), ref.hash(), output);
                            if (received.bytes() != ref.B()) throw new PeerException(PeerException.Code.INVALID_OBJECT);
                        },
                        maximumWork);
                for (RetainedStore.Ref ref : history.readyToIndex(maximumWork)) {
                    if (new Indexer(ws).ingestExact(ref) == CommitLog.State.INDEXED) indexed++;
                }
            }
            int receipts = pollStatus(session, step.advanced() > 0 || indexed > 0 || discovered > 0);
            int pending = (int) Math.min(Integer.MAX_VALUE, step.pending() + history.pendingIndexCommits());
            return Optional.of(new Report(
                    discovered,
                    step.downloaded(),
                    step.retained(),
                    indexed,
                    step.invalid(),
                    pending,
                    receipts,
                    inventoryComplete));
        } catch (IllegalArgumentException e) {
            throw new PeerException(PeerException.Code.INVALID_OBJECT);
        } finally {
            lock.unlock();
        }
    }

    private int pollStatus(PeerSession session, boolean changed) throws IOException {
        String device = session.peerDeviceId(), generation = session.peerOpen().storeGeneration();
        long offset = progress.statusCursor(device, generation, ws.epoch());
        long now = System.nanoTime();
        Long last = statusPoll.get(session);
        if (!changed && offset == 0 && last != null && now - last < STATUS_INTERVAL_NANOS) return 0;
        int limit = Math.min(
                session.limits().maxEntries(), Math.max(1, (session.limits().maxFrameBytes() - 256) / 600));
        RetainedStore.Page page;
        try {
            page = retained.inventory(
                    retained.generation(), offset, null, limit, session.limits().maxFrameBytes());
        } catch (IllegalArgumentException e) {
            page = retained.inventory(
                    retained.generation(), 0, null, limit, session.limits().maxFrameBytes());
        }
        List<RetainedStore.Ref> roots = page.entries().stream()
                .map(RetainedStore.Entry::root)
                .filter(ref -> ref.key().namespace().startsWith("commits/"))
                .toList();
        List<PeerProgress.Receipt> receipts = new ArrayList<>();
        if (!roots.isEmpty()) {
            Map<String, Object> response = session.request(PeerWire.message(
                    "STATUS",
                    "commits",
                    roots.stream().map(PeerReplicator::refJson).toList()));
            requireResponse(session, response, "STATUS_RESULT", generation);
            List<?> entries = list(response.get("entries"));
            if (entries.size() != roots.size()) throw new PeerException(PeerException.Code.INVALID_OBJECT);
            for (int i = 0; i < roots.size(); i++) {
                Map<String, Object> entry = object(entries.get(i));
                RetainedStore.Ref ref = readRef(entry.get("root"));
                if (!ref.equals(roots.get(i))) throw new PeerException(PeerException.Code.INVALID_OBJECT);
                Map<String, Object> app = entry.get("application") == null ? null : object(entry.get("application"));
                receipts.add(new PeerProgress.Receipt(
                        ref,
                        PeerWire.string(entry, "state"),
                        bool(entry.get("retained")),
                        bool(entry.get("indexed")),
                        app == null
                                ? null
                                : new PeerProgress.Application(
                                        PeerWire.string(app, "projectionToken"),
                                        PeerWire.string(app, "state"),
                                        decimal(app.get("pendingPaths"))),
                        (String) entry.get("error")));
            }
        }
        progress.receipts(device, generation, ws.epoch(), receipts, page.done() ? 0 : page.next());
        if (page.done()) statusPoll.put(session, now);
        return receipts.size();
    }

    /**
     * Recovers the application journal, applies causal heads, then captures any preserved local
     * siblings. Like {@link #replicate}, it runs whether or not the folder is paused.
     */
    public Applier.Report apply() throws IOException {
        return apply(false).orElseThrow();
    }

    private Optional<Applier.Report> apply(boolean automatic) throws IOException {
        lock.lock();
        try {
            requireHosted();
            if (held(automatic)) return Optional.empty();
            if (ws.fenced().isPresent()) throw new EngineException(ws.fenced().get());
            synchronized (ws.peerVerification) {
                if (ws.peerVerification.current(ws)) {
                    return Optional.of(new Applier.Report(0, 0, 0, 0, List.of()));
                }
                ws.peerVerification.revision = -1;
                var result = applyPending(automatic);
                ws.peerVerification.verified(ws);
                return result;
            }
        } finally {
            lock.unlock();
        }
    }

    /** A cache hit never writes an acknowledgement. PeerProgress still fences it by revision. */
    static final class Verification {
        private long revision = -1;
        private long verifiedAt;
        java.util.function.LongSupplier clock = System::nanoTime;

        boolean current(Workspace ws) {
            return revision >= 0
                    && clock.getAsLong() - verifiedAt < java.util.concurrent.TimeUnit.MINUTES.toNanos(1)
                    && ws.state().reader().idlePeerRevision() == revision;
        }

        void verified(Workspace ws) {
            revision = ws.state().reader().idlePeerRevision();
            verifiedAt = clock.getAsLong();
        }
    }

    private Optional<Applier.Report> applyPending(boolean automatic) throws IOException {
        if (!progress.baselineReady()
                && (!inventoryComplete
                        || history.pendingCommits() != 0
                        || history.invalidCommits() != 0
                        || history.pendingIndexCommits() != 0)) {
            return Optional.of(
                    new Applier.Report(0, 0, 0, 0, List.of("peer baseline is waiting for complete validated history")));
        }
        Applier.Report report = new Applier(ws).apply();
        listener.pulled(ws, new Indexer.PollReport(0, 0, 0, 0, List.of(), Gaps.of(ws, Optional.empty())), report);
        if (!progress.baselineReady()) {
            boolean unfinished = ws.state().transaction(tx -> {
                try (var p = tx.connection()
                                .prepareStatement(
                                        "SELECT 1 FROM apply_journal WHERE state NOT IN ('MATERIALIZED','LOCAL_CHANGED') FETCH FIRST 1 ROW ONLY");
                        var rs = p.executeQuery()) {
                    return rs.next();
                }
            });
            if (unfinished) return Optional.of(report);
            progress.acceptBaseline();
        }
        if (report.localChanges() > 0 && !held(automatic)) {
            Publisher.Outcome published = new Publisher(ws).publish();
            listener.published(ws, published);
            if (published.published() && !held(automatic)) new Applier(ws).apply();
        }
        return Optional.of(report);
    }

    static Map<String, Object> refJson(RetainedStore.Ref ref) {
        return PeerWire.message(
                null, "namespace", ref.key().namespace(), "name", ref.key().name(), "B", ref.B(), "hash", ref.hash());
    }

    private static RetainedStore.Ref readRef(Object value) {
        Map<String, Object> ref = object(value);
        return new RetainedStore.Ref(
                new ObjectKey(PeerWire.string(ref, "namespace"), PeerWire.string(ref, "name")),
                ((Number) ref.get("B")).intValue(),
                PeerWire.string(ref, "hash"));
    }

    private RetainedStore.Page inventoryPage(PeerSession session, Map<String, Object> response) throws PeerException {
        requireResponse(session, response, "INVENTORY_PAGE", session.peerOpen().storeGeneration());
        List<RetainedStore.Entry> entries = new ArrayList<>();
        for (Object value : list(response.get("entries"))) {
            Map<String, Object> entry = object(value);
            RetainedStore.Ref ref = readRef(entry.get("root"));
            if (ref.B() != ws.config().size().b()) throw new PeerException(PeerException.Code.INVALID_OBJECT);
            entries.add(new RetainedStore.Entry(decimal(entry.get("offset")), ref));
        }
        return new RetainedStore.Page(
                new Identifier(HexFormat.of().parseHex(session.peerOpen().storeGeneration())),
                decimal(response.get("through")),
                entries,
                decimal(response.get("next")),
                bool(response.get("done")));
    }

    private static void requireResponse(PeerSession session, Map<String, Object> response, String op, String generation)
            throws PeerException {
        if (!op.equals(response.get("op")) || !generation.equals(response.get("storeGeneration"))) {
            session.close();
            throw new PeerException(PeerException.Code.INVALID_OBJECT);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?>)) throw new IllegalArgumentException("expected object");
        return (Map<String, Object>) value;
    }

    private static List<?> list(Object value) {
        if (!(value instanceof List<?> values)) throw new IllegalArgumentException("expected list");
        return values;
    }

    private static boolean bool(Object value) {
        if (!(value instanceof Boolean result)) throw new IllegalArgumentException("expected boolean");
        return result;
    }

    private static Long nullableDecimal(Object value) {
        return value == null ? null : decimal(value);
    }

    private static long decimal(Object value) {
        if (!(value instanceof String text) || !text.matches("0|[1-9][0-9]*")) {
            throw new IllegalArgumentException("expected canonical decimal");
        }
        return Long.parseLong(text);
    }
}
