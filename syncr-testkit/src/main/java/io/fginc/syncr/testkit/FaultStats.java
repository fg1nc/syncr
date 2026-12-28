package io.fginc.syncr.testkit;

import java.util.EnumMap;
import java.util.Map;

/** Counts of injected faults, so a test can prove each kind was exercised. */
public final class FaultStats {

    public enum Kind {
        PARTITION,
        LOST_PUT,
        UNKNOWN_PUT,
        TRUNCATED_PUT,
        VISIBILITY_DELAY,
        STALE_LISTING,
        DUPLICATE_ENTRY,
        REORDERED_PAGE,
        CRASH
    }

    private final Map<Kind, Integer> counts = new EnumMap<>(Kind.class);

    synchronized void record(Kind kind) {
        counts.merge(kind, 1, Integer::sum);
    }

    public synchronized int count(Kind kind) {
        return counts.getOrDefault(kind, 0);
    }

    public void addTo(FaultStats other) {
        Map<Kind, Integer> snapshot;
        synchronized (this) {
            snapshot = new EnumMap<>(counts);
        }
        snapshot.forEach(other::add);
    }

    private synchronized void add(Kind kind, int amount) {
        counts.merge(kind, amount, Integer::sum);
    }

    @Override
    public synchronized String toString() {
        return counts.toString();
    }
}
