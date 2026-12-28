package io.fginc.syncr.engine;

import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.PathHistory;
import io.fginc.syncr.model.Projection;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Read-only selection from indexed history. A date filters whole commits, never individual paths. */
public final class SnapshotRestore {
    private SnapshotRestore() {}

    public record Result(String revision, String report) {}

    public static Result run(RootSession session, Instant at, Path into, boolean preview, String expected)
            throws IOException {
        session.enter();
        try {
            return run(session.workspace(), at, into, preview, expected);
        } finally {
            session.coordinatorLock().unlock();
        }
    }

    static Result run(Workspace ws, Instant at, Path into, boolean preview, String expected) throws IOException {
        if (!into.isAbsolute()) throw new EngineException("Choose an absolute destination path");
        Path target = into.normalize();
        LocalPaths.check(target, target);
        target = PathContainment.physical(target);
        if (PathContainment.relation(target, ws.root()) != PathContainment.Relation.OUTSIDE)
            throw new EngineException("Choose a separate folder outside the active folder");
        for (Path parent = target; parent != null; parent = parent.getParent()) {
            if (Config.exists(parent)) throw new EngineException("Choose a destination outside every Syncr folder");
        }
        String storage = ws.config().providerConfig().get("root");
        if ("filesystem".equals(ws.config().providerId())
                && storage != null
                && PathContainment.relation(target, Path.of(storage)).within())
            throw new EngineException("Choose a destination outside repository storage");
        Restorer.validateDestination(target);
        Indexer.Index current = new Indexer(ws).snapshot();
        Map<Dot, Instant> times = new HashMap<>();
        Map<ActorId, String> prior = new HashMap<>();
        var digest = Sha256.newDigest();
        digest.update(
                (ws.config().repoId().encoded() + "\n" + at + "\n" + target + "\n").getBytes(StandardCharsets.UTF_8));
        // The log is ordered by actor then sequence. A checkpoint may omit hashes below
        // its frontier. Verify the whole chain back to its authenticated frontier.
        for (var entry : current.commits()) {
            var actor = new ActorId(entry.actor().encoded());
            var read = ws.reader().readCommit(ws.fetcher(), entry.actor(), entry.seq());
            String hash = Sha256.hex(read.wireHash());
            var commit = read.commit();
            if (!commit.repoId().equals(ws.config().repoId())
                    || !entry.wireHash().isEmpty() && !hash.equals(entry.wireHash())
                    || !commit.previousHash().map(Sha256::hex).equals(Optional.ofNullable(prior.get(actor)))) {
                throw new EngineException(
                        "Cannot verify the indexed commit chain for " + Gaps.label(actor) + " #" + entry.seq());
            }
            prior.put(actor, hash);
            times.put(new Dot(actor, entry.seq()), Instant.ofEpochMilli(commit.displayTimestamp()));
            digest.update(read.wireHash());
        }
        String revision = Sha256.hex(digest.digest());
        if (expected != null && !expected.equals(revision))
            throw new EngineException("History or selection changed. Preview again.");
        var selected = select(current, times, at);
        if (selected.commits().isEmpty())
            throw new EngineException("No coherent indexed revision is available at that time");
        Instant latest = selected.commits().stream()
                .map(c -> times.get(dot(c)))
                .max(Instant::compareTo)
                .orElseThrow();
        var gaps = Gaps.of(ws, Optional.empty());
        var result = new Restorer(ws).exportIndex(target, preview, selected, gaps);
        StringBuilder text = new StringBuilder(preview ? "Preview" : "Verified copy")
                .append(" at ")
                .append(at)
                .append("\nLast included commit time: ")
                .append(latest)
                .append("\n")
                .append(result.files())
                .append(" files, ")
                .append(result.directories())
                .append(" directories, ")
                .append(result.bytes())
                .append(" bytes in ")
                .append(target);
        result.through()
                .forEach((actor, seq) -> text.append("\nDevice ")
                        .append(Gaps.label(actor))
                        .append(" through commit ")
                        .append(seq));
        text.append(
                "\nIndexed history only. Device clocks may disagree. Concurrent commits have no single global order.");
        gaps.describe().forEach(line -> text.append("\nIndex gap: ").append(line));
        result.collisions().forEach(c -> text.append("\nName collision: ").append(c));
        describe(text, current, selected);
        return new Result(revision, text.toString());
    }

    private static Dot dot(Indexer.IndexedCommit c) {
        return new Dot(new ActorId(c.actor().encoded()), c.seq());
    }

    /** The largest downward-closed subset before the cutoff. Excluding one version
     * excludes its entire commit, all later commits by that author and all children. */
    static Indexer.Index select(Indexer.Index current, Map<Dot, Instant> times, Instant at) {
        Map<ActorId, Dot> previous = new HashMap<>();
        Map<Dot, List<Dot>> children = new HashMap<>();
        Set<Dot> keep = new HashSet<>();
        ArrayDeque<Dot> remove = new ArrayDeque<>();
        for (var c : current.commits()) {
            Dot d = dot(c);
            keep.add(d);
            if (times.get(d).isAfter(at)) remove.add(d);
            Dot before = previous.put(d.actor(), d);
            if (before != null)
                children.computeIfAbsent(before, x -> new ArrayList<>()).add(d);
        }
        for (var history : current.histories().values()) {
            for (var v : history.versions()) {
                for (var parent : v.parents()) {
                    var p = history.version(parent);
                    if (p.isEmpty() || !keep.contains(p.get().dot())) remove.add(v.dot());
                    else
                        children.computeIfAbsent(p.get().dot(), x -> new ArrayList<>())
                                .add(v.dot());
                }
            }
        }
        while (!remove.isEmpty()) {
            Dot d = remove.remove();
            if (keep.remove(d)) remove.addAll(children.getOrDefault(d, List.of()));
        }
        Map<RepositoryPath, PathHistory> paths = new TreeMap<>();
        current.histories().forEach((path, history) -> {
            for (Version v : history.versions()) {
                if (keep.contains(v.dot()))
                    paths.computeIfAbsent(path, PathHistory::new).add(v);
            }
        });
        return new Indexer.Index(
                paths,
                current.manifests(),
                current.commits().stream().filter(c -> keep.contains(dot(c))).toList());
    }

    private static void describe(StringBuilder text, Indexer.Index current, Indexer.Index selected) {
        var from = current.presented();
        var to = selected.presented();
        var paths = new TreeSet<>(from.keySet());
        paths.addAll(to.keySet());
        List<String> details = new ArrayList<>();
        int adds = 0, changes = 0, deletes = 0, conflicts = 0;
        for (var p : paths) {
            if (!from.containsKey(p)) {
                adds++;
                details.add("+ " + p);
            } else if (!to.containsKey(p)) {
                deletes++;
                details.add("- " + p);
            } else if (!from.get(p).sameLogicalState(to.get(p))) {
                changes++;
                details.add("~ " + p);
            }
            var history = selected.histories().get(p);
            if (history != null && !Projection.of(history.heads()).isSettled()) {
                conflicts++;
                details.add("! " + p + " (concurrent versions)");
            }
        }
        text.append("\nCompared with current indexed files: ")
                .append(adds)
                .append(" added, ")
                .append(changes)
                .append(" changed, ")
                .append(deletes)
                .append(" absent, ")
                .append(conflicts)
                .append(" conflicts.");
        if (conflicts > 0)
            text.append("\nOnly the presented version is copied. Other versions remain available in history.");
        details.stream().limit(100).forEach(line -> text.append("\n").append(line));
        if (details.size() > 100) text.append("\n").append(details.size() - 100).append(" more entries");
    }
}
