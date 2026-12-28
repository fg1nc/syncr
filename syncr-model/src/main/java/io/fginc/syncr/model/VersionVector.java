package io.fginc.syncr.model;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * A sparse version vector: actor incarnation to non-negative counter, with
 * absent components equal to zero. Immutable.
 *
 * <pre>
 * A &lt;= B  iff for every actor d, A[d] &lt;= B[d]
 * A &lt;  B  iff A &lt;= B and A != B
 * A || B  iff neither A &lt;= B nor B &lt;= A
 * join(A, B)[d] = max(A[d], B[d])
 * </pre>
 *
 * <p>Order between vectors is necessary but never sufficient to discard a
 * version; see {@link PathHistory}.
 */
public final class VersionVector {

    /** Result of comparing two vectors. */
    public enum Order {
        EQUAL,
        /** this &lt; other. */
        BEFORE,
        /** this &gt; other. */
        AFTER,
        CONCURRENT
    }

    private static final VersionVector EMPTY = new VersionVector(new TreeMap<>());

    private final SortedMap<ActorId, Long> counters;

    private VersionVector(TreeMap<ActorId, Long> counters) {
        this.counters = Collections.unmodifiableSortedMap(counters);
    }

    public static VersionVector empty() {
        return EMPTY;
    }

    public static VersionVector of(Map<ActorId, Long> counters) {
        TreeMap<ActorId, Long> copy = new TreeMap<>();
        counters.forEach((actor, counter) -> put(copy, actor, counter));
        return new VersionVector(copy);
    }

    private static void put(TreeMap<ActorId, Long> into, ActorId actor, long counter) {
        Objects.requireNonNull(actor, "actor");
        if (counter < 0) {
            throw new IllegalArgumentException("counter must not be negative: " + actor + ":" + counter);
        }
        if (counter == 0) {
            into.remove(actor);
        } else {
            into.put(actor, counter);
        }
    }

    public long get(ActorId actor) {
        return counters.getOrDefault(actor, 0L);
    }

    /** The explicit non-zero components. */
    public SortedMap<ActorId, Long> counters() {
        return counters;
    }

    public VersionVector with(ActorId actor, long counter) {
        TreeMap<ActorId, Long> copy = new TreeMap<>(counters);
        put(copy, actor, counter);
        return new VersionVector(copy);
    }

    public VersionVector join(VersionVector other) {
        TreeMap<ActorId, Long> copy = new TreeMap<>(counters);
        other.counters.forEach((actor, counter) -> copy.merge(actor, counter, Math::max));
        return new VersionVector(copy);
    }

    public Order compare(VersionVector other) {
        boolean lessOrEqual = true;
        boolean greaterOrEqual = true;
        TreeSet<ActorId> actors = new TreeSet<>(counters.keySet());
        actors.addAll(other.counters.keySet());
        for (ActorId actor : actors) {
            long mine = get(actor);
            long theirs = other.get(actor);
            if (mine < theirs) {
                greaterOrEqual = false;
            } else if (mine > theirs) {
                lessOrEqual = false;
            }
        }
        if (lessOrEqual && greaterOrEqual) {
            return Order.EQUAL;
        }
        if (lessOrEqual) {
            return Order.BEFORE;
        }
        if (greaterOrEqual) {
            return Order.AFTER;
        }
        return Order.CONCURRENT;
    }

    /** Strict: this &lt; other. */
    public boolean isBefore(VersionVector other) {
        return compare(other) == Order.BEFORE;
    }

    public boolean isConcurrentWith(VersionVector other) {
        return compare(other) == Order.CONCURRENT;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof VersionVector other && counters.equals(other.counters);
    }

    @Override
    public int hashCode() {
        return counters.hashCode();
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("{");
        counters.forEach((actor, counter) -> {
            if (sb.length() > 1) {
                sb.append(',');
            }
            sb.append(actor).append(':').append(counter);
        });
        return sb.append('}').toString();
    }
}
