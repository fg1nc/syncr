package io.fginc.syncr.testkit;

import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * The independent, from-scratch definition of the heads of a path: a version
 * is superseded when some known version strictly dominates its vector and
 * reaches it through known parents. It shares no code with
 * {@code PathHistory}'s incremental bookkeeping.
 */
public final class Oracle {

    private Oracle() {}

    /** Head ids per path over every version the repository holds. */
    public static Map<RepositoryPath, Set<String>> headsByPath(Collection<Version> all) {
        Map<RepositoryPath, List<Version>> byPath = new LinkedHashMap<>();
        for (Version v : all) {
            byPath.computeIfAbsent(v.path(), p -> new ArrayList<>()).add(v);
        }
        Map<RepositoryPath, Set<String>> out = new LinkedHashMap<>();
        byPath.forEach((path, versions) -> out.put(path, heads(versions)));
        return out;
    }

    public static Set<String> heads(Collection<Version> records) {
        Map<VersionId, Version> known = records.stream().collect(Collectors.toMap(Version::id, v -> v, (a, b) -> a));
        Set<String> heads = new TreeSet<>();
        for (Version candidate : known.values()) {
            boolean superseded = false;
            for (Version other : known.values()) {
                if (candidate.vector().isBefore(other.vector()) && reaches(other, candidate.id(), known)) {
                    superseded = true;
                    break;
                }
            }
            if (!superseded) {
                heads.add(candidate.id().value());
            }
        }
        return heads;
    }

    private static boolean reaches(Version from, VersionId target, Map<VersionId, Version> known) {
        Set<VersionId> seen = new HashSet<>();
        List<VersionId> stack = new ArrayList<>(from.parents());
        while (!stack.isEmpty()) {
            VersionId id = stack.removeLast();
            if (!seen.add(id)) {
                continue;
            }
            if (id.equals(target)) {
                return true;
            }
            Version version = known.get(id);
            if (version != null) {
                stack.addAll(version.parents());
            }
        }
        return false;
    }
}
