package io.fginc.syncr.storage.spi;

import java.util.Objects;

/**
 * Where an opaque object lives: a namespace such as {@code commits} or
 * {@code objects} and a name the engine allocated. Names are practically
 * unique and never repurposed; a provider must not choose another name.
 * The namespace is a {@code /}-separated list of plain segments such as
 * {@code objects/ab} or {@code commits/<actor>/<bucket>}; the name is one
 * plain segment. A plain segment has no separators, no dot names, no leading
 * dot and no control characters.
 */
public record ObjectKey(String namespace, String name) {

    public ObjectKey {
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(name, "name");
        for (String segment : namespace.split("/", -1)) {
            check(segment);
        }
        check(name);
    }

    private static void check(String segment) {
        if (segment.isBlank() || segment.startsWith(".") || segment.equals("..")) {
            throw new IllegalArgumentException("invalid object key segment: " + segment);
        }
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c == '/' || c == '\\' || c < 0x20) {
                throw new IllegalArgumentException("invalid object key segment: " + segment);
            }
        }
    }

    @Override
    public String toString() {
        return namespace + "/" + name;
    }
}
