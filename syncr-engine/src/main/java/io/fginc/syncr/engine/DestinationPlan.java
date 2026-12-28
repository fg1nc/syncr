package io.fginc.syncr.engine;

import io.fginc.syncr.filesystem.PathPolicy;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Which local path every presented repository path gets on one volume
 * (NS-03). The plan is a function of the presented paths and the volume's
 * naming rule alone: preview, restore and apply compute it the same way, on
 * every device, whatever is on disk and whatever the files contain.
 *
 * <p>Siblings the volume would join are ordered by the UTF-8 bytes of their
 * repository path; the first keeps its name and every other gets
 * {@link #generated} instead. A directory that loses its name takes everything
 * below it along, so directories never merge.
 */
public final class DestinationPlan {

    static final String MARKER = ".syncr-collision-";
    /** 64 bits of the digest: siblings that differ only in spelling never share a suffix in practice. */
    private static final int SUFFIX = 16;

    /**
     * @param path the repository path that could not have its own name
     * @param occupant the sibling that has it
     * @param local where {@code path} goes instead, relative to the destination
     */
    public record Collision(RepositoryPath path, RepositoryPath occupant, String local) {
        @Override
        public String toString() {
            return path + ": this volume gives it the same name as " + occupant + "; kept as " + local;
        }
    }

    /** Repository path to generated last segment. */
    private final TreeMap<String, String> names = new TreeMap<>();

    private final Map<String, String> occupants = new HashMap<>();
    private final TreeMap<String, String> impossible = new TreeMap<>();

    private DestinationPlan() {}

    static DestinationPlan of(Map<RepositoryPath, Version> presented, NamingRule rule) {
        SortedSet<String> nodes = new TreeSet<>();
        for (RepositoryPath path : presented.keySet()) {
            for (String at = path.value(); !at.isEmpty() && nodes.add(at); at = parent(at)) {}
        }
        Map<String, List<String>> siblings = new HashMap<>();
        for (String node : nodes) {
            siblings.computeIfAbsent(key(parent(node), name(node)), k -> new ArrayList<>(1))
                    .add(node);
        }
        DestinationPlan plan = new DestinationPlan();
        for (List<String> group : siblings.values()) {
            if (group.size() == 1) {
                continue;
            }
            group.sort((a, b) -> Arrays.compareUnsigned(utf8(a), utf8(b)));
            List<String> holders = new ArrayList<>();
            for (String node : group) {
                String occupant = holders.stream()
                        .filter(holder -> rule.same(name(holder), name(node)))
                        .findFirst()
                        .orElse(null);
                if (occupant == null) {
                    holders.add(node);
                    continue;
                }
                plan.occupants.put(node, occupant);
                String generated = generated(node);
                if (siblings.containsKey(key(parent(node), generated))) {
                    plan.impossible.put(node, "collides with " + occupant + ", and " + generated + " is taken");
                } else if (!PathPolicy.canonicalize(generated).isValid()) {
                    plan.impossible.put(node, "collides with " + occupant + ", and " + generated + " is too long");
                } else {
                    plan.names.put(node, generated);
                }
            }
        }
        if (!plan.names.isEmpty()) {
            for (String node : nodes) {
                String local = plan.local(node);
                if (!local.equals(node) && !PathPolicy.canonicalize(local).isValid()) {
                    plan.impossible.put(node, local + " is too long");
                }
            }
        }
        return plan;
    }

    /**
     * The last segment {@code path} has when a sibling holds its name:
     * {@code name.syncr-collision-<suffix>}, the suffix being the first 16 hex
     * digits of the SHA-256 of the whole repository path in UTF-8.
     */
    static String generated(String path) {
        return name(path) + MARKER + Sha256.hex(Sha256.of(utf8(path))).substring(0, SUFFIX);
    }

    /**
     * The path whose {@link #generated} name {@code path} ends in, if any. The
     * suffix has to match, so a user's own name that contains the marker is an
     * ordinary name, and so is a generated one moved to another directory.
     */
    static Optional<String> generatedFor(String path) {
        int marker = path.lastIndexOf(MARKER);
        if (marker <= path.lastIndexOf('/') + 1) {
            return Optional.empty();
        }
        String source = path.substring(0, marker);
        return generated(source).equals(name(path)) ? Optional.of(source) : Optional.empty();
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String key(String parent, String name) {
        return parent + '\0' + NamingRule.fold(name);
    }

    /** The path relative to the destination, {@code /} separated. */
    String local(String path) {
        return local(path, names);
    }

    /** {@code path} with every segment that has a generated name replaced by it. */
    static String local(String path, Map<String, String> names) {
        if (names.isEmpty()) {
            return path;
        }
        StringBuilder out = new StringBuilder();
        for (int end = path.indexOf('/'), start = 0; ; end = path.indexOf('/', start)) {
            String prefix = end < 0 ? path : path.substring(0, end);
            String generated = names.get(prefix);
            out.append(generated == null ? prefix.substring(start) : generated);
            if (end < 0) {
                return out.toString();
            }
            out.append('/');
            start = end + 1;
        }
    }

    /** Generated names by repository path, parents before children. */
    Map<String, String> names() {
        return names;
    }

    /** Paths that cannot be given any name here, with the reason; nothing below them can be written either. */
    Map<String, String> impossible() {
        return impossible;
    }

    boolean isIdentity() {
        return occupants.isEmpty();
    }

    Collision collision(String path) {
        return new Collision(new RepositoryPath(path), new RepositoryPath(occupants.get(path)), local(path));
    }

    List<Collision> collisions() {
        return names.keySet().stream().map(this::collision).toList();
    }

    static String parent(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }

    static String name(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }
}
