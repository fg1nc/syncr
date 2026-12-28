package io.fginc.syncr.model;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Everything one client knows about the versions of one path, and the heads
 * that knowledge leaves standing.
 *
 * <p>A version {@code a} is superseded by {@code b} only when both hold:
 * <ol>
 *   <li>{@code a.vector < b.vector} strictly, and</li>
 *   <li>{@code a} is a named parent of {@code b}, or an ancestor of a named
 *       parent, following only parents this history has actually received.</li>
 * </ol>
 * Comparable vectors without the ancestry proof stay separate heads; missing
 * parents stay pending and never justify pruning (INV-01). Adding the same
 * record twice is a no-op and delivery order does not change the result
 * (INV-02), which {@link #merge(PathHistory, PathHistory)} relies on.
 *
 * <p>Not thread-safe; the engine owns one coordinator per root.
 */
public final class PathHistory {

    /** Outcome of {@link #add(Version)}. */
    public enum AddResult {
        ADDED,
        DUPLICATE
    }

    private final RepositoryPath path;
    private final Map<VersionId, Version> versions = new LinkedHashMap<>();
    private final Map<Dot, VersionId> operations = new HashMap<>();
    /** Parent id to the ids of known versions naming it; the parent itself may be unknown. */
    private final Map<VersionId, Set<VersionId>> children = new HashMap<>();

    private final Map<VersionVector, VersionId> vectors = new HashMap<>();

    public PathHistory(RepositoryPath path) {
        this.path = Objects.requireNonNull(path, "path");
    }

    public RepositoryPath path() {
        return path;
    }

    public Collection<Version> versions() {
        return Collections.unmodifiableCollection(versions.values());
    }

    public Optional<Version> version(VersionId id) {
        return Optional.ofNullable(versions.get(id));
    }

    /**
     * Records a version. Validation happens before any mutation, so a rejected
     * record leaves the history untouched.
     *
     * @throws InconsistentHistoryException when the record contradicts known history
     */
    public AddResult add(Version version) {
        if (!version.path().equals(path)) {
            throw new IllegalArgumentException(
                    "version " + version.id() + " is for " + version.path() + ", not " + path);
        }
        Version existing = versions.get(version.id());
        if (existing != null) {
            if (existing.equals(version)) {
                return AddResult.DUPLICATE;
            }
            throw new InconsistentHistoryException("version id " + version.id() + " reused with a different record");
        }
        VersionId sameOperation = operations.get(version.dot());
        if (sameOperation != null) {
            throw new InconsistentHistoryException(
                    "operation " + path + "@" + version.dot() + " already recorded as " + sameOperation);
        }
        VersionId sameVector = vectors.get(version.vector());
        if (sameVector != null) {
            throw new InconsistentHistoryException("vector " + version.vector() + " already belongs to " + sameVector);
        }
        for (VersionId parentId : version.parents()) {
            Version parent = versions.get(parentId);
            if (parent != null) {
                validateEdge(parent, version);
            }
        }
        for (VersionId childId : children.getOrDefault(version.id(), Set.of())) {
            validateEdge(version, versions.get(childId));
        }

        versions.put(version.id(), version);
        operations.put(version.dot(), version.id());
        vectors.put(version.vector(), version.id());
        for (VersionId parentId : version.parents()) {
            children.computeIfAbsent(parentId, ignored -> new LinkedHashSet<>()).add(version.id());
        }
        return AddResult.ADDED;
    }

    public void addAll(Collection<Version> records) {
        for (Version record : records) {
            add(record);
        }
    }

    private static void validateEdge(Version parent, Version child) {
        if (!parent.vector().isBefore(child.vector())) {
            throw new InconsistentHistoryException("child " + child.id() + " " + child.vector()
                    + " does not descend from parent " + parent.id() + " " + parent.vector());
        }
        if (parent.vector().get(child.dot().actor()) >= child.dot().sequence()) {
            throw new InconsistentHistoryException("author sequence " + child.dot() + " of " + child.id()
                    + " does not exceed parent " + parent.id() + "'s self component");
        }
    }

    /** Known transitive ancestors, following only parents this history holds. */
    public Set<Version> ancestors(Version version) {
        Set<Version> found = new LinkedHashSet<>();
        Deque<VersionId> stack = new ArrayDeque<>(version.parents());
        Set<VersionId> seen = new HashSet<>();
        while (!stack.isEmpty()) {
            VersionId id = stack.pop();
            if (!seen.add(id)) {
                continue;
            }
            Version ancestor = versions.get(id);
            if (ancestor != null) {
                found.add(ancestor);
                stack.addAll(ancestor.parents());
            }
        }
        return found;
    }

    /** Versions not superseded by validated ancestry. Pending versions are included; see {@link #isComplete}. */
    public Set<Version> heads() {
        Set<Version> heads = new LinkedHashSet<>();
        for (Version version : versions.values()) {
            if (!isSuperseded(version.id())) {
                heads.add(version);
            }
        }
        return heads;
    }

    /**
     * Every known ancestry chain starts with a direct child, and that child
     * alone suffices: validateEdge checks strict dominance when the second
     * endpoint arrives, in either order. Never report an absent parent as
     * superseded merely because a child named it.
     */
    public boolean isSuperseded(VersionId id) {
        return versions.containsKey(id) && children.containsKey(id);
    }

    /** Parent ids named by known versions that this history has not received. */
    public Set<VersionId> missingParents() {
        Set<VersionId> missing = new LinkedHashSet<>();
        for (VersionId parentId : children.keySet()) {
            if (!versions.containsKey(parentId)) {
                missing.add(parentId);
            }
        }
        return missing;
    }

    /** True when every transitive parent of the version is known. */
    public boolean isComplete(VersionId id) {
        Version version = versions.get(id);
        if (version == null) {
            return false;
        }
        Deque<VersionId> stack = new ArrayDeque<>(version.parents());
        Set<VersionId> seen = new HashSet<>();
        while (!stack.isEmpty()) {
            VersionId parentId = stack.pop();
            if (!seen.add(parentId)) {
                continue;
            }
            Version parent = versions.get(parentId);
            if (parent == null) {
                return false;
            }
            stack.addAll(parent.parents());
        }
        return true;
    }

    public PathHistory copy() {
        PathHistory copy = new PathHistory(path);
        copy.addAll(versions.values());
        return copy;
    }

    /** Union of two histories of the same path. Commutative, associative and idempotent. */
    public static PathHistory merge(PathHistory left, PathHistory right) {
        if (!left.path.equals(right.path)) {
            throw new IllegalArgumentException("cannot merge " + left.path + " with " + right.path);
        }
        PathHistory merged = left.copy();
        merged.addAll(right.versions.values());
        return merged;
    }
}
