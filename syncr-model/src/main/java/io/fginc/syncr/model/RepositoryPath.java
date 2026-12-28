package io.fginc.syncr.model;

import java.util.Objects;

/**
 * A canonical repository-relative path: {@code /} separators, no leading
 * separator, no empty, {@code .} or {@code ..} segments. Unicode
 * normalization, case policy and platform limits are SYN-007's job; the model
 * only refuses shapes that could never be canonical.
 */
public record RepositoryPath(String value) implements Comparable<RepositoryPath> {

    public RepositoryPath {
        Objects.requireNonNull(value, "value");
        if (value.isEmpty()) {
            throw new IllegalArgumentException("path must not be empty");
        }
        if (value.startsWith("/") || value.endsWith("/")) {
            throw new IllegalArgumentException("path must be relative without trailing separator: " + value);
        }
        if (value.indexOf('\\') >= 0 || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("path contains a forbidden character: " + value);
        }
        for (String segment : value.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw new IllegalArgumentException("path has an invalid segment: " + value);
            }
        }
    }

    @Override
    public int compareTo(RepositoryPath other) {
        return value.compareTo(other.value);
    }

    @Override
    public String toString() {
        return value;
    }
}
