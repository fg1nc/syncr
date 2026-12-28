package io.fginc.syncr.engine;

import io.fginc.syncr.filesystem.IgnoreRules;
import io.fginc.syncr.filesystem.ScanResult;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.state.h2.CollisionRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Where each repository path of the live root is on disk now, both ways
 * (NS-03, NS-10). Everything that opens a repository path below the root goes
 * through {@link #resolve}, and every scan through {@link #translate}, so a
 * file with a generated name stays the path it stands for: an edit of it is
 * an edit of that path, and it is never a path of its own.
 *
 * <p>{@link #vacate} and {@link #settle} bring the folder to a
 * {@link DestinationPlan}, around the installation of new versions. They only
 * rename, and never onto an existing name.
 */
final class LocalNames {

    private final Workspace ws;
    private final Applier.Hooks hooks;
    /** Repository path to the generated last segment it has on disk. */
    private final TreeMap<String, String> names = new TreeMap<>();
    /** Paths whose last rename was interrupted; {@link #names} has what the disk says about it. */
    private final Set<String> interrupted = new HashSet<>();
    /** Directories found not to be {@link #foreign}. */
    private final Set<String> own = new HashSet<>();

    private LocalNames(Workspace ws, Applier.Hooks hooks) {
        this.ws = ws;
        this.hooks = hooks;
    }

    static LocalNames load(Workspace ws) {
        return load(ws, Applier.Hooks.NONE);
    }

    /** {@code hooks} are called around each rename made through the result. */
    static LocalNames load(Workspace ws, Applier.Hooks hooks) {
        LocalNames out = new LocalNames(ws, hooks);
        List<CollisionRepository.Row> rows = new ArrayList<>(ws.state().reader().collisions());
        // Parents first: an interrupted rename is settled by looking into its directory.
        rows.sort(Comparator.comparing(row -> row.path().value()));
        for (CollisionRepository.Row row : rows) {
            String path = row.path().value();
            String name = row.name();
            if (row.moving()) {
                boolean moved = row.next() != null
                        ? exists(out.beside(path, row.next()))
                        : !exists(out.beside(path, row.name()));
                name = moved ? row.next() : row.name();
                out.interrupted.add(path);
            }
            if (name != null) {
                out.names.put(path, name);
            }
        }
        return out;
    }

    /**
     * Records how interrupted renames ended. Call it before any file is
     * replaced or removed: while one is displaced, an absent generated name
     * would read as a rename that took place.
     */
    void confirm() {
        interrupted.forEach(path -> place(path, names.get(path)));
        interrupted.clear();
    }

    /** The local path relative to the root. Generated conflict copies beside a path are accepted too. */
    String local(String path) {
        return DestinationPlan.local(path, names);
    }

    /** As {@link LocalPaths#resolve}, at the place the path has on this device. */
    Path resolve(String path) {
        LocalPaths.validate(path);
        return LocalPaths.resolve(ws.root(), local(path));
    }

    /** The repository name of an entry listed in the directory {@code parent}, itself a repository path or empty. */
    String repositoryName(String parent, String name) {
        String prefix = parent.isEmpty() ? "" : parent + "/";
        return names.entrySet().stream()
                .filter(e -> e.getValue().equals(name) && e.getKey().equals(prefix + DestinationPlan.name(e.getKey())))
                .map(e -> DestinationPlan.name(e.getKey()))
                .findFirst()
                .orElse(name);
    }

    /**
     * Forgets that a path whose generated name is no longer on disk was ever
     * installed, with everything below it. Removing a generated file does not
     * delete the path it stands for: the next installation brings it back.
     */
    void forgetLost() {
        for (String path : names.keySet()) {
            if (!exists(resolve(path))) {
                ws.state().transaction(tx -> {
                    if (tx.materialization().forget(new RepositoryPath(path)) > 0
                            && ws.retainedStore().isPresent()) {
                        PeerProgress.invalidate(tx);
                    }
                    return null;
                });
            }
        }
    }

    /**
     * The scan with every entry under the repository path it stands for. A path
     * whose generated name was not seen is obstructed: removing a generated file
     * is not a deletion of the path. {@code current} is what the root holds.
     */
    ScanResult translate(ScanResult scan, IgnoreRules ignore, Map<RepositoryPath, Version> current) {
        if (names.isEmpty()
                && scan.entries().stream().noneMatch(e -> e.path().value().contains(DestinationPlan.MARKER))) {
            return scan;
        }
        Reverse reverse = new Reverse(current);
        List<ScanResult.Entry> entries = new ArrayList<>();
        List<ScanResult.Problem> problems = new ArrayList<>(scan.problems());
        Set<String> reported = new HashSet<>();
        Set<RepositoryPath> excluded = reverse.repositories(scan.excluded());
        for (ScanResult.Entry entry : scan.entries()) {
            String local = entry.path().value();
            Optional<String> path = reverse.repository(local);
            if (path.isEmpty()) {
                if (reported.add(reverse.refused)) {
                    problems.add(new ScanResult.Problem(
                            reverse.refused, ScanResult.Problem.Reason.CANONICAL_COLLISION, reverse.reason));
                }
                continue;
            }
            RepositoryPath repository = new RepositoryPath(path.get());
            if (!path.get().equals(local) && ignore.excludes(path.get(), entry.kind() == Kind.DIRECTORY)) {
                excluded.add(repository); // the walk asked about the generated name only
                continue;
            }
            // A generated conflict copy stays one; a generated collision name is the path itself.
            entries.add(at(entry, repository));
        }
        entries.sort(Comparator.comparing(e -> e.path().value()));
        Set<RepositoryPath> obstructed = reverse.repositories(scan.obstructed());
        Set<String> seen = new HashSet<>();
        entries.forEach(e -> seen.add(e.path().value()));
        names.keySet().stream().filter(p -> !seen.contains(p)).forEach(p -> obstructed.add(new RepositoryPath(p)));
        return new ScanResult(
                scan.rootAccessible(),
                scan.unattributedFailure(),
                reverse.repositories(scan.inaccessible()),
                obstructed,
                scan.rules(),
                excluded,
                entries,
                problems,
                scan.hashed(),
                scan.ignored());
    }

    /** From a scanned local path to the repository path it stands for, by the generated names alone. */
    UnaryOperator<RepositoryPath> repository() {
        if (names.isEmpty()) {
            return local -> local;
        }
        Reverse reverse = new Reverse(Map.of());
        return local ->
                reverse.repository(local.value()).map(RepositoryPath::new).orElse(local);
    }

    /** True when the plan gives the path, or a directory above it, a generated name that it does not have yet. */
    boolean waiting(String path, DestinationPlan plan) {
        for (String at = path; !plan.isIdentity() && !at.isEmpty(); at = DestinationPlan.parent(at)) {
            if (plan.impossible().containsKey(at) || (plan.names().containsKey(at) && !names.containsKey(at))) {
                return true;
            }
        }
        return false;
    }

    private static ScanResult.Entry at(ScanResult.Entry e, RepositoryPath path) {
        return new ScanResult.Entry(
                path,
                e.path().equals(path) ? e.displaySpelling() : path.value(),
                e.kind(),
                e.size(),
                e.mtimeMillis(),
                e.executable(),
                e.fingerprint(),
                e.artifact());
    }

    /** Local to repository paths. */
    private final class Reverse {
        private final Map<RepositoryPath, Version> current;
        private final Map<String, String> generated = new HashMap<>();
        /** The local entry the last empty answer was about, and why. */
        private String refused;

        private String reason;

        Reverse(Map<RepositoryPath, Version> current) {
            this.current = current;
            names.forEach((path, name) -> generated.put(DestinationPlan.parent(path) + '\0' + name, path));
        }

        /** Empty for a generated name that is not in use, and for a name whose path is elsewhere. */
        Optional<String> repository(String local) {
            String path = "";
            int end = -1;
            for (String segment : local.split("/")) {
                end += 1 + segment.length();
                String child = path.isEmpty() ? segment : path + "/" + segment;
                String recorded = generated.get(path + '\0' + segment);
                if (recorded != null) {
                    path = recorded;
                } else if (DestinationPlan.generatedFor(child).isPresent() && !contains(current, child)) {
                    return refuse(
                            local.substring(0, end),
                            "syncr generates this name for "
                                    + DestinationPlan.generatedFor(child).get()
                                    + ", which does not have it here; rename it to have it synchronized");
                } else if (names.containsKey(child)) {
                    Optional<String> occupant = occupant(path, segment);
                    if (occupant.isEmpty()) {
                        return refuse(local.substring(0, end), "the path of that name is kept as " + local(child));
                    }
                    path = occupant.get();
                } else {
                    path = child;
                }
            }
            return Optional.of(path);
        }

        private Optional<String> refuse(String entry, String why) {
            refused = entry;
            reason = why;
            return Optional.empty();
        }

        Set<RepositoryPath> repositories(Set<RepositoryPath> locals) {
            Set<RepositoryPath> out = new HashSet<>();
            locals.forEach(local ->
                    out.add(repository(local.value()).map(RepositoryPath::new).orElse(local)));
            return out;
        }

        /** Respelling the occupant of a contested name in place does not turn it into its sibling. */
        private Optional<String> occupant(String parent, String name) {
            return current.entrySet().stream()
                    .filter(e -> e.getValue().kind() != Kind.TOMBSTONE)
                    .map(e -> e.getKey().value())
                    .filter(p -> DestinationPlan.parent(p).equals(parent)
                            && !names.containsKey(p)
                            && NamingRule.fold(DestinationPlan.name(p)).equals(NamingRule.fold(name)))
                    .findFirst();
        }
    }

    /** True when the path itself is on disk, not a sibling the volume joins with it. */
    boolean holds(String path) throws IOException {
        return exists(resolve(path)) && !foreign(path);
    }

    /**
     * True when the place of the path, or of a directory above it, is held by
     * an entry of another spelling: on a volume that joins names, what is there
     * belongs to a sibling and must be neither replaced, removed nor filled.
     */
    boolean foreign(String path) throws IOException {
        String parent = DestinationPlan.parent(path);
        if (!parent.isEmpty() && !own.contains(parent)) {
            if (foreign(parent)) {
                return true;
            }
            own.add(parent);
        }
        Path file = resolve(path);
        String expected = names.getOrDefault(path, DestinationPlan.name(path));
        return exists(file)
                && !Normalizer.normalize(
                                file.toRealPath(LinkOption.NOFOLLOW_LINKS)
                                        .getFileName()
                                        .toString(),
                                Normalizer.Form.NFC)
                        .equals(expected);
    }

    private boolean foreignParent(String path) throws IOException {
        String parent = DestinationPlan.parent(path);
        return !parent.isEmpty() && foreign(parent);
    }

    /** Records the planned names already on disk, for a root whose local state was rebuilt. */
    void adopt(DestinationPlan plan) {
        plan.names().forEach((path, name) -> {
            if (!names.containsKey(path) && exists(beside(path, name))) {
                place(path, name);
            }
        });
    }

    /**
     * Before anything is installed: every path that has to give its name up
     * gets its generated one, so the name is free for the sibling that takes
     * it. A path whose local file is not there, or was never published, is left
     * for the next publication to capture. An excluded one keeps the name it has.
     */
    void vacate(DestinationPlan plan, IgnoreRules rules, Map<RepositoryPath, Version> current, Consumer<String> notes)
            throws IOException {
        for (Map.Entry<String, String> planned : plan.names().entrySet()) {
            String path = planned.getKey();
            if (names.containsKey(path) || plan.impossible().containsKey(path)) {
                continue;
            }
            boolean applied = contains(current, path);
            if (foreign(path)) {
                if (!applied && !foreignParent(path)) {
                    place(path, planned.getValue());
                    notes.accept(plan.collision(path).toString());
                }
                continue;
            }
            boolean present = exists(resolve(path));
            if (applied && present) {
                if (excluded(rules, path) || !rename(path, planned.getValue(), notes)) {
                    continue;
                }
            } else if (applied || present) {
                continue;
            } else {
                place(path, planned.getValue());
            }
            notes.accept(plan.collision(path).toString());
        }
    }

    /** After installation: generated names follow the plan, and a path nothing collides with any more gets its own back. */
    void settle(DestinationPlan plan, IgnoreRules rules, Map<RepositoryPath, Version> presented, Consumer<String> notes)
            throws IOException {
        for (String path : List.copyOf(names.keySet())) {
            String target = plan.names().get(path);
            if (names.get(path).equals(target) || plan.impossible().containsKey(path)) {
                continue;
            }
            boolean live = target != null || contains(presented, path);
            if (exists(resolve(path))) {
                // Without a presented version this is a local edit that outlived a deletion: it is published first.
                if (live && !excluded(rules, path)) {
                    rename(path, target, notes);
                }
            } else if (!live) {
                names.remove(path);
                ws.state().transaction(tx -> {
                    tx.collisions().clear(new RepositoryPath(path));
                    return null;
                });
            }
        }
    }

    private boolean excluded(IgnoreRules rules, String path) {
        return rules.excludes(path, Files.isDirectory(resolve(path), LinkOption.NOFOLLOW_LINKS));
    }

    /** False, with the path where it was, when the new name is taken or the system refuses the rename. */
    private boolean rename(String path, String next, Consumer<String> notes) throws IOException {
        Path from = resolve(path);
        Path to = beside(path, next == null ? DestinationPlan.name(path) : next);
        if (exists(to)) {
            return false;
        }
        RepositoryPath key = new RepositoryPath(path);
        String name = names.get(path);
        ws.state().transaction(tx -> {
            if (ws.retainedStore().isPresent()) PeerProgress.invalidate(tx);
            tx.collisions().start(key, name, next);
            return null;
        });
        hooks.at("before-collision-rename");
        boolean moved = true;
        try {
            LocalPaths.check(ws.root(), to);
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            moved = false;
            notes.accept(path + ": cannot be renamed to " + to.getFileName() + " (" + e.getMessage() + "); will retry");
        }
        hooks.at("after-collision-rename");
        place(path, moved ? next : name);
        return moved;
    }

    private void place(String path, String name) {
        ws.state().transaction(tx -> {
            if (name == null) {
                tx.collisions().clear(new RepositoryPath(path));
            } else {
                tx.collisions().place(new RepositoryPath(path), name);
            }
            return null;
        });
        if (name == null) {
            names.remove(path);
        } else {
            names.put(path, name);
        }
    }

    private Path beside(String path, String name) {
        String parent = DestinationPlan.parent(path);
        return LocalPaths.resolve(ws.root(), parent.isEmpty() ? name : local(parent) + "/" + name);
    }

    /** Whether a version that is not a deletion exists at {@code path} or below it. */
    private static boolean contains(Map<RepositoryPath, Version> versions, String path) {
        return versions.entrySet().stream()
                .anyMatch(e -> e.getValue().kind() != Kind.TOMBSTONE
                        && (e.getKey().value().equals(path)
                                || e.getKey().value().startsWith(path + "/")));
    }

    private static boolean exists(Path file) {
        return Files.exists(file, LinkOption.NOFOLLOW_LINKS);
    }
}
