package io.fginc.syncr.filesystem;

import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What one scan observed, and what it could not determine. A path missing from
 * {@code entries} is not thereby absent: only a complete scope may establish
 * absence (INV-07) and an excluded path is never a deletion (NS-12), so every
 * caller that infers a deletion asks {@link #isExcluded(RepositoryPath, Kind)},
 * then {@link #complete()} or {@link #isUndetermined(RepositoryPath)}, first.
 *
 * @param rootAccessible false when the root itself could not be enumerated to the end; nothing
 *     else in the result is then meaningful
 * @param unattributedFailure true when something failed under a name that maps to no repository
 *     path, so no scope can be named and every missing path is undetermined
 * @param inaccessible files and directories that exist but could not be read, whole subtrees
 * @param obstructed paths held on disk by something that is never inventoried: a symbolic link, a
 *     special file, or names that collide; they and everything below them are present, not absent
 * @param rules the ignore rules this scan applied
 * @param excluded paths on disk that a rule left out; a directory stands for everything below it
 */
public record ScanResult(
        boolean rootAccessible,
        boolean unattributedFailure,
        Set<RepositoryPath> inaccessible,
        Set<RepositoryPath> obstructed,
        IgnoreRules rules,
        Set<RepositoryPath> excluded,
        List<Entry> entries,
        List<Problem> problems,
        int hashed,
        int ignored) {

    /** One inventoried path. */
    public record Entry(
            RepositoryPath path,
            String displaySpelling,
            Kind kind,
            long size,
            long mtimeMillis,
            boolean executable,
            Optional<String> fingerprint,
            boolean artifact) {

        /** Cheap identity for change detection between scans; the fingerprint decides when it differs. */
        public String metadataKey() {
            return kind + ":" + size + ":" + mtimeMillis + ":" + executable;
        }
    }

    /** A path the scanner could not or would not inventory, with the rule that says why. */
    public record Problem(String localPath, Reason reason, String detail) {
        public enum Reason {
            /** NS-01, NS-05, NS-06: the name cannot be a repository path. */
            UNSUPPORTED_NAME,
            /** NS-02: two names collapse to one canonical path. */
            CANONICAL_COLLISION,
            /** NS-07: symbolic links are not followed. */
            SYMLINK,
            /** Sockets, devices and other non-regular files. */
            SPECIAL_FILE,
            /** Permission or I/O failure; the subtree is undetermined. */
            INACCESSIBLE
        }
    }

    public ScanResult {
        inaccessible = Set.copyOf(inaccessible);
        obstructed = Set.copyOf(obstructed);
        excluded = Set.copyOf(excluded);
        entries = List.copyOf(entries);
        problems = List.copyOf(problems);
    }

    /** A scan that could not enumerate the root: it observed nothing and establishes nothing. */
    static ScanResult blocked(String root, String detail) {
        return new ScanResult(
                false,
                false,
                Set.of(),
                Set.of(),
                IgnoreRules.none(),
                Set.of(),
                List.of(),
                List.of(new Problem(root, Problem.Reason.INACCESSIBLE, detail)),
                0,
                0);
    }

    /** True when everything that could be on disk was examined; obstructed paths are examined. */
    public boolean complete() {
        return rootAccessible && !unattributedFailure && inaccessible.isEmpty();
    }

    /** True when a path missing from {@link #entries()} could still exist: it is not a deletion. */
    public boolean isUndetermined(RepositoryPath path) {
        return !rootAccessible
                || unattributedFailure
                || scopeOf(path, inaccessible).isPresent()
                || obstruction(path).isPresent();
    }

    /**
     * True when ignore rules keep {@code path} out of this inventory, whether or not it is on disk.
     *
     * @param tracked the kind the path was last known as, which decides whether a directory-only
     *     rule covers it once it is gone
     */
    public boolean isExcluded(RepositoryPath path, Kind tracked) {
        return excluded.contains(path) || rules.excludes(path.value(), tracked == Kind.DIRECTORY);
    }

    /** The obstructed path that is, or contains, {@code path}. */
    public Optional<RepositoryPath> obstruction(RepositoryPath path) {
        return scopeOf(path, obstructed);
    }

    private static Optional<RepositoryPath> scopeOf(RepositoryPath path, Set<RepositoryPath> scopes) {
        return scopes.stream()
                .filter(scope -> path.equals(scope) || path.value().startsWith(scope.value() + "/"))
                .findFirst();
    }

    public enum Observation {
        PRESENT,
        ABSENT,
        EXCLUDED,
        UNDETERMINED
    }

    /** A single inventory and the scopes that qualify missing entries. Only ABSENT permits deletion. */
    public record Inventory(ScanResult scan, Map<RepositoryPath, Entry> seen) {
        public Observation observe(RepositoryPath path, Kind kind) {
            if (seen.containsKey(path)) return Observation.PRESENT;
            if (scan.isExcluded(path, kind)) return Observation.EXCLUDED;
            if (!scan.complete() || scan.isUndetermined(path)) return Observation.UNDETERMINED;
            return Observation.ABSENT;
        }

        /** A missing directory remains in history while any tracked descendant is excluded. */
        public Map<RepositoryPath, Observation> classify(Map<RepositoryPath, Kind> tracked) {
            Map<RepositoryPath, Observation> result = new java.util.TreeMap<>();
            tracked.forEach((path, kind) -> result.put(path, observe(path, kind)));
            result.forEach((path, observation) -> {
                if (observation != Observation.EXCLUDED) return;
                String value = path.value();
                for (int i = value.indexOf('/'); i >= 0; i = value.indexOf('/', i + 1)) {
                    result.replace(new RepositoryPath(value.substring(0, i)), Observation.ABSENT, Observation.EXCLUDED);
                }
            });
            return result;
        }

        /** Empty for a whole-root failure or a rule that matches a missing entry. */
        public Optional<RepositoryPath> scope(RepositoryPath path) {
            return scopeOf(path, scan.excluded())
                    .or(() -> scopeOf(path, scan.inaccessible()))
                    .or(() -> scan.obstruction(path));
        }
    }

    public Inventory inventory() {
        return new Inventory(this, byPath());
    }

    public Map<RepositoryPath, Entry> byPath() {
        return entries.stream()
                .collect(java.util.stream.Collectors.toMap(Entry::path, e -> e, (a, b) -> a, java.util.TreeMap::new));
    }
}
