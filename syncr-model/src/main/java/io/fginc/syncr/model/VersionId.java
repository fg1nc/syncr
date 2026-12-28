package io.fginc.syncr.model;

import java.util.Objects;

/** Opaque stable identifier of a version. Its ordering is used only for deterministic presentation. */
public record VersionId(String value) implements Comparable<VersionId> {

    public VersionId {
        Objects.requireNonNull(value, "value");
        if (value.isBlank()) {
            throw new IllegalArgumentException("version id must not be blank");
        }
    }

    @Override
    public int compareTo(VersionId other) {
        return value.compareTo(other.value);
    }

    @Override
    public String toString() {
        return value;
    }
}
