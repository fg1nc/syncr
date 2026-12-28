package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.PathHistory;
import io.fginc.syncr.model.Projection;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.testkit.FaultConfig;
import io.fginc.syncr.testkit.MemoryStores;
import io.fginc.syncr.testkit.Oracle;
import io.fginc.syncr.testkit.Simulation;
import io.fginc.syncr.testkit.Step;
import io.fginc.syncr.testkit.StepGenerator;
import io.fginc.syncr.testkit.Traces;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * SYN-016: two to five real clients (engine, H2 state, folders) over one
 * repository, driven by seeded scripts through partitions, invisible objects,
 * crashes, offline edits and conflicting deletes. Once connectivity returns,
 * every client reaches the same heads as the oracle and the same folder, no
 * concurrent version disappears, and the trace of every seed is retained.
 */
class ConvergenceTest {

    private static final int STEPS = 40;

    @TempDir
    Path dir;

    /** N clients on one memory store, each a real workspace with its own folder and state. */
    private final class Fleet implements AutoCloseable {
        final String store;
        final String providerId;
        final java.util.function.IntFunction<Map<String, String>> config;
        final long seed;
        final Random crashes;
        final double crashRate;
        final List<Path> roots = new ArrayList<>();
        final List<Workspace> clients = new ArrayList<>();
        final List<String> trace = new ArrayList<>();
        final Identifier repoId;
        long mtime = System.currentTimeMillis() + 60_000;

        /** Clients over the faulty memory store. */
        Fleet(String store, int size, String faults, long seed, double crashRate) throws IOException {
            this(
                    store,
                    size,
                    "memory",
                    i -> Map.of("store", store, "faults", faults, "seed", Long.toString(seed + i)),
                    seed,
                    crashRate);
        }

        Fleet(
                String store,
                int size,
                String providerId,
                java.util.function.IntFunction<Map<String, String>> config,
                long seed,
                double crashRate)
                throws IOException {
            this.store = store;
            this.providerId = providerId;
            this.config = config;
            this.seed = seed;
            this.crashes = new Random(seed * 7919);
            this.crashRate = crashRate;
            for (int i = 0; i < size; i++) {
                roots.add(Files.createDirectories(dir.resolve(store + "-c" + i)));
            }
            Workspace first = Workspace.init(
                    roots.getFirst(),
                    providerId,
                    config.apply(0),
                    Corpus.PASSPHRASE.toCharArray(),
                    Corpus.SIZE,
                    Providers.discover());
            clients.add(first);
            repoId = first.config().repoId();
            for (int i = 1; i < size; i++) {
                clients.add(connect(i));
            }
        }

        Workspace connect(int i) {
            return Workspace.connect(
                    roots.get(i),
                    providerId,
                    config.apply(i),
                    repoId,
                    Corpus.PASSPHRASE.toCharArray(),
                    Providers.discover());
        }

        void tick() {
            if (providerId.equals("memory")) {
                MemoryStores.tick(store, 1);
            }
        }

        Workspace client(int i) {
            return clients.get(i);
        }

        /**
         * The process died at a durable boundary: the workspace is dropped and
         * reopened on the same state. A partition at that moment delays the
         * reopening, as the daemon would retry, rather than ending the run.
         */
        void restart(int i) {
            clients.get(i).close();
            for (int attempt = 0; ; attempt++) {
                try {
                    clients.set(i, Corpus.open(roots.get(i)));
                    return;
                } catch (io.fginc.syncr.storage.spi.StorageException e) {
                    if (!e.kind().isTransient() || attempt >= 20) {
                        throw e;
                    }
                    tick();
                }
            }
        }

        Publisher.Hooks crashPoints(int i) {
            return point -> {
                if (crashRate > 0 && crashes.nextDouble() < crashRate) {
                    throw new PublisherRecoveryTest.Killed("c" + i + " " + point);
                }
            };
        }

        void write(int i, String path, String text) throws IOException {
            Path file = roots.get(i).resolve(path);
            Files.createDirectories(file.getParent());
            Files.writeString(file, text, StandardCharsets.UTF_8);
            Files.setLastModifiedTime(file, FileTime.fromMillis(mtime += 2_000));
        }

        /** Runs one scripted step; a crash or a provider failure is recorded and the client carries on next time. */
        void run(Step step) throws IOException {
            String outcome;
            try {
                outcome = switch (step.kind()) {
                    case EDIT -> {
                        write(step.client(), step.path(), step.text());
                        yield "written";
                    }
                    case DELETE -> {
                        yield Files.deleteIfExists(roots.get(step.client()).resolve(step.path()))
                                ? "deleted"
                                : "absent";
                    }
                    case RESOLVE -> {
                        Workspace ws = client(step.client());
                        RepositoryPath path = new RepositoryPath(step.path());
                        boolean conflicted = new Conflicts(ws)
                                .list().stream().anyMatch(c -> c.path().equals(path));
                        if (!conflicted) {
                            yield "nothing to resolve";
                        }
                        Resolver.Outcome o = new Resolver(ws).discard(path);
                        yield "discarded, " + o.resolution() + " over " + o.parents();
                    }
                    case PUBLISH -> {
                        Publisher.Outcome o =
                                new Publisher(client(step.client()), crashPoints(step.client())).publish();
                        yield o.state() + (o.seq().map(s -> " " + s).orElse(""));
                    }
                    case POLL -> {
                        Workspace ws = client(step.client());
                        Indexer.PollReport p = new Indexer(ws).poll();
                        Applier.Report a = new Applier(ws, crashPoints(step.client())::at).apply();
                        yield "indexed " + p.indexed() + " pending " + p.pending() + ", applied " + a.applied()
                                + " deleted " + a.deleted() + " kept " + a.localChanges();
                    }
                    case TICK -> {
                        tick();
                        yield "";
                    }
                };
            } catch (PublisherRecoveryTest.Killed crash) {
                restart(step.client());
                outcome = "[" + crash.getMessage() + "; restarted]";
            } catch (EngineException | io.fginc.syncr.storage.spi.StorageException e) {
                outcome = "[failed: " + e.getMessage() + "]";
            }
            trace.add(step + "  " + outcome);
        }

        /** Heals the store and syncs everyone round-robin until two rounds change nothing anywhere. */
        int quiesce() throws IOException {
            if (providerId.equals("memory")) {
                MemoryStores.heal(store);
            }
            String previous = null;
            for (int round = 1; round <= Simulation.QUIESCENCE_ROUNDS; round++) {
                boolean published = false;
                for (int i = 0; i < clients.size(); i++) {
                    Workspace ws = client(i);
                    Indexer.PollReport p = new Indexer(ws).poll();
                    Applier.Report a = new Applier(ws).apply();
                    Publisher.Outcome o = new Publisher(ws).publish();
                    trace.add("round " + round + " c" + i + ": indexed " + p.indexed() + " pending " + p.pending()
                            + " " + p.notes() + "; applied " + a.applied() + " kept " + a.localChanges() + " "
                            + a.notes() + "; " + o.state());
                    if (!o.published() && !"NOTHING_TO_PUBLISH".equals(o.state())) {
                        throw new AssertionError("c" + i + " cannot publish after heal: " + o);
                    }
                    if (o.published()) {
                        published = true;
                        if (a.localChanges() > 0) {
                            new Applier(ws).apply();
                        }
                    }
                    tick();
                }
                String signature = signature();
                if (!published && signature.equals(previous)) {
                    trace.add("heal; quiesced after " + round + " rounds");
                    return round;
                }
                previous = signature;
            }
            throw new AssertionError("no quiescence within " + Simulation.QUIESCENCE_ROUNDS + " rounds");
        }

        private String signature() throws IOException {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < clients.size(); i++) {
                sb.append(new Indexer(client(i)).snapshot().headsByPath()).append(folder(roots.get(i)));
            }
            return sb.toString();
        }

        /** Every version any client holds; the oracle recomputes heads from scratch over it. */
        List<Version> everything() {
            List<Version> all = new ArrayList<>();
            for (Workspace ws : clients) {
                ws.state().transaction(tx -> {
                    for (RepositoryPath p : tx.versions().paths()) {
                        all.addAll(tx.versions().history(p).versions());
                    }
                    return null;
                });
            }
            return all;
        }

        /** The convergence and loss-preservation checks; returns a description of the first violation. */
        String check() throws IOException {
            Map<RepositoryPath, Set<String>> expected = Oracle.headsByPath(everything());
            Map<String, String> folder0 = folder(roots.getFirst());
            for (int i = 0; i < clients.size(); i++) {
                Indexer.Index index = new Indexer(client(i)).snapshot();
                if (!expected.equals(index.headsByPath())) {
                    List<io.fginc.syncr.state.h2.CommitLog.Entry> log =
                            client(i).state().transaction(tx -> tx.commitLog().all());
                    return "c" + i + " heads " + index.headsByPath() + " differ from the oracle " + expected
                            + "; commit log " + log;
                }
                Map<String, String> folder = folder(roots.get(i));
                if (!folder0.equals(folder)) {
                    return "c" + i + " folder " + folder + " differs from c0 " + folder0;
                }
                for (Map.Entry<RepositoryPath, PathHistory> e :
                        index.histories().entrySet()) {
                    Projection projection = Projection.of(e.getValue().heads());
                    String at = folder.get(e.getKey().value());
                    if (projection.normalPath().isEmpty()) {
                        if (at != null && !at.isEmpty()) {
                            return "c" + i + " still has " + e.getKey() + " after every side deleted it";
                        }
                        continue;
                    }
                    Version normal = projection.normalPath().get().representative();
                    if (normal.kind() == Kind.FILE && !normal.content().digest().equals(at)) {
                        return "c" + i + " " + e.getKey() + " holds " + at + ", not the presented " + normal.id();
                    }
                    for (Projection.PresentedHead side : projection.conflicts()) {
                        Version v = side.representative();
                        if (v.kind() != Kind.FILE) {
                            continue;
                        }
                        String copy = folder.get(e.getKey().value() + ".syncr-conflict-" + v.id().value());
                        if (!v.content().digest().equals(copy)) {
                            return "c" + i + " lost the concurrent version " + v.id() + " of " + e.getKey();
                        }
                    }
                }
                if (!new Conflicts(client(i))
                        .list().stream().allMatch(c -> c.sides().size() >= 2)) {
                    return "c" + i + " lists a conflict with one side";
                }
            }
            Verifier.Report verified = new Verifier(clients.getFirst()).verify();
            if (!verified.ok()) {
                return "verify: " + verified.problems();
            }
            return null;
        }

        @Override
        public void close() {
            clients.forEach(Workspace::close);
            if (providerId.equals("memory")) {
                MemoryStores.forget(store);
            }
        }
    }

    /** Relative path to digest for every file, directories with an empty value; the state directory is skipped. */
    static Map<String, String> folder(Path root) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.sorted().toList()) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (rel.isEmpty() || rel.startsWith(".syncr")) {
                    continue;
                }
                out.put(rel, Files.isDirectory(p) ? "" : Sha256.hex(Sha256.of(Files.readAllBytes(p))));
            }
        }
        return out;
    }

    private void runScenario(String name, long seed, String faults, FaultConfig config, double crashRate)
            throws IOException {
        int size = 2 + (int) (seed % 4); // two to five clients
        List<Step> steps = StepGenerator.generate(seed, size, STEPS);
        String store = name + "-" + seed;
        String verdict;
        List<String> trace;
        int rounds = 0;
        try (Fleet fleet = new Fleet(store, size, faults, seed, crashRate)) {
            fleet.write(0, "notes.txt", "start");
            new Publisher(fleet.client(0)).publish();
            for (int i = 1; i < size; i++) {
                new Indexer(fleet.client(i)).poll();
                new Applier(fleet.client(i)).apply();
            }
            MemoryStores.arm(store);
            try {
                for (Step step : steps) {
                    fleet.run(step);
                }
                rounds = fleet.quiesce();
                verdict = fleet.check();
            } catch (AssertionError | RuntimeException e) {
                verdict = e.toString() + " at " + e.getStackTrace()[0];
            }
            trace = fleet.trace;
            trace.add("faults " + MemoryStores.stats(store));
        }
        Simulation.Result result =
                new Simulation.Result(verdict == null, verdict == null ? "converged" : verdict, null, trace, rounds);
        Path file = Traces.persist(name, seed, config, steps, result);
        if (verdict != null) {
            fail("seed " + seed + " (" + size + " clients): " + verdict + " (trace " + file + ")");
        }
    }

    @TestFactory
    Stream<DynamicTest> twoToFiveClientsConvergeOnAHealthyStore() {
        return Stream.of(1L, 2L, 3L, 4L)
                .map(seed -> DynamicTest.dynamicTest(
                        "seed " + seed, () -> runScenario("engine-healthy", seed, "none", FaultConfig.none(), 0)));
    }

    @TestFactory
    Stream<DynamicTest> twoToFiveClientsConvergeThroughPartitionsAndCrashes() {
        return Stream.iterate(1L, s -> s + 1)
                .limit(12)
                .map(seed -> DynamicTest.dynamicTest(
                        "seed " + seed,
                        () -> runScenario("engine-hostile", seed, "hostile", FaultConfig.hostile(), 0.05)));
    }

    @Test
    void directoryRecreationDescendsFromDeletionAndSurvivesFreshRestore() throws IOException {
        try (Fleet fleet = new Fleet("recreate-dir", 2, "none", 1, 0)) {
            Workspace a = fleet.client(0);
            Path folder = a.root().resolve("docs");
            RepositoryPath docs = new RepositoryPath("docs");
            Files.createDirectory(folder);
            fleet.quiesce();
            for (boolean withChild : List.of(false, true)) {
                Files.delete(folder);
                fleet.quiesce();
                assertFalse(Files.exists(fleet.client(1).root().resolve("docs")));
                Version deletion = a.state().reader().appliedVersions().get(docs);
                assertEquals(Kind.TOMBSTONE, deletion.kind());

                Files.createDirectory(folder);
                if (withChild) fleet.write(0, "docs/child", "recreated");
                assertEquals(1, new Publisher(a).publish().directories());
                Version recreated = a.state().reader().appliedVersions().get(docs);
                assertEquals(Kind.DIRECTORY, recreated.kind());
                assertEquals(Set.of(deletion.id()), recreated.parents());
                fleet.quiesce();
                assertEquals(null, fleet.check());
                Path restored = dir.resolve("restore-" + withChild);
                new Restorer(fleet.client(1)).restore(restored);
                assertEquals(folder(a.root()), folder(restored));
                assertEquals("NOTHING_TO_PUBLISH", new Publisher(a).publish().state());
            }
            fleet.roots.add(Files.createDirectory(dir.resolve("fresh")));
            fleet.clients.add(fleet.connect(2));
            fleet.quiesce();
            assertEquals(null, fleet.check());
            Files.delete(folder.resolve("child"));
            Files.delete(folder);
            fleet.quiesce();
            assertEquals(null, fleet.check());
            for (Workspace ws : fleet.clients) {
                assertFalse(Files.exists(ws.root().resolve("docs")));
                assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
            }
        }
    }

    @Test
    void concurrentMoveAndDeletePreserveOfflineEditsAfterRestart() throws IOException {
        try (Fleet fleet = new Fleet("move-and-delete", 2, "none", 1, 0)) {
            fleet.write(0, "original", "keep me");
            fleet.write(0, "shared", "initial");
            fleet.quiesce();
            Path a = fleet.roots.get(0);
            Path b = fleet.roots.get(1);
            Files.move(a.resolve("original"), a.resolve("moved"));
            Files.delete(b.resolve("original"));
            fleet.write(1, "shared", "offline");
            for (int i = 0; i < 10; i++) {
                fleet.write(0, "shared", "online " + i);
                assertTrue(new Publisher(fleet.client(0)).publish().published());
            }
            fleet.restart(1);
            assertTrue(new Publisher(fleet.client(1)).publish().published());
            fleet.quiesce();
            assertEquals(null, fleet.check());
            for (Workspace ws : fleet.clients) {
                assertFalse(Files.exists(ws.root().resolve("original")));
                assertEquals("keep me", Files.readString(ws.root().resolve("moved")));
                assertEquals(1, new Conflicts(ws).list().size());
                Path copy;
                try (Stream<Path> paths = Files.list(ws.root())) {
                    copy = paths.filter(p -> p.getFileName().toString().startsWith("shared.syncr-conflict-"))
                            .findFirst()
                            .orElseThrow();
                }
                assertEquals(
                        Set.of("offline", "online 9"),
                        Set.of(
                                Files.readString(copy),
                                Files.readString(ws.root().resolve("shared"))));
            }
        }
    }

    @Test
    void restoreKeepsItsSnapshotWhenTheOtherClientPublishesDuringPlanning() throws IOException {
        try (Fleet fleet = new Fleet("restore-snapshot", 2, "none", 1, 0)) {
            fleet.write(0, "edit", "before");
            fleet.write(0, "deleted", "also before");
            fleet.quiesce();
            Path a = fleet.roots.get(0);
            Path b = fleet.roots.get(1);
            Map<String, String> before = folder(b);
            fleet.write(0, "edit", "after");
            Files.delete(a.resolve("deleted"));
            fleet.write(0, "added", "also after");
            Path restored = dir.resolve("snapshot");
            // Naming is decided after snapshot selection and before the first object is fetched.
            new Restorer(fleet.client(1), destination -> {
                        try {
                            assertTrue(new Publisher(fleet.client(0)).publish().published());
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                        return NamingRule.of(destination);
                    })
                    .restore(restored);
            assertEquals(before, folder(restored));
            assertEquals(before, folder(b));
            fleet.quiesce();
            assertEquals(null, fleet.check());
            assertEquals("after", Files.readString(b.resolve("edit")));
            assertEquals(before, folder(restored));
        }
    }

    /** Two publishers interleave at the finest grain the engine offers; there is no CAS, lock or conditional write. */
    @Test
    void simultaneousPublishersBothSurvive() throws IOException {
        try (Fleet fleet = new Fleet("simultaneous", 3, "none", 1, 0)) {
            fleet.write(0, "shared.txt", "v1");
            new Publisher(fleet.client(0)).publish();
            for (int i = 1; i < 3; i++) {
                new Indexer(fleet.client(i)).poll();
                new Applier(fleet.client(i)).apply();
            }
            fleet.write(0, "shared.txt", "from A");
            fleet.write(1, "shared.txt", "from B");
            Publisher.Outcome[] inner = new Publisher.Outcome[1];
            Publisher.Outcome outer = new Publisher(fleet.client(0), point -> {
                        if (point.equals("after-spool") && inner[0] == null) {
                            try {
                                inner[0] = new Publisher(fleet.client(1)).publish();
                            } catch (IOException e) {
                                throw new IllegalStateException(e);
                            }
                        }
                    })
                    .publish();
            assertTrue(outer.published(), outer.toString());
            assertTrue(inner[0].published(), inner[0].toString());
            Workspace reader = fleet.client(2);
            Indexer.Index index = new Indexer(reader).index();
            assertEquals(3, index.commits().size(), "A:2, B:1");
            Set<String> heads = index.headsByPath().get(new RepositoryPath("shared.txt"));
            assertEquals(2, heads.size(), "both edits of v1 survive: " + heads);
            assertEquals(Oracle.headsByPath(fleet.everything()), index.headsByPath());
            fleet.quiesce();
            assertEquals(null, fleet.check());
        }
    }

    /**
     * The same offline edits and conflicting deletes delivered in every order
     * of three clients settle on the same logical versions and the same folder.
     */
    @Test
    void everyDeliveryOrderSettlesOnTheSameLogicalVersions() throws IOException {
        List<List<Integer>> orders = List.of(
                List.of(0, 1, 2),
                List.of(0, 2, 1),
                List.of(1, 0, 2),
                List.of(1, 2, 0),
                List.of(2, 0, 1),
                List.of(2, 1, 0));
        Set<String> logical = new TreeSet<>();
        Set<String> folders = new TreeSet<>();
        for (List<Integer> order : orders) {
            String store = "order-" + order.stream().map(String::valueOf).reduce("", String::concat);
            try (Fleet fleet = new Fleet(store, 3, "none", 1, 0)) {
                fleet.write(0, "shared.txt", "v1");
                fleet.write(0, "doomed.txt", "d1");
                fleet.write(0, "docs/plan.md", "p1");
                new Publisher(fleet.client(0)).publish();
                for (int i = 1; i < 3; i++) {
                    new Indexer(fleet.client(i)).poll();
                    new Applier(fleet.client(i)).apply();
                }
                // Offline: everyone edits without talking to anyone.
                fleet.write(0, "shared.txt", "a2");
                Files.delete(fleet.roots.get(0).resolve("doomed.txt"));
                fleet.write(1, "shared.txt", "b2");
                Files.delete(fleet.roots.get(1).resolve("doomed.txt"));
                fleet.write(1, "docs/plan.md", "b-plan");
                fleet.write(2, "doomed.txt", "c keeps it");
                Files.delete(fleet.roots.get(2).resolve("docs/plan.md"));
                for (int i : order) {
                    new Publisher(fleet.client(i)).publish();
                }
                for (int i : order) {
                    Workspace ws = fleet.client(i);
                    new Indexer(ws).poll();
                    new Applier(ws).apply();
                }
                fleet.quiesce();
                String verdict = fleet.check();
                assertEquals(null, verdict, "order " + order + ": " + verdict);
                // Version ids are random per run: compare (actor rank, kind, digest) heads and folder contents.
                Map<RepositoryPath, Set<String>> shape = new TreeMap<>(Comparator.comparing(RepositoryPath::value));
                Map<io.fginc.syncr.model.ActorId, Integer> rank = new LinkedHashMap<>();
                for (Workspace ws : fleet.clients) {
                    rank.put(ws.actorId(), rank.size());
                }
                new Indexer(fleet.client(0)).snapshot().histories().forEach((path, history) -> {
                    Set<String> heads = new TreeSet<>();
                    for (Version v : history.heads()) {
                        heads.add(rank.get(v.dot().actor()) + ":" + v.kind()
                                + (v.kind() == Kind.FILE ? ":" + v.content().digest() : ""));
                    }
                    shape.put(path, heads);
                });
                logical.add(shape.toString());
                folders.add(folder(fleet.roots.getFirst()).values().stream()
                        .sorted()
                        .toList()
                        .toString());
            }
        }
        assertEquals(1, logical.size(), "every order settles on the same versions: " + logical);
        assertEquals(1, folders.size(), "and the same folder contents");
    }

    /**
     * The same story on the filesystem backend, the one a user runs today:
     * offline edits, conflicting deletes, a discard, then a wiped client
     * rejoining with a fresh actor.
     */
    @Test
    void threeClientsOverTheFilesystemBackendConvergeAndAWipedOneRejoins() throws IOException {
        Path location = Files.createDirectories(dir.resolve("fs-store"));
        try (Fleet fleet = new Fleet("fs", 3, "filesystem", i -> Map.of("root", location.toString()), 1, 0)) {
            fleet.write(0, "shared.txt", "v1");
            fleet.write(0, "doomed.txt", "d1");
            fleet.write(0, "docs/plan.md", "p1");
            new Publisher(fleet.client(0)).publish();
            for (int i = 1; i < 3; i++) {
                new Indexer(fleet.client(i)).poll();
                new Applier(fleet.client(i)).apply();
            }
            fleet.write(0, "shared.txt", "a2");
            Files.delete(fleet.roots.get(0).resolve("doomed.txt"));
            fleet.write(1, "shared.txt", "b2");
            Files.delete(fleet.roots.get(1).resolve("doomed.txt"));
            fleet.write(1, "docs/plan.md", "b-plan");
            fleet.write(2, "doomed.txt", "c keeps it");
            Files.delete(fleet.roots.get(2).resolve("docs/plan.md"));
            for (Workspace ws : fleet.clients) {
                new Publisher(ws).publish();
            }
            fleet.quiesce();
            assertEquals(null, fleet.check());
            List<Conflicts.Conflict> conflicts = new Conflicts(fleet.client(1)).list();
            assertEquals(3, conflicts.size(), "shared, doomed and the plan: " + conflicts);
            assertEquals(
                    "c keeps it", Files.readString(fleet.roots.get(0).resolve("doomed.txt")), "content over deletes");
            new Resolver(fleet.client(1)).discard(new RepositoryPath("shared.txt"));
            fleet.quiesce();
            assertEquals(null, fleet.check());
            assertEquals(2, new Conflicts(fleet.client(0)).list().size());
            Map<String, String> before = folder(fleet.roots.get(2));
            fleet.client(2).close();
            try (Stream<Path> walk = Files.walk(fleet.roots.get(2))) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                });
            }
            Files.createDirectories(fleet.roots.get(2));
            fleet.clients.set(2, fleet.connect(2));
            fleet.quiesce();
            assertEquals(null, fleet.check());
            assertEquals(before, folder(fleet.roots.get(2)));
            assertTrue(new Verifier(fleet.client(2)).verify().ok());
        }
    }

    /** A client whose folder and state are wiped rejoins as a new actor and gets everything back, copies included. */
    @Test
    void aWipedClientRejoinsAndConverges() throws IOException {
        try (Fleet fleet = new Fleet("rejoin", 3, "none", 1, 0)) {
            fleet.write(0, "shared.txt", "v1");
            fleet.write(0, "docs/plan.md", "p1");
            new Publisher(fleet.client(0)).publish();
            for (int i = 1; i < 3; i++) {
                new Indexer(fleet.client(i)).poll();
                new Applier(fleet.client(i)).apply();
            }
            fleet.write(0, "shared.txt", "a2");
            fleet.write(1, "shared.txt", "b2");
            Files.delete(fleet.roots.get(2).resolve("shared.txt"));
            fleet.write(2, "docs/plan.md", "c-plan");
            for (Workspace ws : fleet.clients) {
                new Publisher(ws).publish();
            }
            fleet.quiesce();
            assertEquals(null, fleet.check());
            assertEquals(1, new Conflicts(fleet.client(2)).list().size(), "shared.txt: a2, b2 and a deletion");
            Map<String, String> before = folder(fleet.roots.get(2));
            // Client 2 loses its disk.
            fleet.client(2).close();
            try (Stream<Path> walk = Files.walk(fleet.roots.get(2))) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                });
            }
            Files.createDirectories(fleet.roots.get(2));
            fleet.clients.set(2, fleet.connect(2));
            assertFalse(fleet.client(2).actorId().equals(fleet.client(0).actorId()));
            fleet.quiesce();
            assertEquals(null, fleet.check());
            assertEquals(before, folder(fleet.roots.get(2)), "the wiped client gets its folder back, copies included");
            assertEquals(
                    "NOTHING_TO_PUBLISH",
                    new Publisher(fleet.client(2)).publish().state());
        }
    }
}
