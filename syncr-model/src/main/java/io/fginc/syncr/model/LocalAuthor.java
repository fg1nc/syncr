package io.fginc.syncr.model;

import java.util.Objects;

/**
 * Reserves author sequences for one actor incarnation. Sequences only grow,
 * gaps are allowed, and a sequence always exceeds every self component the
 * author has observed, so a restored database that still holds this actor's
 * identity cannot reuse a number (PROTOCOL.md section 3). The engine persists
 * the reservation in the same transaction as the outbox intent.
 */
public final class LocalAuthor {

    private final ActorId actor;
    private long lastReserved;

    public LocalAuthor(ActorId actor) {
        this(actor, 0);
    }

    public LocalAuthor(ActorId actor, long lastReserved) {
        this.actor = Objects.requireNonNull(actor, "actor");
        if (lastReserved < 0) {
            throw new IllegalArgumentException("lastReserved must not be negative");
        }
        this.lastReserved = lastReserved;
    }

    public ActorId actor() {
        return actor;
    }

    public long lastReserved() {
        return lastReserved;
    }

    /** Raise the floor after seeing a version carrying this actor's own component. */
    public void observe(VersionVector vector) {
        lastReserved = Math.max(lastReserved, vector.get(actor));
    }

    public Dot reserve() {
        lastReserved++;
        return new Dot(actor, lastReserved);
    }
}
