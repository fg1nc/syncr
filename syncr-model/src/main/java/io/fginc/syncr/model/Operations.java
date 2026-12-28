package io.fginc.syncr.model;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * The only ways a client creates a new version. Every constructor takes the
 * <em>materialized</em> versions the operation descends from, never a
 * repository progress clock, which is what INV-03 demands: a local edit
 * descends from the bytes the user actually edited, and merely indexing a
 * remote version does not make it a parent.
 */
public final class Operations {

    private Operations() {}

    /** A path that had no version yet. */
    public static Version create(VersionId id, RepositoryPath path, Dot dot, Content content, Attributes attributes) {
        return new Version(
                id,
                path,
                Kind.FILE,
                dot,
                VersionVector.empty().with(dot.actor(), dot.sequence()),
                Set.of(),
                Objects.requireNonNull(content, "content"),
                attributes);
    }

    public static Version createDirectory(VersionId id, RepositoryPath path, Dot dot, Attributes attributes) {
        return new Version(
                id,
                path,
                Kind.DIRECTORY,
                dot,
                VersionVector.empty().with(dot.actor(), dot.sequence()),
                Set.of(),
                null,
                attributes);
    }

    /** A directory created again after the local client applied its deletion. */
    public static Version recreateDirectory(VersionId id, Collection<Version> deletions, Dot dot) {
        if (deletions.stream().anyMatch(v -> v.kind() != Kind.TOMBSTONE)) {
            throw new IllegalArgumentException("directory recreation requires deleted parents");
        }
        return descend(id, Kind.DIRECTORY, deletions, dot, null, Attributes.none());
    }

    /** New bytes on top of the version the local file materializes. */
    public static Version edit(VersionId id, Version materialized, Dot dot, Content content, Attributes attributes) {
        return descend(
                id, Kind.FILE, Set.of(materialized), dot, Objects.requireNonNull(content, "content"), attributes);
    }

    /** Deletion of the version the local file materializes. */
    public static Version delete(VersionId id, Version materialized, Dot dot) {
        return descend(id, Kind.TOMBSTONE, Set.of(materialized), dot, null, Attributes.none());
    }

    /**
     * An explicit resolution, or an edit or recreation on top of a presented
     * head with several members: names every parent so that all of them are
     * superseded, and joins their vectors.
     */
    public static Version resolve(
            VersionId id, Collection<Version> parents, Dot dot, Content content, Attributes attributes) {
        Kind kind = content == null ? Kind.TOMBSTONE : Kind.FILE;
        return descend(id, kind, parents, dot, content, attributes);
    }

    private static Version descend(
            VersionId id, Kind kind, Collection<Version> parents, Dot dot, Content content, Attributes attributes) {
        if (parents.isEmpty()) {
            throw new IllegalArgumentException("an operation descending from history needs at least one parent");
        }
        RepositoryPath path = null;
        VersionVector joined = VersionVector.empty();
        Set<VersionId> parentIds = new LinkedHashSet<>();
        for (Version parent : parents) {
            if (path == null) {
                path = parent.path();
            } else if (!path.equals(parent.path())) {
                throw new IllegalArgumentException("parents span paths " + path + " and " + parent.path());
            }
            if (parent.vector().get(dot.actor()) >= dot.sequence()) {
                throw new IllegalArgumentException("sequence " + dot + " does not exceed parent " + parent.id()
                        + "'s self component " + parent.vector().get(dot.actor()));
            }
            joined = joined.join(parent.vector());
            parentIds.add(parent.id());
        }
        return new Version(
                id, path, kind, dot, joined.with(dot.actor(), dot.sequence()), parentIds, content, attributes);
    }
}
