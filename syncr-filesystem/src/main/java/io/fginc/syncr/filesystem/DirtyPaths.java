package io.fginc.syncr.filesystem;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Coalesces change signals from the watcher and from scans (LOCAL-STATE.md,
 * "Capture and publish" step 1). A path is drained once it has been quiet
 * for {@code quiet} milliseconds, or after {@code maxDelay} since its first
 * signal even if it keeps changing, so a busy file cannot postpone capture
 * forever. Paths are root-relative strings with {@code /} separators; the
 * scanner decides what they mean.
 */
public final class DirtyPaths {

    /** What to look at: individual paths, whole subtrees, or everything (an overflow or a scheduled scan). */
    public record Batch(Set<String> paths, Set<String> subtrees, boolean everything) {
        public boolean isEmpty() {
            return paths.isEmpty() && subtrees.isEmpty() && !everything;
        }
    }

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition signalled = lock.newCondition();
    private final Map<String, long[]> paths = new HashMap<>();
    private final Map<String, long[]> subtrees = new HashMap<>();
    private long[] everything;

    /** A change at one path. */
    public void mark(String path, long now) {
        lock.lock();
        try {
            touch(paths, path, now);
            signalled.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Anything beneath {@code path} may have changed unnoticed (a new directory, a lost key); {@code ""} means the root. */
    public void markSubtree(String path, long now) {
        lock.lock();
        try {
            if (path.isEmpty()) {
                if (everything == null) {
                    everything = new long[] {now, now};
                } else {
                    everything[1] = now;
                }
            } else {
                touch(subtrees, path, now);
            }
            signalled.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private static void touch(Map<String, long[]> map, String path, long now) {
        long[] times = map.get(path);
        if (times == null) {
            map.put(path, new long[] {now, now});
        } else {
            times[1] = now;
        }
    }

    /** Removes and returns what is ready: quiet for {@code quiet} ms, or older than {@code maxDelay} ms. */
    public Batch drain(long quiet, long maxDelay, long now) {
        lock.lock();
        try {
            Set<String> readyPaths = take(paths, quiet, maxDelay, now);
            Set<String> readySubtrees = take(subtrees, quiet, maxDelay, now);
            boolean all = everything != null && ready(everything, quiet, maxDelay, now);
            if (all) {
                everything = null;
            }
            return new Batch(readyPaths, readySubtrees, all);
        } finally {
            lock.unlock();
        }
    }

    private static Set<String> take(Map<String, long[]> map, long quiet, long maxDelay, long now) {
        Set<String> ready = new HashSet<>();
        map.entrySet().removeIf(e -> {
            if (ready(e.getValue(), quiet, maxDelay, now)) {
                ready.add(e.getKey());
                return true;
            }
            return false;
        });
        return ready;
    }

    private static boolean ready(long[] times, long quiet, long maxDelay, long now) {
        return now - times[1] >= quiet || now - times[0] >= maxDelay;
    }

    /** Signals and subtrees not yet drained. */
    public int pending() {
        lock.lock();
        try {
            return paths.size() + subtrees.size() + (everything == null ? 0 : 1);
        } finally {
            lock.unlock();
        }
    }

    /** Wakes a waiter without marking anything, so a loop can notice it should stop. */
    public void wake() {
        lock.lock();
        try {
            signalled.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Waits until something is pending or the timeout passes; returns whether something is pending. */
    public boolean awaitSignal(long timeoutMillis) throws InterruptedException {
        lock.lock();
        try {
            long remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (pendingLocked() == 0 && remaining > 0) {
                remaining = signalled.awaitNanos(remaining);
            }
            return pendingLocked() > 0;
        } finally {
            lock.unlock();
        }
    }

    private int pendingLocked() {
        return paths.size() + subtrees.size() + (everything == null ? 0 : 1);
    }
}
