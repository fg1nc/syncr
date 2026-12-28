package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.state.h2.ApplyJournal;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.testkit.MemoryStores;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/** SYN-015: remote versions land in the folder through the journal; local edits survive as siblings. */
class ApplyTest {

    @TempDir
    Path dir;

    private static Workspace init(Path root, String store) {
        return Workspace.init(
                root,
                "memory",
                Map.of("store", store),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover());
    }

    private static Workspace connect(Path root, String store, Identifier repoId) {
        return Workspace.connect(
                root, "memory", Map.of("store", store), repoId, Corpus.PASSPHRASE.toCharArray(), Providers.discover());
    }

    private Path root(String name) throws IOException {
        return Files.createDirectories(dir.resolve(name));
    }

    private static Applier.Report sync(Workspace ws) throws IOException {
        new Indexer(ws).poll();
        Applier.Report report = new Applier(ws).apply();
        new Publisher(ws).publish();
        return report;
    }

    @Test
    void retriesKeepOnePlanAcrossRestart() throws IOException {
        prolongedOutage(false);
    }

    @Test
    void newerHeadSupersedesAnUnavailablePlan() throws IOException {
        prolongedOutage(true);
    }

    private void prolongedOutage(boolean update) throws IOException {
        String store = "apply-retry-" + update;
        Path a = root("a");
        Path b = root("b");
        try (Workspace sender = init(a, store)) {
            Files.writeString(a.resolve("file"), "first");
            assertTrue(new Publisher(sender).publish().published());
            ApplyJournal.Entry original;
            try (Workspace receiver = connect(b, store, sender.config().repoId())) {
                assertEquals(1, new Indexer(receiver).poll().indexed());
                original = retryWhileMissing(receiver, store);
                // Simulate unfinished rows from an older client before upgrading.
                receiver.state()
                        .transaction(tx -> tx.journal()
                                .plan(original.path(), original.target(), original.expectedPredecessorDigest()));
            }
            try (Workspace receiver = Workspace.open(b, Corpus.PASSPHRASE.toCharArray(), Providers.discover())) {
                if (update) {
                    Files.writeString(a.resolve("file"), "newer version");
                    assertTrue(new Publisher(sender).publish().published());
                    assertEquals(1, new Indexer(receiver).poll().indexed());
                }
                ApplyJournal.Entry pending = retryWhileMissing(receiver, store);
                assertEquals(!update, original.id() == pending.id());
                assertEquals(!update, original.target().equals(pending.target()));
                assertEquals(1, new Applier(receiver).apply().applied());
                assertEquals(update ? "newer version" : "first", Files.readString(b.resolve("file")));
                assertTrue(receiver.state().reader().unfinishedApplies().isEmpty());
                assertEquals(0, new Applier(receiver).apply().applied());
            }
        }
    }

    private static ApplyJournal.Entry retryWhileMissing(Workspace receiver, String store) throws IOException {
        receiver.downloads().clear();
        MemoryStores.intercept(store, (request, key) -> {
            if (request == MemoryStores.Request.GET && key.namespace().startsWith("objects/")) {
                throw new StorageException(FailureKind.NOT_FOUND, "temporarily missing dependency");
            }
        });
        try {
            for (int attempt = 0; attempt < 50; attempt++) {
                Applier.Report report = new Applier(receiver).apply();
                assertEquals(0, report.applied());
                assertEquals(1, report.notes().size(), report.toString());
                assertEquals(1, receiver.state().reader().unfinishedApplies().size());
            }
            return receiver.state().reader().unfinishedApplies().getFirst();
        } finally {
            MemoryStores.intercept(store, MemoryStores.Interceptor.NONE);
        }
    }

    @Test
    void remoteVersionsLandInTheFolderAndAreNotRepublished() throws IOException {
        String store = "apply-basic";
        Path a = root("a");
        Corpus.write(a);
        Identifier repoId;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
            new Publisher(wa).publish();
        }
        Path b = root("b");
        try (Workspace wb = connect(b, store, repoId)) {
            Applier.Report report = sync(wb);
            assertEquals(6, report.applied(), report.toString());
            assertEquals(4, report.directories());
            assertEquals(Corpus.snapshot(a, false), Corpus.snapshot(b, false));
            assertEquals(
                    "NOTHING_TO_PUBLISH", new Publisher(wb).publish().state(), "applied files are not republished");
            assertTrue(ws(wb).transaction(tx -> tx.journal().unfinished()).isEmpty());
        }
    }

    private static io.fginc.syncr.state.h2.StateStore ws(Workspace w) {
        return w.state();
    }

    @Test
    void editsDeletionsAndNewDirectoriesPropagateAndPreimagesAreKept() throws IOException {
        String store = "apply-changes";
        Path a = root("a");
        Path b = root("b");
        Corpus.write(a);
        Identifier repoId;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
            new Publisher(wa).publish();
        }
        try (Workspace wb = connect(b, store, repoId)) {
            sync(wb);
        }
        Files.writeString(a.resolve("hello.txt"), "hello again\n", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(
                a.resolve("hello.txt"),
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10_000));
        Files.delete(a.resolve("docs/small.bin"));
        Files.createDirectories(a.resolve("new-dir/inner"));
        Files.writeString(a.resolve("new-dir/inner/n.txt"), "n", StandardCharsets.UTF_8);
        try (Workspace wa = Corpus.open(a)) {
            new Publisher(wa).publish();
        }
        try (Workspace wb = Corpus.open(b)) {
            Applier.Report report = sync(wb);
            assertEquals(2, report.applied(), report.toString());
            assertEquals(1, report.deleted());
            assertEquals(2, report.directories());
            assertEquals(Corpus.snapshot(a, false), Corpus.snapshot(b, false));
            Path preimages = Config.stateDirectory(b).resolve("preimages");
            try (Stream<Path> kept = Files.list(preimages)) {
                assertEquals(2, kept.count(), "the old hello.txt and the deleted small.bin are retained");
            }
        }
    }

    @Test
    void aLocalEditDuringDownloadRemainsASibling() throws IOException {
        String store = "apply-race";
        Path a = root("a");
        Path b = root("b");
        Files.writeString(a.resolve("hello.txt"), "v1", StandardCharsets.UTF_8);
        Identifier repoId;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
            new Publisher(wa).publish();
        }
        try (Workspace wb = connect(b, store, repoId)) {
            sync(wb);
        }
        Files.writeString(a.resolve("hello.txt"), "v2 from A", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(
                a.resolve("hello.txt"),
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10_000));
        try (Workspace wa = Corpus.open(a)) {
            new Publisher(wa).publish();
        }
        try (Workspace wb = Corpus.open(b)) {
            new Indexer(wb).poll();
            Applier.Report report = new Applier(wb, point -> {
                        if (point.equals("after-stage")) {
                            try {
                                Files.writeString(
                                        b.resolve("hello.txt"), "edited on B meanwhile", StandardCharsets.UTF_8);
                            } catch (IOException e) {
                                throw new IllegalStateException(e);
                            }
                        }
                    })
                    .apply();
            assertEquals(1, report.localChanges(), report.toString());
            assertEquals("edited on B meanwhile", Files.readString(b.resolve("hello.txt")));
            assertTrue(new Publisher(wb).publish().published());
            Set<String> heads = new Indexer(wb).snapshot().headsByPath().get(new RepositoryPath("hello.txt"));
            assertEquals(2, heads.size(), "B's edit descends from v1 and stays beside A's v2: " + heads);
        }
    }

    @Test
    void aRemoteDeletionOfALocallyModifiedFileIsNotApplied() throws IOException {
        String store = "apply-delete-race";
        Path a = root("a");
        Path b = root("b");
        Files.writeString(a.resolve("keep.txt"), "v1", StandardCharsets.UTF_8);
        Identifier repoId;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
            new Publisher(wa).publish();
        }
        try (Workspace wb = connect(b, store, repoId)) {
            sync(wb);
        }
        Files.delete(a.resolve("keep.txt"));
        try (Workspace wa = Corpus.open(a)) {
            new Publisher(wa).publish();
        }
        Files.writeString(b.resolve("keep.txt"), "B still wants this", StandardCharsets.UTF_8);
        try (Workspace wb = Corpus.open(b)) {
            Applier.Report report = sync(wb);
            assertEquals(1, report.localChanges(), report.toString());
            assertTrue(Files.exists(b.resolve("keep.txt")));
            Set<String> heads = new Indexer(wb).snapshot().headsByPath().get(new RepositoryPath("keep.txt"));
            assertEquals(2, heads.size(), "tombstone and B's edit are siblings; content is presented");
        }
    }

    @TestFactory
    Stream<DynamicTest> crashAtEveryApplyBoundaryRecovers() {
        return Stream.of("after-plan", "after-stage", "after-check", "before-replace", "after-replace")
                .map(point -> DynamicTest.dynamicTest(point, () -> {
                    String store = "apply-crash-" + point;
                    Path a = root("a-" + point);
                    Path b = root("b-" + point);
                    Corpus.write(a);
                    Identifier repoId;
                    try (Workspace wa = init(a, store)) {
                        repoId = wa.config().repoId();
                        new Publisher(wa).publish();
                    }
                    try (Workspace wb = connect(b, store, repoId)) {
                        sync(wb);
                        assertEquals(Corpus.snapshot(a, false), Corpus.snapshot(b, false));
                    }
                    Files.writeString(a.resolve("hello.txt"), "second version\n", StandardCharsets.UTF_8);
                    Files.setLastModifiedTime(
                            a.resolve("hello.txt"),
                            java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10_000));
                    try (Workspace wa = Corpus.open(a)) {
                        new Publisher(wa).publish();
                    }
                    try (Workspace wb = Corpus.open(b)) {
                        new Indexer(wb).poll();
                        try {
                            new Applier(wb, p -> {
                                        if (p.equals(point)) {
                                            throw new PublisherRecoveryTest.Killed(point);
                                        }
                                    })
                                    .apply();
                            throw new AssertionError("hook did not fire at " + point);
                        } catch (PublisherRecoveryTest.Killed expected) {
                            // the process died here
                        }
                    }
                    try (Workspace wb = Corpus.open(b)) {
                        new Applier(wb).apply();
                        assertEquals("second version\n", Files.readString(b.resolve("hello.txt")), point);
                        assertEquals(Corpus.snapshot(a, false), Corpus.snapshot(b, false), point);
                        List<ApplyJournal.Entry> unfinished =
                                ws(wb).transaction(tx -> tx.journal().unfinished());
                        assertTrue(unfinished.isEmpty(), point + ": " + unfinished);
                        assertEquals(
                                "NOTHING_TO_PUBLISH",
                                new Publisher(wb).publish().state(),
                                point);
                        try (Stream<Path> stage =
                                Files.list(Config.stateDirectory(b).resolve("stage"))) {
                            assertEquals(0, stage.count(), point + ": stage released");
                        }
                    }
                }));
    }

    @Test
    void aStagingFailureLeavesThePriorVersionUntouched() throws IOException {
        assumeTrue(java.nio.file.FileSystems.getDefault()
                        .supportedFileAttributeViews()
                        .contains("posix")
                && !"root".equals(System.getProperty("user.name")));
        String store = "apply-diskfail";
        Path a = root("a");
        Path b = root("b");
        Files.writeString(a.resolve("hello.txt"), "v1", StandardCharsets.UTF_8);
        Identifier repoId;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
            new Publisher(wa).publish();
        }
        try (Workspace wb = connect(b, store, repoId)) {
            sync(wb);
        }
        Files.writeString(a.resolve("hello.txt"), "v2", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(
                a.resolve("hello.txt"),
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10_000));
        try (Workspace wa = Corpus.open(a)) {
            new Publisher(wa).publish();
        }
        Path stage = Files.createDirectories(Config.stateDirectory(b).resolve("stage"));
        Files.setPosixFilePermissions(stage, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE));
        try (Workspace wb = Corpus.open(b)) {
            new Indexer(wb).poll();
            assertThrows(IOException.class, () -> new Applier(wb).apply());
            assertEquals("v1", Files.readString(b.resolve("hello.txt")), "the prior version is intact");
        } finally {
            Files.setPosixFilePermissions(
                    stage,
                    Set.of(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE));
        }
        try (Workspace wb = Corpus.open(b)) {
            new Applier(wb).apply();
            assertEquals("v2", Files.readString(b.resolve("hello.txt")), "and applies once staging works again");
        }
        assertFalse(Files.exists(b.resolve("hello.txt.syncr-restore-tmp")));
    }
}
