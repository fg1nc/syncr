package io.fginc.syncr.model;

import java.util.Objects;
import java.util.Set;

/**
 * One path version as PROTOCOL.md section 3 defines it. The record is
 * self-consistent on construction: the vector's own-actor component equals the
 * dot sequence, a file has content and nothing else does, and a version never
 * names itself as a parent. Consistency <em>between</em> versions is
 * {@link PathHistory}'s job.
 *
 * @param parents exact version ids whose state this operation supersedes
 * @param content present for {@link Kind#FILE} only
 */
public record Version(
        VersionId id,
        RepositoryPath path,
        Kind kind,
        Dot dot,
        VersionVector vector,
        Set<VersionId> parents,
        Content content,
        Attributes attributes) {

    public Version {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(dot, "dot");
        Objects.requireNonNull(vector, "vector");
        Objects.requireNonNull(parents, "parents");
        Objects.requireNonNull(attributes, "attributes");
        parents = Set.copyOf(parents);
        if (vector.get(dot.actor()) != dot.sequence()) {
            throw new IllegalArgumentException("vector " + vector + " does not carry the author's own sequence " + dot);
        }
        if (parents.contains(id)) {
            throw new IllegalArgumentException("version " + id + " names itself as a parent");
        }
        if ((kind == Kind.FILE) != (content != null)) {
            throw new IllegalArgumentException("kind " + kind + " and content " + content + " disagree");
        }
    }

    /** The logical state a user would see: kind, bytes and metadata, ignoring identity and ancestry. */
    public LogicalState logicalState() {
        return new LogicalState(kind, content, attributes);
    }

    public boolean sameLogicalState(Version other) {
        return logicalState().equals(other.logicalState());
    }

    /**
     * What decides whether two concurrent versions are one head to a user
     * (ADR-005): kind, bytes and the executable bit, but not mtime.
     *
     * <p>mtime is excluded because two devices that unpack the same archive or
     * save the same generated file differ in it essentially always. Put it back
     * in the key and equal-content siblings stop collapsing altogether, because
     * there is nothing left for them to agree on. The executable bit stays in:
     * whether a file runs is a difference a user can act on, not a timestamp
     * they never chose.
     */
    public PresentedState presentedState() {
        return new PresentedState(kind, content, attributes.without(Attributes.MTIME));
    }

    public boolean samePresentedState(Version other) {
        return presentedState().equals(other.presentedState());
    }

    /** What the path looks like under a version, without identity or ancestry. */
    public record LogicalState(Kind kind, Content content, Attributes attributes) {}

    /** {@link LogicalState} minus the timestamp; see {@link #presentedState()}. */
    public record PresentedState(Kind kind, Content content, Attributes attributes) {}
}
