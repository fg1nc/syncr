package io.fginc.syncr.engine;

import io.fginc.syncr.filesystem.IgnoreRules;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.state.h2.StateReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Per open workspace. The workspace lock excludes another process. Synchronization
 * here serializes the daemon workers and browser decisions. A decision is spent
 * durably before any operation, so interruption can require a second review.
 */
public final class BulkReview {
    public enum Direction {
        INCOMING,
        OUTGOING
    }

    public record Hold(Direction direction, String id, String reason, List<String> paths, boolean approved) {}

    record Block(String note, boolean fresh, int count) {
        List<EventLog.Change> notification() {
            return fresh ? List.of(new EventLog.Change(EventLog.Type.PROBLEM, "", note)) : List.of();
        }
    }

    private final Workspace ws;
    private final Map<Direction, String> spent = new java.util.EnumMap<>(Direction.class);

    synchronized void finish(Direction direction) throws IOException {
        String id = spent.remove(direction);
        if (id != null && id.equals(read(direction).getProperty("id"))) save(direction, new Properties());
    }

    Clock clock = Clock.systemUTC();

    BulkReview(Workspace ws) {
        this.ws = ws;
    }

    private Path file(Direction direction) {
        return Config.stateDirectory(ws.root()).resolve("bulk-" + direction + ".properties");
    }

    private Properties read(Direction direction) throws IOException {
        var state = new Properties();
        Path path = file(direction);
        if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                state.load(in);
            }
            if (!"1".equals(state.getProperty("format"))) throw new IOException("Cannot read bulk review state");
        }
        return state;
    }

    private void save(Direction direction, Properties state) throws IOException {
        state.setProperty("format", "1");
        PrivateFiles.publish(file(direction), out -> state.store(out, "Syncr bulk review"));
    }

    public synchronized List<Hold> pending() throws IOException {
        var holds = new ArrayList<Hold>();
        for (Direction direction : Direction.values()) {
            var state = read(direction);
            if (state.containsKey("id")) {
                holds.add(new Hold(
                        direction,
                        state.getProperty("id"),
                        state.getProperty("reason"),
                        List.of(state.getProperty("paths").split("\0", -1)),
                        Boolean.parseBoolean(state.getProperty("approved"))));
            }
        }
        return List.copyOf(holds);
    }

    public synchronized void decide(Direction direction, String id, boolean approve) throws IOException {
        var state = read(direction);
        if (!id.equals(state.getProperty("id")))
            throw new IllegalArgumentException("The batch changed. Review it again.");
        if (approve && direction == Direction.INCOMING) PeerProgress.invalidate(ws);
        state.setProperty("approved", Boolean.toString(approve));
        save(direction, state);
    }

    static final class Batch {
        final Map<String, String> actions = new TreeMap<>();
        final Map<String, String> removed = new HashMap<>();
        final Map<String, String> added = new HashMap<>();
        final List<String> risky = new ArrayList<>();
        int population;
        int rewritten;
        boolean complete = true;
        java.util.function.BooleanSupplier stillAbsent = () -> true;

        void outgoing(Version next, Map<RepositoryPath, Version> applied) {
            change(
                    next.path(),
                    applied.get(next.path()),
                    next,
                    next.parents().stream().map(v -> v.value()).sorted().toList() + "/" + next.kind() + "/"
                            + next.content() + "/" + next.attributes());
        }

        void change(RepositoryPath key, Version before, Version after, String identity) {
            String path = key.value();
            if (after == null || after.kind() == Kind.TOMBSTONE) {
                if (before == null || before.kind() == Kind.TOMBSTONE) return;
                removed.put(path, digest(before));
                risky.add(path);
                actions.put("Delete " + path, identity);
            } else if (before == null || before.kind() == Kind.TOMBSTONE) {
                added.put(path, digest(after));
                actions.put("Add " + path, identity);
            } else {
                if (!digest(before).equals(digest(after))) {
                    rewritten++;
                    risky.add(path);
                }
                actions.merge("Update " + path, identity, (a, b) -> a + "/" + b);
            }
        }

        private static String digest(Version version) {
            return version.content() == null ? "directory" : version.content().digest();
        }

        String explain(int total) {
            var contents = new java.util.HashSet<>(removed.values());
            long moves = added.values().stream().filter(contents::contains).count();
            var stems = new java.util.HashSet<String>();
            for (String old : removed.keySet()) {
                int dot = old.lastIndexOf('.');
                if (dot > old.lastIndexOf('/')) stems.add(old.substring(0, dot));
            }
            long extensions = added.keySet().stream()
                    .filter(path -> {
                        int dot = path.lastIndexOf('.');
                        if (dot <= path.lastIndexOf('/')) return false;
                        String stem = path.substring(0, dot);
                        return removed.containsKey(stem) || stems.contains(stem);
                    })
                    .count();
            String reason = extensions >= 10
                    ? "possible extension changes"
                    : moves >= 10
                            ? "possible mass renames"
                            : rewritten > removed.size() ? "rapid rewrites" : "bulk deletions";
            return reason + " (" + total + " distinct paths in 60 seconds, " + removed.size() + " deletions and "
                    + rewritten + " rewrites in this batch)";
        }

        String signature() {
            StringBuilder canonical = new StringBuilder();
            actions.forEach((action, identity) -> canonical
                    .append(action.length())
                    .append(':')
                    .append(action)
                    .append(identity.length())
                    .append(':')
                    .append(identity));
            return hash(canonical.toString());
        }
    }

    private static String hash(String value) {
        return Sha256.hex(Sha256.of(value.getBytes(StandardCharsets.UTF_8)));
    }

    /** Preview forwarding without spending approval or recording a second observation. */
    boolean forwardingBlocked() throws IOException {
        // Retaining ciphertext can precede indexing, especially during peer catch-up.
        // Never forward a commit we could not yet project onto the local tree.
        if (ws.retainedStore().isPresent() && new PeerHistory(ws).pendingIndexCommits() > 0) return true;
        var index = ws.state().reader().projection();
        return incoming(index, Indexer.presented(index.histories()), ws.ignoreRules(), true)
                .isPresent();
    }

    Optional<Block> incoming(
            StateReader.Projection index, Map<RepositoryPath, Version> presented, IgnoreRules rules, boolean preview)
            throws IOException {
        var batch = index.materialized().isEmpty() ? new Batch() : incomingBatch(index, presented, rules);
        return assess(Direction.INCOMING, batch, preview);
    }

    static Batch incomingBatch(
            StateReader.Projection index, Map<RepositoryPath, Version> presented, IgnoreRules rules) {
        var batch = new Batch();
        for (var item : index.histories().entrySet()) {
            var path = item.getKey();
            var row = index.materialized().get(path);
            Version previous = row == null || row.appliedVersion() == null
                    ? null
                    : item.getValue().version(row.appliedVersion()).orElse(null);
            var head = presented.get(path);
            if (previous != null && previous.kind() != Kind.TOMBSTONE) batch.population++;
            if (head == previous
                    || (head != null && head.equals(previous))
                    || (head == null && (previous == null || previous.kind() == Kind.TOMBSTONE))
                    || rules.excludes(path.value(), Applier.trackedKind(path, head, index) == Kind.DIRECTORY)) continue;
            String ids = item.getValue().heads().stream()
                    .map(v -> v.id().value())
                    .sorted()
                    .toList()
                    .toString();
            batch.change(
                    path, previous, head, (previous == null ? "" : previous.id().value()) + ids);
        }
        return batch;
    }

    synchronized Optional<Block> assess(Direction direction, Batch batch, boolean preview) throws IOException {
        var state = read(direction);
        boolean held = state.containsKey("id");
        if (held && !batch.complete)
            return Optional.of(new Block("Bulk review awaits a complete, stable scan", false, 1));
        if (batch.risky.isEmpty()) {
            if (held && !preview) save(direction, new Properties());
            return Optional.empty();
        }
        long now = clock.millis();
        var recent = new Properties();
        for (String key : state.stringPropertyNames()) {
            if (key.startsWith("seen.") && Long.parseLong(state.getProperty(key)) > now - 60_000)
                recent.setProperty(key, state.getProperty(key));
        }
        for (String path : batch.risky) recent.setProperty("seen." + hash(path), Long.toString(now));
        int total = recent.size();
        if (!held && total < 100 && (total < 20 || total * 4L < batch.population)) {
            if (!preview) save(direction, recent);
            return Optional.empty();
        }
        String signature = batch.signature();
        boolean same = signature.equals(state.getProperty("signature"));
        if (!preview
                && same
                && Boolean.parseBoolean(state.getProperty("approved"))
                && !batch.stillAbsent.getAsBoolean()) {
            state.setProperty("approved", "false");
            save(direction, state);
            return Optional.of(
                    new Block("A reviewed deletion changed during capture. Scan again.", false, batch.actions.size()));
        }
        if (!preview && same && Boolean.parseBoolean(state.getProperty("approved"))) {
            // Leave an unapproved marker until completion, even for the short last
            // batch of a rolling burst. A crash must never become authorization.
            String id = UUID.randomUUID().toString();
            state.setProperty("id", id);
            state.setProperty("approved", "false");
            save(direction, state);
            spent.put(direction, id);
            return Optional.empty();
        }
        String reason = same ? state.getProperty("reason") : batch.explain(total);
        if (!preview && !same) {
            state.setProperty("signature", signature);
            state.setProperty("reason", reason);
            state.setProperty("paths", String.join("\0", batch.actions.keySet()));
            state.setProperty("id", UUID.randomUUID().toString());
            state.setProperty("approved", "false");
            save(direction, state);
        }
        return Optional.of(new Block(
                direction + " held for review: " + reason + ". Open Needs you on this computer.",
                !held,
                batch.actions.size()));
    }
}
