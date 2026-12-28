package io.fginc.syncr.engine;

import io.fginc.syncr.filesystem.DirtyPaths;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.filesystem.Watcher;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Continuous local change capture for one root (SYN-017): watcher signals,
 * coalesced with a quiet period and a bounded delay, trigger a publication;
 * a periodic scan catches what the watcher missed and is the only trigger
 * in scan-only mode; a rarer scrub rehashes every file. Files still
 * changing when captured are retried with visible status, and a
 * publication the storage refused is tried again at growing intervals. Nothing here
 * talks to the repository beyond publishing: discovery and application are
 * the remote half (SYN-018), and the daemon composes both (SYN-019).
 */
public final class LocalSync implements AutoCloseable {

    /** Timings; scan-only mode scans more often because nothing else notices changes. */
    public record Settings(
            Duration quiet,
            Duration maxDelay,
            Duration scanInterval,
            Duration scanOnlyInterval,
            Duration scrubInterval) {
        public static Settings defaults() {
            return new Settings(
                    Duration.ofMillis(500),
                    Duration.ofSeconds(5),
                    Duration.ofMinutes(5),
                    Duration.ofSeconds(30),
                    Duration.ofHours(24));
        }
    }

    /** What happened, for a CLI or daemon to show. */
    public interface Listener {
        Listener NONE = new Listener() {};

        default void published(Publisher.Outcome outcome) {}

        default void note(String note) {}
    }

    public record Status(
            Watcher.Status watcher,
            int pending,
            Instant lastScan,
            Instant lastScrub,
            Set<String> unstable,
            boolean running,
            boolean paused) {}

    private final Workspace ws;
    private final Settings settings;
    private final Listener listener;
    private final Publisher.Hooks hooks;
    private final DirtyPaths dirty = new DirtyPaths();
    private final Watcher.Registrar registrar;
    /** Replaced when the folder's ignore rules change; a watcher's filter is fixed at its start. */
    private volatile Watcher watcher;

    private final ReentrantLock publishing;
    private final Pause pause;
    private final Set<String> unstable = new TreeSet<>();
    volatile Publisher.Outcome lastOutcome;
    volatile String captureFailure;
    volatile boolean active;
    /** When to try again what the last capture could not publish; null when nothing waits. */
    private volatile Instant retryAt;
    /** Captures in a row that left something unpublished; guarded by {@link #publishing}. */
    private int refusals;

    private Publisher.Outcome capture(Scanner.HashPolicy policy) throws IOException {
        active = true;
        try {
            var outcome = new Publisher(ws, hooks).publish(policy);
            lastOutcome = outcome;
            captureFailure = null;
            if (ws.state().reader().unfinishedPublications().isEmpty()) {
                refusals = 0;
                retryAt = null;
            } else {
                scheduleRetry(null);
            }
            lastScan = Instant.now();
            synchronized (unstable) {
                unstable.clear();
                unstable.addAll(outcome.unstable());
            }
            return outcome;
        } catch (IOException | RuntimeException e) {
            captureFailure = e.toString();
            scheduleRetry(e);
            throw e;
        } finally {
            active = false;
        }
    }

    private volatile Instant lastScan = Instant.EPOCH;
    private volatile Instant lastScrub;
    private volatile boolean running = true;
    private volatile boolean closed;
    private final Thread thread;

    private LocalSync(
            Workspace ws,
            Settings settings,
            Listener listener,
            Publisher.Hooks hooks,
            Watcher.Registrar registrar,
            ReentrantLock lock,
            Pause pause)
            throws IOException {
        this.ws = ws;
        this.pause = pause;
        this.settings = settings;
        this.listener = listener;
        this.hooks = hooks;
        this.publishing = lock;
        this.lastScrub = Instant.now();
        this.registrar = registrar;
        this.watcher = Watcher.start(ws.root(), ws.ignoreRules(), dirty, registrar);
        watcher.status().problem().ifPresent(p -> listener.note("scan-only mode: " + p));
        this.thread = new Thread(this::loop, "syncr-local " + ws.root().getFileName());
        thread.setDaemon(true);
    }

    public static LocalSync start(Workspace ws, Settings settings, Listener listener) throws IOException {
        return start(ws, settings, listener, new ReentrantLock());
    }

    /** {@code lock} serializes every use of the workspace with whoever else holds it (the remote side, the daemon). */
    public static LocalSync start(Workspace ws, Settings settings, Listener listener, ReentrantLock lock)
            throws IOException {
        LocalSync local = prepare(ws, settings, listener, lock, new Pause(ws));
        local.begin();
        return local;
    }

    /**
     * Watches the folder and collects what changes, without publishing anything until
     * {@link #begin()}. Registering the watch walks the whole tree, so it is the slow half.
     */
    static LocalSync prepare(Workspace ws, Settings settings, Listener listener, ReentrantLock lock, Pause pause)
            throws IOException {
        return new LocalSync(ws, settings, listener, Publisher.Hooks.NONE, Watcher.Registrar.DEFAULT, lock, pause);
    }

    /** Starts the publishing thread; called once. */
    void begin() {
        thread.start();
    }

    static LocalSync start(
            Workspace ws, Settings settings, Listener listener, Publisher.Hooks hooks, Watcher.Registrar registrar)
            throws IOException {
        LocalSync local = new LocalSync(ws, settings, listener, hooks, registrar, new ReentrantLock(), new Pause(ws));
        local.begin();
        return local;
    }

    /**
     * Re-reads the folder's ignore file into the watcher. The scanner and the publisher load it
     * on every pass, so a rule added while the root is hosted already governs what is published;
     * the watcher alone keeps the filter it started with, and would go on waking for a directory
     * the user has just excluded — or stay silent on one they have just let back in.
     *
     * <p>The old watcher is replaced rather than adjusted: registration is a tree walk either
     * way, and a filter changed underneath a running watch is how partial state gets in. A
     * reconciliation scan is asked for at once, which is also what repairs the moment between the
     * two watchers.
     */
    public void reloadIgnoreRules() throws IOException {
        Watcher replacement = Watcher.start(ws.root(), ws.ignoreRules(), dirty, registrar);
        Watcher previous = watcher;
        watcher = replacement;
        previous.close();
        scanSoon();
    }

    /**
     * Signals keep being collected, but nothing is published until {@link #resume()} except by
     * {@link #publishNow()}. A publication that has started finishes. The folder stays paused when
     * it is closed and opened again.
     */
    public void pause() {
        pause.set();
    }

    /** Publishes again, starting with a scan: signals from before the last opening are gone. */
    public void resume() {
        pause.lift();
        scanSoon();
    }

    public boolean paused() {
        return pause.on();
    }

    /** Makes the loop scan at its next turn. */
    void scanSoon() {
        lastScan = Instant.EPOCH;
        retryAt = null;
        dirty.wake();
    }

    /** Tries a refused publication again without waiting for its delay; does nothing when none waits. */
    void retryNow() {
        if (retryAt != null) scanSoon();
    }

    /**
     * Decides when a publication that did not go through is tried again: after ten quiet periods,
     * then twice as long each time, up to the scan interval. A longer delay asked for by the
     * provider is respected, up to the scrub interval.
     */
    private void scheduleRetry(Throwable failure) {
        long first = settings.quiet().multipliedBy(10).toMillis();
        long delay = Math.min(scanInterval().toMillis(), first << Math.min(refusals++, 20));
        if (failure instanceof StorageException e && e.retryAfter().isPresent()) {
            Duration asked = e.retryAfter().get();
            Duration most = settings.scrubInterval();
            delay = Math.max(delay, (asked.compareTo(most) < 0 ? asked : most).toMillis());
        }
        retryAt = Instant.now().plusMillis(delay);
    }

    private Duration scanInterval() {
        return watcher.status().mode() == Watcher.Mode.SCAN_ONLY
                ? settings.scanOnlyInterval()
                : settings.scanInterval();
    }

    private void loop() {
        while (running) {
            try {
                invalidateAppliedHint();
                if (!pause.automaticAllowed()) {
                    if (!pause.inWindow()) lastScan = Instant.EPOCH;
                    awaitNextSignal(Math.min(1000, settings.quiet().toMillis()));
                    continue;
                }
                Instant now = Instant.now();
                boolean scrub = now.isAfter(lastScrub.plus(settings.scrubInterval()));
                Instant retry = retryAt;
                Instant nextScan = retry != null ? retry : lastScan.plus(scanInterval());
                boolean scan = scrub && retry == null || now.isAfter(nextScan);
                DirtyPaths.Batch batch = dirty.drain(
                        settings.quiet().toMillis(), settings.maxDelay().toMillis(), now.toEpochMilli());
                if (scan || !batch.isEmpty()) {
                    if (!publish(scrub ? Scanner.HashPolicy.ALL : Scanner.HashPolicy.CHANGED, scrub)) keep(batch);
                    continue;
                }
                long untilScan = Duration.between(now, nextScan).toMillis();
                long wait = Math.max(50, Math.min(untilScan, settings.quiet().toMillis()));
                awaitNextSignal(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException | IOException e) {
                listener.note("capture failed, will retry: " + e.getMessage());
                try {
                    Thread.sleep(settings.quiet().toMillis());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void awaitNextSignal(long milliseconds) throws InterruptedException {
        if (dirty.pending() > 0) {
            // awaitSignal intentionally returns immediately for queued hints. Keep them
            // queued while paused/debouncing, without repeatedly flushing peer status.
            Thread.sleep(Math.max(10, Math.min(milliseconds, 250)));
        } else {
            dirty.awaitSignal(milliseconds);
        }
    }

    /** Watcher hints invalidate a previous success before debounce or a publication pause. */
    private void invalidateAppliedHint() {
        if (ws.retainedStore().isEmpty() || dirty.pending() == 0) return;
        publishing.lock();
        try {
            if (closed) return;
            PeerProgress progress = new PeerProgress(ws);
            if (progress.application().state().equals("APPLIED")) PeerProgress.invalidate(ws);
        } finally {
            publishing.unlock();
        }
    }

    /** Puts back what was drained for a publication that did not start. */
    private void keep(DirtyPaths.Batch batch) {
        long now = System.currentTimeMillis();
        batch.paths().forEach(p -> dirty.mark(p, now));
        batch.subtrees().forEach(p -> dirty.markSubtree(p, now));
        if (batch.everything()) dirty.markSubtree("", now);
    }

    /** Returns false, having done nothing, when the folder was closed or paused before its turn came. */
    private boolean publish(Scanner.HashPolicy policy, boolean scrub) throws IOException {
        publishing.lock();
        try {
            if (closed || !pause.automaticAllowed()) return false;
            Publisher.Outcome outcome = capture(policy);
            if (scrub) lastScrub = lastScan;
            long now = System.currentTimeMillis();
            outcome.unstable().forEach(p -> dirty.mark(p, now)); // retried after the quiet period
            if (!"HELD_FOR_REVIEW".equals(outcome.state()) || !outcome.changes().isEmpty())
                outcome.notes().forEach(listener::note);
            if (outcome.published() || (!"NOTHING_TO_PUBLISH".equals(outcome.state()))) {
                listener.published(outcome);
            }
            return true;
        } finally {
            publishing.unlock();
        }
    }

    /** Publishes now, from the caller's thread, even when paused; the loop keeps running. */
    public Publisher.Outcome publishNow() throws IOException {
        publishing.lock();
        try {
            if (closed) throw new EngineException(ws.root() + " is no longer watched");
            return capture(Scanner.HashPolicy.CHANGED);
        } finally {
            publishing.unlock();
        }
    }

    public Status status() {
        Set<String> snapshot;
        synchronized (unstable) {
            snapshot = new TreeSet<>(unstable);
        }
        return new Status(watcher.status(), dirty.pending(), lastScan, lastScrub, snapshot, running, pause.on());
    }

    /**
     * Stops watching, then captures whatever was signalled but not yet published, so a last edit
     * does not wait for the next run. A paused folder publishes nothing here either; the scan that
     * follows its resume finds the edits.
     */
    @Override
    public void close() {
        stop();
        awaitStopped(10_000);
        flush();
        abandon();
    }

    /** Asks the loop to end after the turn it is in. */
    void stop() {
        running = false;
        watcher.close();
        // Never interrupt the loop: a thread interrupted inside H2's file I/O closes the store's channel.
        dirty.wake();
    }

    void awaitStopped(long milliseconds) {
        try {
            thread.join(Math.max(1, milliseconds)); // zero would wait for ever
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Publishes what was signalled but not yet captured, unless paused. */
    void flush() {
        if (pause.on() || !pause.inWindow()) return;
        if (dirty.pending() > 0 || !status().unstable().isEmpty()) {
            try {
                dirty.drain(0, 0, System.currentTimeMillis());
                // Only the close owner may drain a signal after revoking automatic admission.
                publishing.lock();
                try {
                    if (!closed && !pause.on() && pause.inWindow()) {
                        var outcome = capture(Scanner.HashPolicy.CHANGED);
                        if (!"HELD_FOR_REVIEW".equals(outcome.state())
                                || !outcome.changes().isEmpty()) outcome.notes().forEach(listener::note);
                        if (!"NOTHING_TO_PUBLISH".equals(outcome.state())) listener.published(outcome);
                    }
                } finally {
                    publishing.unlock();
                }
            } catch (IOException | RuntimeException e) {
                listener.note("final capture failed; the next run publishes it: " + e.getMessage());
            }
        }
    }

    /** From here nothing is captured, including by a caller that was already waiting for its turn. */
    void abandon() {
        closed = true;
    }
}
