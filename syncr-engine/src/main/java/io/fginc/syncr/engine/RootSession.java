package io.fginc.syncr.engine;

import io.fginc.syncr.engine.peer.PeerRepository;
import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One hosted root: its workspace, the local capture loop, the remote
 * discovery loop, and the lock that serializes them (one coordinator per
 * root, ADR-020). While the folder is paused, local edits are still noticed and
 * peers are still answered, but only work a person asks for publishes, downloads,
 * applies or delivers; the folder stays paused when it is closed and opened again.
 */
public final class RootSession implements AutoCloseable {

    /** How long closing leaves the work in progress to finish before it cuts it. */
    private static final Duration DRAIN = Duration.ofSeconds(10);

    public record Status(
            java.nio.file.Path root,
            String repoId,
            String provider,
            boolean paused,
            LocalSync.Status local,
            RemoteSync.Status remote,
            int conflicts,
            // Present only for a root with two destinations: what the backend still owes.
            Optional<BackendDelivery.Status> backend) {

        public Status(
                java.nio.file.Path root,
                String repoId,
                String provider,
                boolean paused,
                LocalSync.Status local,
                RemoteSync.Status remote,
                int conflicts) {
            this(root, repoId, provider, paused, local, remote, conflicts, Optional.empty());
        }
    }

    private final java.util.concurrent.atomic.AtomicInteger manual = new java.util.concurrent.atomic.AtomicInteger();

    int manualSyncs() {
        return manual.get();
    }

    void admitSync() {
        if (manual.incrementAndGet() > ControlRequests.PER_ROOT) {
            manual.decrementAndGet();
            throw new EngineException("BUSY sync not started");
        }
    }

    void finishSync() {
        manual.decrementAndGet();
    }

    private final Workspace ws;
    private final ReentrantLock lock = new ReentrantLock(true);
    private final Pause pause;
    private final LocalSync local;
    private final RemoteSync remote;
    private final Optional<PeerReplicator> peer;
    private final Listener listener;
    private volatile boolean repairing;

    private boolean begun;
    private boolean closed;
    /** The conflict count from the last status read taken while the root was idle. */
    private volatile int conflicts;

    private RootSession(
            Workspace ws, LocalSync.Settings localSettings, RemoteSync.Settings remoteSettings, Listener listener)
            throws IOException {
        this.ws = ws;
        this.listener = listener;
        this.pause = new Pause(ws);
        pause.opening();
        this.local = LocalSync.prepare(
                ws,
                localSettings,
                new LocalSync.Listener() {
                    /** Repeated every few seconds for as long as its cause lasts. */
                    private String failure = "";

                    private String refusal = "";

                    @Override
                    public void published(Publisher.Outcome outcome) {
                        failure = "";
                        // An epoch or re-creation fence is reported by discovery, which finds it.
                        String refused =
                                "FENCED".equals(outcome.state()) && ws.fenced().isEmpty()
                                        ? String.join("; ", outcome.notes())
                                        : "";
                        if (!refused.isEmpty() && !refused.equals(refusal)) {
                            listener.happened(ws, EventLog.Type.PROBLEM, "", refused);
                        }
                        refusal = refused;
                        listener.published(ws, outcome);
                        if (outcome.published()) deliverSoon();
                    }

                    @Override
                    public void note(String note) {
                        listener.note(ws, note);
                        if (note.startsWith("capture failed") && !note.equals(failure)) {
                            failure = note;
                            listener.happened(ws, EventLog.Type.PROBLEM, "", note);
                        }
                    }
                },
                lock,
                pause);
        RemoteSync.Listener remoteListener = new RemoteSync.Listener() {
            @Override
            public void pulled(Indexer.PollReport poll, Applier.Report applied) {
                listener.pulled(ws, poll, applied);
            }

            @Override
            public void published(Publisher.Outcome outcome) {
                listener.published(ws, outcome);
            }

            @Override
            public void note(String note) {
                listener.note(ws, note);
            }

            @Override
            public void reachable(boolean yes, String why) {
                if (yes) local.retryNow();
                listener.happened(ws, yes ? EventLog.Type.REACHABLE : EventLog.Type.UNREACHABLE, "", why);
            }

            @Override
            public void fenced(String why) {
                listener.happened(ws, EventLog.Type.PROBLEM, "", why);
            }
        };
        this.remote = RemoteSync.prepare(ws, lock, remoteSettings, remoteListener, pause);
        pause.onExpiry(() -> {
            local.scanSoon();
            remote.syncNow();
        });
        this.peer = ws.retainedStore().isPresent()
                ? Optional.of(new PeerReplicator(ws, lock, listener, pause))
                : Optional.empty();
    }

    /**
     * A folder with both direct devices and a storage commits locally first. The storage is owed
     * that commit, and the device may go to sleep before the next scheduled pass.
     */
    private void deliverSoon() {
        if (BackendDelivery.applies(ws)) remote.deliverSoon();
    }

    public interface Listener {
        Listener NONE = new Listener() {};

        default void published(Workspace ws, Publisher.Outcome outcome) {}

        default void pulled(Workspace ws, Indexer.PollReport poll, Applier.Report applied) {}

        default void note(Workspace ws, String note) {}

        /** Something for the event log that no publication or pull reports. */
        default void happened(Workspace ws, EventLog.Type type, String path, String detail) {}
    }

    /** {@link #prepare}, then {@link #begin}. Takes ownership of {@code ws}: it is closed with the session. */
    public static RootSession start(
            Workspace ws, LocalSync.Settings localSettings, RemoteSync.Settings remoteSettings, Listener listener)
            throws IOException {
        RootSession session = prepare(ws, localSettings, remoteSettings, listener);
        session.begin();
        return session;
    }

    /**
     * A session that watches its folder but neither publishes nor polls until {@link #begin()}, so
     * that the slow part of opening is over before the caller decides whether it still wants it.
     * Takes ownership of {@code ws} even when it fails.
     */
    static RootSession prepare(
            Workspace ws, LocalSync.Settings localSettings, RemoteSync.Settings remoteSettings, Listener listener)
            throws IOException {
        try {
            return new RootSession(ws, localSettings, remoteSettings, listener);
        } catch (IOException | RuntimeException e) {
            ws.close();
            throw e;
        }
    }

    /** Starts the workers; called once, and only starts threads, so it can run under a lock. */
    synchronized void begin() {
        if (begun || closed) throw new IllegalStateException("session already started or closed");
        pause.activate();
        begun = true;
        local.begin();
        remote.begin();
    }

    /** Waits for the root's turn; refused once the session is closing, however long ago the caller queued. */
    void enter() {
        lock.lock();
        try {
            pause.requireHosted();
        } catch (RuntimeException e) {
            lock.unlock();
            throw e;
        }
    }

    public record PolicyPreview(String revision, String report) {}

    /** Preview and confirmation use the same live folder under the coordinator, without starting a sync. */
    public PolicyPreview policy(String direction, String hours, String confirmation) throws IOException {
        SyncPolicy next = SyncPolicy.parse(direction, hours);
        enter();
        try {
            var preview = next.preview(ws);
            if (confirmation != null) {
                if (!confirmation.equals(preview.revision()))
                    throw new EngineException("Folder or settings changed. Preview the policy again.");
                ws.changePolicy(next);
                local.scanSoon();
                remote.syncNow();
                listener.happened(ws, EventLog.Type.SETTING, "", "Sync policy changed: " + direction);
            }
            return preview;
        } finally {
            lock.unlock();
        }
    }

    public Workspace workspace() {
        return ws;
    }

    /** The lock that serializes this root's work; the tests hold it to stand in for a sync. */
    ReentrantLock coordinatorLock() {
        return lock;
    }

    /** The retained-history replicator, when this root was initialized for direct P2P sync. */
    public Optional<PeerReplicator> peerReplicator() {
        return peer;
    }

    /** The authenticated endpoint adapter for this root, when it is a P2P root. */
    public Optional<PeerRepository> peerRepository() {
        return ws.retainedStore().map(store -> (PeerRepository) new WorkspacePeerRepository(ws, store.generation()));
    }

    /** Returns without waiting for the publication, pull step or peer turn that is running; it finishes. */
    public synchronized void pause() {
        pause.requireHosted();
        if (!pause.on()) listener.happened(ws, EventLog.Type.PAUSED, "", "");
        pause.set();
    }

    public synchronized void pauseUntil(java.time.Instant deadline) {
        pause.setUntil(deadline);
        listener.happened(ws, EventLog.Type.PAUSED, "", "until " + deadline);
    }

    /** Scans the folder and polls at once, so what changed on either side during the pause arrives. */
    public synchronized void resume() {
        pause.requireHosted();
        boolean paused = pause.on();
        local.resume();
        remote.syncNow();
        if (paused) listener.happened(ws, EventLog.Type.RESUMED, "", "");
    }

    /**
     * Pull, then publish, then hand what was published to the backend, on the caller's thread. A
     * paused folder is synchronized this once and stays paused.
     */
    public Publisher.Outcome syncNow() throws IOException {
        return synchronize().publication();
    }

    public SyncResult synchronize() throws IOException {
        enter();
        try {
            remote.active = true;
            return ManualSync.run(ws, local, remote, listener).result();
        } catch (IOException | RuntimeException e) {
            remote.fail(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            throw e;
        } finally {
            remote.active = false;
            lock.unlock();
        }
    }

    Destination backendStatus(Status st) {
        var poll = remote.discovery;
        var publication = local.lastOutcome;
        var problem = st.remote().lastError();
        long pending = st.local().pending()
                + st.local().unstable().size()
                + remote.unfinished
                + st.backend().map(BackendDelivery.Status::pending).orElse(0L);
        if (poll != null)
            pending += Math.max(
                    poll.pending() - remote.retentionDebt, poll.gaps().commits().size());
        Destination.State state;
        String detail = problem.orElse(null);
        if (st.paused()) state = Destination.State.PAUSED;
        else if (remote.active || local.active) state = Destination.State.ACTIVE;
        else if (local.captureFailure != null) {
            state = Destination.State.FAILED;
            detail = local.captureFailure;
        } else if (problem.isPresent())
            state = st.remote().consecutiveFailures() > 0 ? Destination.State.OFFLINE : Destination.State.FAILED;
        else if (poll == null) state = Destination.State.UNKNOWN;
        else if (poll.invalid() > 0
                || poll.gaps().commits().stream().anyMatch(c -> c.state() == Gaps.State.REFUSED)
                || st.conflicts() > 0) state = Destination.State.NEEDS_ATTENTION;
        else if (poll.gaps().unchecked().isPresent()) {
            state = Destination.State.UNKNOWN;
            detail = poll.gaps().unchecked().get();
        } else if (publication != null && !SyncResult.publishedOrIdle(publication)) {
            state = Destination.State.FAILED;
            detail = publication.state();
        } else if (pending > 0) state = Destination.State.PENDING;
        else if (remote.lastVerified == null || publication == null) state = Destination.State.UNKNOWN;
        else state = Destination.State.SYNCED;
        return new Destination("backend", state, pending, remote.lastVerified, detail);
    }

    /**
     * {@code syncr verify}: local checksums, or {@code --full} against the store.
     */
    public Verifier.Report verify() {
        return verify(false);
    }

    static String checked(Verifier.Report r) {
        return r.filesChecked() + " files, " + r.problems().size() + " problems";
    }

    public Verifier.Report verify(boolean full) {
        if (repairing) {
            throw new EngineException("repair is running");
        }
        enter();
        try {
            if (repairing) {
                throw new EngineException("repair is running");
            }
            Verifier.Report r = new Verifier(ws).verify(full);
            listener.note(
                    ws,
                    (full ? "full verify: " : "verified: ")
                            + r.filesChecked()
                            + " files, "
                            + r.objectsChecked()
                            + " objects, "
                            + r.problems().size()
                            + " problems");
            for (String p : r.problems()) {
                listener.note(ws, "verify: " + p);
            }
            listener.happened(ws, EventLog.Type.CHECKED, "", checked(r));
            return r;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Republish current files whose store objects are missing or corrupt,
     * from the local copies ({@code syncr repair}).
     */
    public Repairer.Report repair() {
        enter();
        repairing = true;
        try {
            Repairer.Report r = new Repairer(ws).repair();
            for (String n : r.notes()) {
                listener.note(ws, "repair: " + n);
            }
            listener.note(ws, r.finished());
            listener.happened(ws, EventLog.Type.REPAIRED, "", r.summary());
            return r;
        } catch (IOException e) {
            listener.note(ws, "repair finished: failed: " + e.getMessage());
            throw new EngineException(e.getMessage(), e);
        } finally {
            repairing = false;
            lock.unlock();
        }
    }

    /**
     * Applies the folder's ignore file to the running session. Deliberately not under the root's
     * lock: this touches no repository state, and waiting for a sync would make saving rules from
     * the web interface hang exactly as long as the sync it is trying to shrink.
     */
    public void reloadIgnoreRules() throws java.io.IOException {
        local.reloadIgnoreRules();
    }

    // These three only read the index, which answers between two of its own transactions. Under the
    // root's lock each of them would wait for a running sync, so for the whole upload of a large file.

    /** The open conflicts of this root. */
    public java.util.List<Conflicts.Conflict> conflicts() {
        return new Conflicts(ws).list();
    }

    public ConflictReview previewConflict(io.fginc.syncr.model.RepositoryPath path, String choice, boolean showText)
            throws IOException {
        enter();
        try {
            return new Resolver(ws).preview(path, choice, showText);
        } finally {
            lock.unlock();
        }
    }

    public Resolver.Outcome confirmConflict(io.fginc.syncr.model.RepositoryPath path, String choice, String revision)
            throws IOException {
        enter();
        try {
            var outcome = new Resolver(ws).confirm(path, choice, revision);
            listener.happened(ws, EventLog.Type.RESOLVED, path.value(), "");
            return outcome;
        } finally {
            lock.unlock();
        }
    }

    public Resolver.Outcome resolve(io.fginc.syncr.model.RepositoryPath path, io.fginc.syncr.model.VersionId keep)
            throws IOException {
        enter();
        try {
            var outcome = new Resolver(ws).resolve(path, keep);
            listener.happened(ws, EventLog.Type.RESOLVED, path.value(), "");
            return outcome;
        } finally {
            lock.unlock();
        }
    }

    public Resolver.Outcome discard(io.fginc.syncr.model.RepositoryPath path) throws IOException {
        enter();
        try {
            var outcome = new Resolver(ws).discard(path);
            listener.happened(ws, EventLog.Type.RESOLVED, path.value(), "");
            return outcome;
        } finally {
            lock.unlock();
        }
    }

    /** One directory of the folder with each entry's state (SYN-040). */
    public Browser.Listing browse(java.util.Optional<io.fginc.syncr.model.RepositoryPath> directory) {
        return new Browser(ws).list(directory);
    }

    public java.util.List<History.Entry> history(io.fginc.syncr.model.RepositoryPath path) {
        return new History(ws).list(path);
    }

    public History.Outcome restoreVersion(
            io.fginc.syncr.model.RepositoryPath path, io.fginc.syncr.model.VersionId version) throws IOException {
        enter();
        try {
            var outcome = new History(ws).restoreInPlace(path, version);
            if (outcome.published().isPresent()) listener.happened(ws, EventLog.Type.RESTORED, path.value(), "");
            return outcome;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Never waits for the work it reports on. The web interface polls this every two seconds, and
     * a first sync holds the root's lock for the length of its upload: a status call that queued
     * behind one parked every request thread the interface had until the sync finished, so adding
     * a folder made the whole page stop answering. The count is read when the root is idle and
     * repeated while it is busy; the next poll after the sync corrects it.
     */
    public Status status() {
        if (lock.tryLock()) {
            try {
                if (phase() == Pause.Phase.ACTIVE || phase() == Pause.Phase.PAUSED) {
                    conflicts = new Conflicts(ws).list().size();
                }
            } finally {
                lock.unlock();
            }
        }
        return new Status(
                ws.root(),
                ws.config().repoId().encoded(),
                ws.config().providerId(),
                pause.on(),
                local.status(),
                remote.status(),
                conflicts,
                // Read the local delivery watermark even while busy. Cached success can predate a new commit.
                BackendDelivery.of(ws).map(BackendDelivery::status));
    }

    /**
     * Ends this root's work and releases its folder. From the first moment no worker, peer turn or
     * manual operation can start. The work in progress is given ten seconds, then the edits the
     * watcher already signalled are published, unless the folder is paused. Work that takes longer
     * is cut at its next object, which leaves an interrupted publication for the next session to
     * finish; a request the store has not answered ten seconds after that is left to end by itself,
     * and nothing follows it.
     * Safe to call again: a second caller waits for the first.
     */
    @Override
    public void close() {
        close(DRAIN);
    }

    /** Revoke admission at detachment, before draining outside the registry monitor. */
    void stopAdmission() {
        pause.stopping();
    }

    Pause.Phase phase() {
        return pause.phase();
    }

    synchronized void close(Duration drain) {
        if (closed) return;
        closed = true;
        stopAdmission();
        peer.ifPresent(PeerReplicator::retire);
        remote.stop();
        local.stop();
        if (!begun) {
            // Nothing was ever published from here, so what the watcher saw is not ours to publish.
            local.abandon();
            ws.close();
            pause.removed();
            return;
        }
        long deadline = System.nanoTime() + drain.toNanos();
        remote.awaitStopped(millisUntil(deadline));
        local.awaitStopped(millisUntil(deadline));
        boolean idle = acquire(millisUntil(deadline));
        boolean cut = !idle;
        if (cut) {
            ws.stopPublishing();
            listener.note(ws, "closing: cut the work in progress; it resumes when the folder is hosted again");
            idle = acquire(drain.toMillis());
        }
        try {
            if (!cut) local.flush();
            local.abandon();
            // Closed even when the lock never came: the store refuses whatever is still running.
            ws.close();
        } finally {
            pause.removed();
            if (idle) lock.unlock();
        }
    }

    private static long millisUntil(long deadline) {
        return Math.max(0, (deadline - System.nanoTime()) / 1_000_000);
    }

    private boolean acquire(long milliseconds) {
        try {
            return lock.tryLock(milliseconds, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return lock.tryLock();
        }
    }
}
