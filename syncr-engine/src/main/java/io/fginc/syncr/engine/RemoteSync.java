package io.fginc.syncr.engine;

import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Regular remote discovery for one root (SYN-018): polls the repository for
 * other clients' commits at a jittered interval, applies what arrived, and
 * publishes any local edit the application had to keep as a sibling. A
 * failing provider backs the interval off exponentially up to a bound and
 * the reason stays visible in the status; nothing is retried in a tight
 * loop, and an absent or partial listing never creates a deletion (the
 * indexer only ever adds). {@link #syncNow()} skips the wait. A paused folder
 * is not polled, except by a caller of {@link #pull()}.
 */
public final class RemoteSync implements AutoCloseable {

    /**
     * {@code interval} is the full enumeration period; {@code probeInterval}
     * how often the cheap change token is checked in between (a changed token
     * triggers a full pull at once). Providers with long polling wait for the
     * change instead of probing.
     */
    public record Settings(Duration interval, double jitter, Duration maxBackoff, Duration probeInterval) {
        public Settings(Duration interval, double jitter, Duration maxBackoff) {
            this(interval, jitter, maxBackoff, Duration.ofSeconds(5));
        }

        public static Settings defaults() {
            return new Settings(Duration.ofSeconds(60), 0.2, Duration.ofMinutes(10), Duration.ofSeconds(5));
        }
    }

    public interface Listener {
        Listener NONE = new Listener() {};

        default void pulled(Indexer.PollReport poll, Applier.Report applied) {}

        default void published(Publisher.Outcome outcome) {}

        default void note(String note) {}

        /** The store stopped answering, or answers again; said once per change, not once per attempt. */
        default void reachable(boolean yes, String why) {}

        default void fenced(String why) {}
    }

    public record Status(
            Instant lastPoll,
            Instant nextPoll,
            int consecutiveFailures,
            Optional<String> lastError,
            long commitsIndexed,
            long filesApplied,
            boolean paused,
            long polls,
            long probes,
            String detection) {}

    private final Workspace ws;
    private final ReentrantLock lock;
    private final Settings settings;
    private final Listener listener;
    private final Random jitter = new Random();
    private final ReentrantLock wake = new ReentrantLock();
    private final Condition woken = wake.newCondition();
    private volatile boolean running = true;
    private final Pause pause;
    private volatile boolean requested;
    /** The storage is owed a local commit that should not wait for the next pass. */
    private volatile boolean owed;

    volatile Indexer.PollReport discovery;
    volatile Applier.Report application;
    volatile int unfinished;
    volatile int retentionDebt;
    volatile Instant lastVerified;
    volatile boolean active;
    private volatile Instant lastPoll = Instant.EPOCH;
    private volatile Instant nextPoll = Instant.now();
    private volatile int failures;
    private volatile String lastError;
    private long commitsIndexed;
    private long filesApplied;
    private volatile long polls;
    private volatile long probes;
    private volatile Instant nextProbe = Instant.now();
    private volatile String lastToken;
    private volatile String cursor;
    /** The provider's wait for a change, while one is in flight; it outlives the passes that run meanwhile. */
    private volatile CompletableFuture<Boolean> watch;

    private volatile String detection = "polling";
    private volatile boolean fenceReported;
    private final Thread thread;

    private RemoteSync(Workspace ws, ReentrantLock lock, Settings settings, Listener listener, Pause pause) {
        this.ws = ws;
        this.pause = pause;
        this.lock = lock;
        this.settings = settings;
        this.listener = listener;
        this.thread = new Thread(this::loop, "syncr-remote " + ws.root().getFileName());
        thread.setDaemon(true);
    }

    public static RemoteSync start(Workspace ws, ReentrantLock lock, Settings settings, Listener listener) {
        RemoteSync remote = prepare(ws, lock, settings, listener, new Pause(ws));
        remote.begin();
        return remote;
    }

    /** Nothing is polled until {@link #begin()}. */
    static RemoteSync prepare(Workspace ws, ReentrantLock lock, Settings settings, Listener listener, Pause pause) {
        return new RemoteSync(ws, lock, settings, listener, pause);
    }

    /** Starts the polling thread; called once. */
    void begin() {
        thread.start();
    }

    private void loop() {
        while (running) {
            try {
                if (!pause.automaticAllowed()) {
                    if (!pause.inWindow()) requested = true;
                    wake.lock();
                    try {
                        woken.await(1000, TimeUnit.MILLISECONDS);
                    } finally {
                        wake.unlock();
                    }
                    continue;
                }
                Instant now = Instant.now();
                if (requested || !now.isBefore(nextPoll)) {
                    requested = false;
                    pull(true);
                    continue;
                }
                if (owed) {
                    deliver();
                    continue;
                }
                if (ws.provider().capabilities().longPoll() && failures == 0) {
                    if (longPoll()) {
                        pull(true);
                    }
                    continue;
                }
                if (!now.isBefore(nextProbe)) {
                    if (probe()) {
                        pull(true);
                        continue;
                    }
                }
                wake.lock();
                try {
                    if (!requested && !owed) {
                        long untilPoll =
                                Duration.between(Instant.now(), nextPoll).toMillis();
                        long untilProbe =
                                Duration.between(Instant.now(), nextProbe).toMillis();
                        long wait = Math.max(50, Math.min(untilPoll, untilProbe));
                        woken.await(wait, TimeUnit.MILLISECONDS);
                    }
                } finally {
                    wake.unlock();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** True when the cheap token moved since the last pull; the token is only trusted when the provider gives one. */
    private boolean probe() {
        nextProbe = Instant.now().plus(settings.probeInterval());
        lock.lock();
        try {
            if (!running || !pause.automaticAllowed()) return false;
            Optional<String> token = new Indexer(ws).changeToken();
            probes++;
            if (token.isEmpty()) {
                detection = "polling (no change token)";
                return false;
            }
            detection = "probing every " + settings.probeInterval().toSeconds() + " s";
            boolean moved = lastToken != null && !token.get().equals(lastToken);
            if (lastToken == null) {
                lastToken = token.get();
            }
            return moved;
        } catch (RuntimeException e) {
            fail(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            return false;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits for the provider to report a change beneath the commits, bounded by the full interval.
     * The provider blocks a thread of its own, so a requested pass, a commit to deliver or a stop
     * ends this wait at once and leaves the provider's in flight for the next call.
     */
    private boolean longPoll() throws InterruptedException {
        detection = "long polling";
        try {
            CompletableFuture<Boolean> current = watch;
            if (current == null) {
                if (cursor == null) {
                    lock.lock();
                    try {
                        if (!running || !pause.automaticAllowed()) return false;
                        cursor = ws.provider().changeCursor("commits").orElse(null);
                    } finally {
                        lock.unlock();
                    }
                    if (cursor == null) {
                        return true;
                    }
                }
                if (!running || !pause.automaticAllowed()) return false;
                long bound =
                        Math.max(1, Duration.between(Instant.now(), nextPoll).toSeconds());
                current = startWatch(cursor, Duration.ofSeconds(Math.min(bound, 480)));
                watch = current;
            }
            if (!awaitWatch(current)) return false;
            watch = null;
            probes++;
            boolean changed = current.join();
            if (changed) {
                cursor = null; // a fresh cursor after the pull covers what the pull saw
            }
            return changed;
        } catch (RuntimeException e) {
            Throwable cause = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
            fail(cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage());
            return false;
        }
    }

    /** Touches the provider alone: the workspace may close while this is still blocked. */
    private CompletableFuture<Boolean> startWatch(String from, Duration timeout) {
        StorageProvider provider = ws.provider();
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        Thread.ofPlatform()
                .daemon()
                .name("syncr-watch " + ws.root().getFileName())
                .start(() -> {
                    try {
                        result.complete(provider.awaitChange(from, timeout));
                    } catch (Throwable e) {
                        result.completeExceptionally(e);
                    } finally {
                        signal();
                    }
                });
        return result;
    }

    /** True once the provider answered; false when the loop has something else to do first. */
    private boolean awaitWatch(CompletableFuture<Boolean> current) throws InterruptedException {
        wake.lock();
        try {
            while (!current.isDone()) {
                long left = Duration.between(Instant.now(), nextPoll).toMillis();
                if (!running || requested || owed || left <= 0 || !pause.automaticAllowed()) return false;
                woken.await(Math.min(left, 1000), TimeUnit.MILLISECONDS);
            }
            return true;
        } finally {
            wake.unlock();
        }
    }

    /**
     * One discovery pass: poll, apply, publish kept local edits, apply again; failures back off.
     * Does nothing once this has been closed. This is the pass a person asked for, so it runs
     * whether or not the folder is paused.
     */
    public void pull() {
        pull(false);
    }

    /**
     * An {@code automatic} pass starts none of its steps on a paused folder, so a pause that
     * arrives during one leaves the rest to the poll that follows the resume.
     */
    private void pull(boolean automatic) {
        lock.lock();
        try {
            if (!running || held(automatic)) return;
            active = true;
            discovery = null;
            application = null;
            polls++;
            Indexer indexer = new Indexer(ws);
            Optional<String> token = ws.provider().capabilities().longPoll() ? Optional.empty() : indexer.changeToken();
            Indexer.PollReport poll = indexer.poll();
            retentionDebt = indexer.pendingRetention();
            discovery = poll;
            token.ifPresent(t -> lastToken = t);
            if (ws.fenced().isPresent()) {
                if (!fenceReported) {
                    fenceReported = true;
                    listener.note(ws.fenced().get());
                    listener.fenced(ws.fenced().get());
                }
                lastError = ws.fenced().get();
                schedule(settings.interval());
                return;
            }
            commitsIndexed += poll.indexed();
            if (held(automatic)) return;
            Applier.Report applied = new Applier(ws).apply();
            application = applied;
            filesApplied += applied.applied() + applied.deleted() + applied.directories();
            listener.pulled(poll, applied);
            if (held(automatic)) return;
            if (applied.localChanges() > 0 && !held(automatic)) {
                Publisher.Outcome outcome = new Publisher(ws).publish();
                listener.published(outcome);
                if (outcome.published() && !held(automatic)) {
                    Applier.Report again = new Applier(ws).apply();
                    application = again;
                    again.notes().forEach(listener::note);
                }
            }
            if (held(automatic)) return;
            checkpoint();
            if (held(automatic)) return;
            // A hybrid root owes the backend whatever it has retained. This runs after applying and
            // publishing so that a commit reaches the backend in the same pass that created it,
            // and it is bounded, so a long backlog costs several passes rather than one long lock.
            if (BackendDelivery.applies(ws)) {
                owed = false;
                BackendDelivery.Status delivery = new BackendDelivery(ws).deliver();
                if (delivery.objects() > 0 || !delivery.complete()) listener.note(delivery.detail());
            }
            if (held(automatic)) return;
            // A proposed sweep (SYN-028) is acknowledged once nothing is in flight here.
            try {
                new Maintenance(ws).acknowledgeIfQuiet().ifPresent(listener::note);
            } catch (RuntimeException e) {
                listener.note("maintenance: " + e.getMessage());
            }
            unfinished = application.deferredPaths()
                    + ws.state().reader().unfinishedApplies().size();
            boolean unavailable = poll.notes().stream().anyMatch(n -> n.startsWith("provider unavailable"));
            if (unavailable) {
                fail(poll.notes().getFirst());
            } else {
                boolean recovered = failures > 0;
                failures = 0;
                lastError = null;
                if (poll.gaps().none()
                        && poll.pending() == retentionDebt
                        && poll.invalid() == 0
                        && unfinished == 0
                        && BackendDelivery.of(ws)
                                .map(b -> b.status().complete())
                                .orElse(true)) lastVerified = Instant.now();
                schedule(settings.interval());
                // A manual pull runs on the caller's thread. The background loop may still
                // be asleep until the previous failure's much later retry deadline.
                if (recovered) {
                    listener.reachable(true, "");
                    wake.lock();
                    try {
                        nextProbe = Instant.now().plus(settings.probeInterval());
                        woken.signalAll();
                    } finally {
                        wake.unlock();
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            fail(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            lastPoll = Instant.now();
            active = false;
            lock.unlock();
        }
    }

    /**
     * Sends what the storage is owed, without the listing a full pass starts with. It checks first
     * that the repository has not moved on, as every publication does. Several bounded turns follow
     * each other while they make progress, each taking the lock anew.
     */
    private void deliver() {
        lock.lock();
        try {
            owed = false;
            if (!running || held(true) || !BackendDelivery.applies(ws)) return;
            active = true;
            if (new Members(ws).refreshFence().isPresent()) {
                requested = true; // the full pass reports it
                return;
            }
            BackendDelivery backend = new BackendDelivery(ws);
            long before = backend.status().pending();
            BackendDelivery.Status after = backend.deliver();
            if (after.objects() > 0 || !after.complete()) listener.note(after.detail());
            if (!after.complete() && after.pending() < before) owed = true;
        } catch (RuntimeException e) {
            fail(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            active = false;
            lock.unlock();
        }
    }

    void checkpoint() {
        try {
            new Checkpoints(ws)
                    .writeIfDue()
                    .ifPresent(w -> listener.note(
                            "wrote checkpoint " + w.actor().encoded().substring(0, 6) + "/" + w.number() + " ("
                                    + w.versions() + " versions, " + w.lastSeq() + " commits)"));
        } catch (RuntimeException e) {
            listener.note("checkpoint not written: " + e.getMessage());
        }
    }

    /** The explicit command shares the counters but never starts a second automatic pass. */
    void observed(SyncResult result, int debt) {
        polls++;
        lastPoll = Instant.now();
        discovery = result.discovery();
        application = result.application();
        retentionDebt = debt;
        commitsIndexed += discovery.indexed();
        filesApplied += application.applied() + application.deleted() + application.directories();
        unfinished = application.deferredPaths() + result.unfinished();
        if (discovery.gaps().unchecked().isPresent()) {
            fail(discovery.gaps().unchecked().get());
            return;
        }
        if (failures > 0) listener.reachable(true, "");
        failures = 0;
        lastError = result.failure().orElse(null);
        if (result.complete()) lastVerified = lastPoll;
        schedule(settings.interval());
    }

    private boolean held(boolean automatic) {
        return automatic && !pause.automaticAllowed();
    }

    void fail(String why) {
        failures++;
        // What was being waited for belongs to the connection that failed.
        watch = null;
        cursor = null;
        lastError = why;
        long base = settings.interval().toMillis();
        long backoff = Math.min(settings.maxBackoff().toMillis(), base << Math.min(failures, 20));
        schedule(Duration.ofMillis(backoff));
        nextProbe = nextPoll;
        if (failures == 1) listener.reachable(false, why);
        listener.note("remote unavailable (" + failures + " in a row), next try in " + backoff / 1000 + " s: " + why);
    }

    private void schedule(Duration in) {
        double factor = 1 + (jitter.nextDouble() * 2 - 1) * settings.jitter();
        nextPoll = Instant.now().plusMillis((long) (in.toMillis() * factor));
    }

    /** Polls as soon as the thread is free and the folder is not paused, ignoring the schedule and the backoff. */
    public void syncNow() {
        requested = true;
        signal();
    }

    /**
     * Delivers a commit that has just been retained as soon as the thread is free. A storage that
     * is failing keeps its backoff, and the pass that finds it again delivers.
     */
    void deliverSoon() {
        if (failures > 0) return;
        owed = true;
        signal();
    }

    private void signal() {
        wake.lock();
        try {
            woken.signalAll();
        } finally {
            wake.unlock();
        }
    }

    public Status status() {
        return new Status(
                lastPoll,
                nextPoll,
                failures,
                Optional.ofNullable(lastError),
                commitsIndexed,
                filesApplied,
                pause.on(),
                polls,
                probes,
                detection);
    }

    @Override
    public void close() {
        stop();
        awaitStopped(10_000);
    }

    /** Asks the loop to end after the turn it is in, and refuses every later one. */
    void stop() {
        running = false;
        // Never interrupt the loop: a thread interrupted inside H2's file I/O closes the store's channel.
        signal();
    }

    void awaitStopped(long milliseconds) {
        try {
            thread.join(Math.max(1, milliseconds)); // zero would wait for ever
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
