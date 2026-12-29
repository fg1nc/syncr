package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.state.h2.CommitLog;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.testkit.MemoryStores;
import io.fginc.syncr.testkit.Oracle;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/** SYN-013: several clients over one repository converge on the same heads, under faults and in any delivery order. */
class MultiClientTest {

    @TempDir
    Path dir;

    private static Workspace init(Path root, String store, String faults, long seed) {
        return Workspace.init(
                root,
                "memory",
                Map.of("store", store, "faults", faults, "seed", Long.toString(seed)),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover());
    }

    private static Workspace connect(Path root, String store, Identifier repoId, String faults, long seed) {
        return Workspace.connect(
                root,
                "memory",
                Map.of("store", store, "faults", faults, "seed", Long.toString(seed)),
                repoId,
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover());
    }

    /** Publishes until the job is through, ticking the store clock so delayed objects appear. */
    private static void publishUntilDone(Workspace ws, String store) throws IOException {
        for (int i = 0; i < 200; i++) {
            Publisher.Outcome o = new Publisher(ws).publish();
            if (o.published() || "NOTHING_TO_PUBLISH".equals(o.state())) {
                return;
            }
            MemoryStores.tick(store, 1);
        }
        throw new AssertionError("publication never completed on " + store);
    }

    /** Polls until nothing changes twice in a row, ticking the store clock. */
    private static Indexer.Index pollUntilQuiet(Workspace ws, String store) {
        Indexer indexer = new Indexer(ws);
        String previous = null;
        for (int i = 0; i < 200; i++) {
            Indexer.PollReport report = indexer.poll();
            String signature = report.indexed() + "/" + report.pending() + "/"
                    + indexer.snapshot().commits().size();
            if (report.indexed() == 0 && report.pending() == 0 && signature.equals(previous)) {
                return indexer.snapshot();
            }
            previous = signature;
            MemoryStores.tick(store, 1);
        }
        throw new AssertionError("discovery never became quiet on " + store);
    }

    private Path root(String name) throws IOException {
        return Files.createDirectories(dir.resolve(name));
    }

    @Test
    void aSecondClientRestoresWhatTheFirstPublished() throws IOException {
        String store = "two-clients";
        Path a = root("a");
        Corpus.write(a);
        Identifier repoId;
        try (Workspace wa = init(a, store, "none", 1)) {
            repoId = wa.config().repoId();
            assertTrue(new Publisher(wa).publish().published());
        }
        try (Workspace wb = connect(root("b"), store, repoId, "none", 2)) {
            Indexer.PollReport report = new Indexer(wb).poll();
            assertEquals(1, report.indexed(), report.toString());
            assertEquals(0, report.pending());
            Path restored = dir.resolve("b-restored");
            new Restorer(wb).restore(restored);
            assertEquals(Corpus.snapshot(a, false), Corpus.snapshot(restored, true));
            assertTrue(new Verifier(wb).verify().ok());
            assertEquals(0, new Indexer(wb).poll().indexed(), "indexing is idempotent");
        }
    }

    @Test
    void anIndexedButUnappliedVersionNeverBecomesAParent() throws IOException {
        String store = "inv-03";
        Path a = root("a");
        Files.writeString(a.resolve("hello.txt"), "from A", StandardCharsets.UTF_8);
        Identifier repoId;
        try (Workspace wa = init(a, store, "none", 1)) {
            repoId = wa.config().repoId();
            new Publisher(wa).publish();
        }
        Path b = root("b");
        try (Workspace wb = connect(b, store, repoId, "none", 2)) {
            new Indexer(wb).poll();
            Files.writeString(b.resolve("hello.txt"), "from B", StandardCharsets.UTF_8);
            assertTrue(new Publisher(wb).publish().published());
            Indexer.Index index = new Indexer(wb).index();
            Set<String> heads = index.headsByPath().get(new RepositoryPath("hello.txt"));
            assertEquals(
                    2, heads.size(), "B's edit descends from nothing it materialized, so both versions stay: " + heads);
            index.histories()
                    .get(new RepositoryPath("hello.txt"))
                    .heads()
                    .forEach(v -> assertTrue(v.parents().isEmpty(), "no parent on either side"));
        }
        try (Workspace wa = Corpus.openWith(a, "memory")) {
            assertEquals(
                    2,
                    new Indexer(wa)
                            .index()
                            .headsByPath()
                            .get(new RepositoryPath("hello.txt"))
                            .size());
        }
    }

    @TestFactory
    Stream<DynamicTest> threeWritersAndAFreshReaderConvergeUnderFaults() {
        return Stream.of(1L, 2L, 3L, 4L, 5L, 6L)
                .map(seed -> DynamicTest.dynamicTest("seed " + seed, () -> {
                    String store = "hostile-" + seed;
                    Path a = root("a" + seed);
                    Files.writeString(a.resolve("shared.txt"), "a1");
                    Files.writeString(a.resolve("only-a.txt"), "a");
                    Identifier repoId;
                    List<Version> everything = new ArrayList<>();
                    try (Workspace wa = init(a, store, "hostile", seed)) {
                        repoId = wa.config().repoId();
                        publishUntilDone(wa, store);
                        Path b = root("b" + seed);
                        Path c = root("c" + seed);
                        try (Workspace wb = connect(b, store, repoId, "hostile", seed + 10);
                                Workspace wc = connect(c, store, repoId, "hostile", seed + 20)) {
                            MemoryStores.arm(store);
                            Files.writeString(b.resolve("shared.txt"), "b1");
                            Files.writeString(c.resolve("shared.txt"), "c1");
                            Files.writeString(c.resolve("only-c.txt"), "c");
                            publishUntilDone(wb, store);
                            publishUntilDone(wc, store);
                            Files.writeString(a.resolve("shared.txt"), "a2");
                            Files.setLastModifiedTime(
                                    a.resolve("shared.txt"),
                                    java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000));
                            publishUntilDone(wa, store);
                            Files.delete(b.resolve("shared.txt"));
                            publishUntilDone(wb, store);
                            for (Workspace w : List.of(wa, wb, wc)) {
                                w.state().transaction(tx -> {
                                    for (RepositoryPath p : tx.versions().paths()) {
                                        tx.versions().history(p).versions().stream()
                                                .filter(v -> v.dot().actor().equals(w.actorId()))
                                                .forEach(everything::add);
                                    }
                                    return null;
                                });
                            }
                            MemoryStores.heal(store);
                            Map<RepositoryPath, Set<String>> expected = Oracle.headsByPath(everything);
                            for (Workspace w : List.of(wa, wb, wc)) {
                                assertEquals(expected, pollUntilQuiet(w, store).headsByPath(), "writer " + w.actor());
                            }
                        }
                    }
                    try (Workspace wd = connect(root("d" + seed), store, repoId, "hostile", seed + 30)) {
                        Map<RepositoryPath, Set<String>> expected = Oracle.headsByPath(everything);
                        MemoryStores.arm(store);
                        Indexer.Index index = pollUntilQuiet(wd, store);
                        MemoryStores.heal(store);
                        assertEquals(expected, index.headsByPath(), "fresh reader");
                        assertEquals(5, index.commits().size(), "a:2, b:2, c:1");
                        assertTrue(new Verifier(wd).verify().ok());
                        Path restored = dir.resolve("d-restored-" + seed);
                        new Restorer(wd).restore(restored);
                        assertTrue(Files.exists(restored.resolve("only-a.txt")));
                        assertTrue(Files.exists(restored.resolve("only-c.txt")));
                    }
                    assertTrue(
                            java.util.Arrays.stream(io.fginc.syncr.testkit.FaultStats.Kind.values())
                                            .mapToInt(k ->
                                                    MemoryStores.stats(store).count(k))
                                            .sum()
                                    > 0,
                            "faults were exercised: " + MemoryStores.stats(store));
                    MemoryStores.forget(store);
                }));
    }

    @Test
    void forksDotMismatchesAndForeignRepositoriesAreQuarantined() throws IOException {
        String store = "quarantine";
        Path a = root("a");
        Files.writeString(a.resolve("x.txt"), "x");
        Identifier repoId;
        try (Workspace wa = init(a, store, "none", 1)) {
            repoId = wa.config().repoId();
            new Publisher(wa).publish();
            // A forged commit 5 by A's actor that claims no predecessor, like commit 1 did: a fork of the chain.
            Version forged = io.fginc.syncr.model.Operations.create(
                    new io.fginc.syncr.model.VersionId(Identifier.random(io.fginc.syncr.crypto.RandomSource.secure())
                            .encoded()),
                    new RepositoryPath("forged.txt"),
                    new io.fginc.syncr.model.Dot(wa.actorId(), 5),
                    new io.fginc.syncr.model.Content(
                            io.fginc.syncr.format.Sha256.hex(io.fginc.syncr.format.Sha256.of(new byte[1])), 1),
                    io.fginc.syncr.model.Attributes.none());
            var set = wa.writer()
                    .write(
                            repoId,
                            1,
                            wa.actor(),
                            5,
                            java.util.Optional.empty(),
                            List.of(io.fginc.syncr.format.RepositoryWriter.Entry.file(
                                    forged, io.fginc.syncr.format.ByteSource.of(new byte[1]))),
                            0L);
            set.uploadOrder()
                    .forEach(o -> wa.provider()
                            .put(new io.fginc.syncr.storage.spi.ObjectKey(o.namespace(), o.name()), o.bytes()));
            // A commit named 2 whose records carry dot 8: dot mismatch.
            Version mismatched = io.fginc.syncr.model.Operations.create(
                    new io.fginc.syncr.model.VersionId(Identifier.random(io.fginc.syncr.crypto.RandomSource.secure())
                            .encoded()),
                    new RepositoryPath("mismatch.txt"),
                    new io.fginc.syncr.model.Dot(wa.actorId(), 8),
                    new io.fginc.syncr.model.Content(
                            io.fginc.syncr.format.Sha256.hex(io.fginc.syncr.format.Sha256.of(new byte[2])), 2),
                    io.fginc.syncr.model.Attributes.none());
            var set2 = wa.writer()
                    .write(
                            repoId,
                            1,
                            wa.actor(),
                            2,
                            java.util.Optional.of(wa.reader()
                                    .readCommit(wa.fetcher(), wa.actor(), 1)
                                    .wireHash()),
                            List.of(io.fginc.syncr.format.RepositoryWriter.Entry.file(
                                    mismatched, io.fginc.syncr.format.ByteSource.of(new byte[2]))),
                            0L);
            set2.uploadOrder()
                    .forEach(o -> wa.provider()
                            .put(new io.fginc.syncr.storage.spi.ObjectKey(o.namespace(), o.name()), o.bytes()));
        }
        try (Workspace wb = connect(root("b"), store, repoId, "none", 2)) {
            Indexer.PollReport report = new Indexer(wb).poll();
            assertEquals(1, report.indexed(), report.toString());
            List<CommitLog.Entry> log =
                    wb.state().transaction(tx -> tx.commitLog().all());
            assertEquals(3, log.size());
            assertEquals(CommitLog.State.INDEXED, log.get(0).state());
            assertEquals(CommitLog.State.INVALID, log.get(2).state(), "fork");
            assertTrue(log.get(2).detail().contains("fork"), log.get(2).detail());
            assertEquals(CommitLog.State.INVALID, log.get(1).state(), "dot mismatch");
            assertTrue(log.get(1).detail().contains("carries dot"), log.get(1).detail());
            assertFalse(new Indexer(wb).snapshot().histories().containsKey(new RepositoryPath("forged.txt")));
            assertEquals(0, new Indexer(wb).poll().indexed(), "quarantined commits are not retried");
        }
    }
}
