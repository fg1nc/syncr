package io.fginc.syncr.model;

import java.util.Objects;

/**
 * The author coordinate of one operation: which actor incarnation wrote it and
 * under which durable commit sequence. Different paths in one commit share a
 * dot; the operation identity is the dot together with the path.
 */
public record Dot(ActorId actor, long sequence) {

    public Dot {
        Objects.requireNonNull(actor, "actor");
        if (sequence < 1) {
            throw new IllegalArgumentException("sequence must be positive: " + sequence);
        }
    }

    @Override
    public String toString() {
        return actor + ":" + sequence;
    }
}
