package io.fginc.syncr.model;

import java.util.Objects;

/**
 * Identity of one writer incarnation. The engine allocates it randomly; a
 * restored or cloned database gets a new one (PROTOCOL.md section 3).
 */
public record ActorId(String value) implements Comparable<ActorId> {

    public ActorId {
        Objects.requireNonNull(value, "value");
        if (value.isBlank()) {
            throw new IllegalArgumentException("actor id must not be blank");
        }
    }

    @Override
    public int compareTo(ActorId other) {
        return value.compareTo(other.value);
    }

    @Override
    public String toString() {
        return value;
    }
}
