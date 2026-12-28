package io.fginc.syncr.model;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Supported file metadata, as an ordered map so that two attribute sets with
 * the same entries are equal. Which keys v1 supports is an M0 decision
 * (DECISIONS.md, canonical paths and supported attributes).
 */
public record Attributes(SortedMap<String, String> entries) {

    /** Milliseconds since the epoch, as written by the device that made the version. */
    public static final String MTIME = "mtime";

    /** {@code "true"} or {@code "false"}; the only other key ADR-013 admits. */
    public static final String EXECUTABLE = "executable";

    private static final Attributes NONE = new Attributes(new TreeMap<>());

    public Attributes {
        Objects.requireNonNull(entries, "entries");
        entries = Collections.unmodifiableSortedMap(new TreeMap<>(entries));
    }

    public static Attributes none() {
        return NONE;
    }

    public static Attributes of(Map<String, String> entries) {
        return new Attributes(new TreeMap<>(entries));
    }

    /** The same attributes without one key, for comparisons that must ignore it. */
    public Attributes without(String key) {
        if (!entries.containsKey(key)) {
            return this;
        }
        TreeMap<String, String> rest = new TreeMap<>(entries);
        rest.remove(key);
        return new Attributes(rest);
    }
}
