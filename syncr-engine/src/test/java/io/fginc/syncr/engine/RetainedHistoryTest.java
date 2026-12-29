package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.crypto.ActorKey;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.format.ObjectSealer;
import io.fginc.syncr.format.SealedObject;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

class RetainedHistoryTest {
    @TempDir
    Path dir;

    private static final RepositoryPath NOTE = new RepositoryPath("note.txt");

    @BeforeEach
    void supportedFilesystem() {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
    }

    private Workspace init(Path root) {
        return Workspace.initPeer(root, Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE);
    }

    private Workspace open(Path root) {
        return Workspace.openPeer(root, Corpus.PASSPHRASE.toCharArray());
    }

    private Publisher.Outcome capture(Workspace ws) throws IOException {
        return new Publisher(ws).publish(Scanner.HashPolicy.ALL);
    }

    private RetainedStore.Page inventory(Workspace ws) {
        RetainedStore store = ws.retainedStore().orElseThrow();
        return store.inventory(store.generation(), 0, null, 128, 65_536);
    }

    @Test
    void capacityIsChargedAtRenameEvenWhenCatalogWriteIsInterrupted() throws Exception {
        Path root = dir.resolve("quota");
        try (Workspace ws = init(root)) {
            var store = ws.retainedStore().orElseThrow();
            long start = store.usage().retainedBytes();
            store.saveByteLimit(start + Corpus.SIZE.b());
            var object = ws.sealer().seal(ObjectKind.DATA, new byte[] {1});
            store.hooks(point -> {
                if (point.equals("before-directory-force")) throw new IOException("interrupted");
            });
            assertThrows(StorageException.class, () -> install(store, object));
            store.hooks(point -> {});
            assertEquals(start + Corpus.SIZE.b(), store.usage().retainedBytes());
            install(store, object);
            install(store, object);
            assertEquals(start + Corpus.SIZE.b(), store.usage().retainedBytes());
        }
        try (Workspace ws = open(root)) {
            var store = ws.retainedStore().orElseThrow();
            assertEquals(store.byteLimit(), store.usage().retainedBytes());
            assertThrows(
                    StorageException.class, () -> install(store, ws.sealer().seal(ObjectKind.DATA, new byte[] {2})));
            store.setByteLimit(store.byteLimit() + Corpus.SIZE.b());
            var one = ws.sealer().seal(ObjectKind.DATA, new byte[] {3});
            var two = ws.sealer().seal(ObjectKind.DATA, new byte[] {4});
            try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var results = pool.invokeAll(List.<java.util.concurrent.Callable<Boolean>>of(
                        () -> admitted(store, one), () -> admitted(store, two)));
                assertNotEquals(results.getFirst().get(), results.getLast().get());
            }
            assertEquals(store.byteLimit(), store.usage().retainedBytes());
        }
    }

    private static boolean admitted(RetainedStore store, SealedObject object) {
        try {
            install(store, object);
            return true;
        } catch (StorageException full) {
            assertEquals(FailureKind.QUOTA_EXCEEDED, full.kind());
            return false;
        }
    }

    private static void install(RetainedStore store, SealedObject object) {
        store.installExact(
                new ObjectKey(object.namespace(), object.name()),
                Corpus.SIZE.b(),
                Sha256.hex(object.hash()),
                ReplayableSource.of(object.bytes()));
    }

    @Test
    void newObjectsNeedNoAccountingWalk() throws Exception {
        Path root = dir.resolve("growth");
        for (int batch : new int[] {8, 16, 32}) {
            try (Workspace ws = batch == 8 ? init(root) : open(root)) {
                var store = ws.retainedStore().orElseThrow();
                long initialRows = store.usage().objects();
                long visits = store.accountingVisits();
                long start = System.nanoTime();
                for (int i = 0; i < batch; i++)
                    install(store, ws.sealer().seal(ObjectKind.DATA, new byte[] {(byte) i}));
                long elapsed = System.nanoTime() - start;
                assertEquals(visits, store.accountingVisits());
                long insertVisits = store.accountingVisits() - visits;
                long rows = store.usage().objects() - initialRows;
                assertEquals(batch, rows);
                if ("1".equals(System.getenv("SYNCR_PARENT_BENCHMARK")))
                    System.out.printf(
                            "batch=%d insertVisits=%d catalogRows=%d elapsedMs=%d%n",
                            batch, insertVisits, rows, elapsed / 1000000);
            }
        }
    }

    @Test
    void successiveOfflineVersionsAndDeletionSurviveRestartsAndRestoreExactHistory() throws Exception {
        Path root = dir.resolve("root");
        Identifier actor;
        Identifier generation;
        Map<String, String> original;
        try (Workspace ws = init(root)) {
            actor = ws.actor();
            generation = ws.retainedStore().orElseThrow().generation();
            Files.writeString(root.resolve("note.txt"), "first captured version");
            assertEquals("LOCAL_COMMITTED", capture(ws).state());
            original = exactBytes(ws);
        }
        for (String text : List.of("second observed version", "third captured version")) {
            try (Workspace ws = open(root)) {
                assertEquals(actor, ws.actor());
                assertEquals(generation, ws.retainedStore().orElseThrow().generation());
                Files.writeString(root.resolve("note.txt"), text);
                assertEquals("LOCAL_COMMITTED", capture(ws).state());
            }
        }
        try (Workspace ws = open(root)) {
            Files.delete(root.resolve("note.txt"));
            assertEquals(1, capture(ws).tombstones());
        }
        try (Workspace ws = Workspace.open(root, Corpus.PASSPHRASE.toCharArray(), Providers.discover())) {
            var history = new History(ws).list(NOTE);
            assertEquals(
                    List.of(1L, 2L, 3L, 4L),
                    history.stream().map(History.Entry::sequence).toList());
            assertEquals(Kind.TOMBSTONE, history.getLast().kind());
            List<String> content =
                    List.of("first captured version", "second observed version", "third captured version");
            for (int i = 0; i < 3; i++) {
                Path target = dir.resolve("restore-" + i);
                new History(ws).extract(NOTE, history.get(i).version().id(), target);
                assertEquals(content.get(i), Files.readString(target.resolve("note.txt")));
            }
            assertEquals(4, inventory(ws).entries().size());
            assertEquals(
                    original,
                    exactBytes(ws).entrySet().stream()
                            .filter(e -> original.containsKey(e.getKey()))
                            .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
            assertTrue(new Verifier(ws).verify().ok());
            assertEquals("NOTHING_TO_PUBLISH", capture(ws).state());
            assertTrue(ws.retainedStore().orElseThrow().usage().privateStateBytes() > 0);
        }
    }

    @TestFactory
    Stream<DynamicTest> everyLocalCrashBoundaryKeepsFrozenBytesAndTheirSequence() {
        return Stream.of(
                        "before-reserve",
                        "after-reserve",
                        "after-spool",
                        "after-ready",
                        "after-local-object-1",
                        "before-local-catalog",
                        "after-local-catalog",
                        "before-local-return")
                .map(point -> DynamicTest.dynamicTest(point, () -> {
                    Path root = dir.resolve(point);
                    Map<String, String> frozen = new TreeMap<>();
                    try (Workspace ws = init(root)) {
                        Files.writeString(root.resolve("note.txt"), "captured bytes");
                        assertThrows(
                                PublisherRecoveryTest.Killed.class,
                                () -> new Publisher(ws, p -> {
                                            if (p.equals(point)) throw new PublisherRecoveryTest.Killed(p);
                                        })
                                        .publish(Scanner.HashPolicy.ALL));
                        Spool spool = new Spool(Config.stateDirectory(ws.root()), 1, true);
                        Optional<List<Spool.Item>> bundle = spool.read();
                        if (bundle.isPresent())
                            for (Spool.Item item : bundle.get()) {
                                frozen.put(item.namespace() + "/" + item.name(), Sha256.hex(item.hash()));
                            }
                        if (point.equals("before-local-catalog"))
                            assertEquals(0, inventory(ws).entries().size());
                    }
                    Files.writeString(root.resolve("note.txt"), "changed after the crash");
                    try (Workspace ws = open(root)) {
                        Publisher.Outcome outcome = capture(ws);
                        assertEquals("LOCAL_COMMITTED", outcome.state());
                        boolean resumed = !point.equals("before-reserve") && !point.equals("after-reserve");
                        assertEquals(resumed ? 2L : 1L, outcome.seq().orElseThrow());
                        assertEquals(resumed ? 2 : 1, inventory(ws).entries().size());
                        Map<String, String> recovered = exactBytes(ws);
                        frozen.forEach(
                                (key, hash) -> assertEquals(hash, recovered.get(key), "same frozen identity: " + key));
                        var history = new History(ws).list(NOTE);
                        Path restored = dir.resolve("restore-" + point);
                        new History(ws)
                                .extract(NOTE, history.getFirst().version().id(), restored);
                        assertEquals(
                                resumed ? "captured bytes" : "changed after the crash",
                                Files.readString(restored.resolve("note.txt")));
                        assertEquals(resumed ? 2 : 1, history.size());
                        Path latest = dir.resolve("latest-" + point);
                        new History(ws)
                                .extract(NOTE, history.getLast().version().id(), latest);
                        assertEquals("changed after the crash", Files.readString(latest.resolve("note.txt")));
                    }
                }));
    }

    @Test
    void installedOrphanIsNotAdvertisedAndDifferentBytesNeverOverwrite() throws Exception {
        try (Workspace ws = init(dir.resolve("root"))) {
            RetainedStore store = ws.retainedStore().orElseThrow();
            SealedObject object = ws.sealer().seal(ObjectKind.DATA, new byte[] {1, 2, 3});
            ObjectKey key = new ObjectKey(object.namespace(), object.name());
            var ref = store.installExact(
                    key, Corpus.SIZE.b(), Sha256.hex(object.hash()), ReplayableSource.of(object.bytes()));
            assertTrue(store.presence(key).isPresent());
            assertEquals(0, inventory(ws).entries().size());
            assertThrows(StorageException.class, () -> store.openExact(ref));
            byte[] changed = object.bytes();
            changed[changed.length - 1] ^= 1;
            StorageException collision = assertThrows(
                    StorageException.class,
                    () -> store.installExact(
                            key, Corpus.SIZE.b(), Sha256.hex(Sha256.of(changed)), ReplayableSource.of(changed)));
            assertEquals(FailureKind.INTEGRITY_FAILURE, collision.kind());
            assertArrayEquals(object.bytes(), store.getBytes(key, Corpus.SIZE.b()));
            assertThrows(EngineException.class, () -> new Collector(ws).run(true));
            assertThrows(StorageException.class, () -> store.delete(key));
        }
    }

    @Test
    void physicalCollectionIsRefusedByNameAndKeepsEveryObjectAfterAcknowledgement() throws Exception {
        Path root = dir.resolve("refused-collection");
        try (Workspace ws = init(root)) {
            Files.writeString(root.resolve("note.txt"), "first version");
            capture(ws);
            Files.writeString(root.resolve("note.txt"), "second version");
            capture(ws);
            Files.delete(root.resolve("note.txt"));
            capture(ws);
            Map<String, String> retained = exactBytes(ws);
            var store = ws.retainedStore().orElseThrow();

            // Refusal states the reason. A caller that only sees an exception type cannot
            // tell "refused by design" from "failed", and would reasonably retry.
            String reason = "P2P retains all history; physical garbage collection is refused";
            EngineException collector = assertThrows(EngineException.class, () -> new Collector(ws).run(true));
            assertEquals(reason, collector.getMessage());
            StorageException direct = assertThrows(
                    StorageException.class,
                    () -> store.delete(inventory(ws).entries().getFirst().root().key()));
            assertEquals(FailureKind.UNSUPPORTED, direct.kind());
            assertTrue(direct.getMessage().contains(reason), direct.getMessage());

            // Refusal is not conditional on a peer still needing the bytes: the overwritten
            // version and the deleted file's content both survive it.
            assertEquals(retained, exactBytes(ws));
            assertEquals(3, new History(ws).list(NOTE).size());

            // A read-only collection pass is still allowed and deletes nothing.
            new Collector(ws).run(false);
            assertEquals(retained, exactBytes(ws));
        }
    }

    @TestFactory
    Stream<DynamicTest> writeFailuresKeepCommittedDataAndRetryTheSameFrozenBytes() {
        return Stream.of("before-write", "after-write", "before-directory-force", "after-install", "quota")
                .map(point -> DynamicTest.dynamicTest(point, () -> {
                    Path root = dir.resolve(point);
                    Map<String, String> initial;
                    Map<String, String> frozen = new TreeMap<>();
                    try (Workspace ws = init(root)) {
                        Files.writeString(root.resolve("note.txt"), "committed");
                        capture(ws);
                        initial = exactBytes(ws);
                        Files.writeString(root.resolve("note.txt"), "pending disk failure");
                        var store = ws.retainedStore().orElseThrow();
                        if (!point.equals("quota"))
                            store.hooks(p -> {
                                if (p.equals(point)) throw new IOException("simulated disk failure");
                            });
                        StorageException problem = assertThrows(
                                StorageException.class,
                                () -> new Publisher(ws, p -> {
                                            if (point.equals("quota") && p.equals("after-ready"))
                                                store.setByteLimit(store.usage().retainedBytes());
                                        })
                                        .publish(Scanner.HashPolicy.ALL));
                        assertEquals(FailureKind.QUOTA_EXCEEDED, problem.kind());
                        assertTrue(problem.getMessage().contains("retry"));
                        assertEquals(1, inventory(ws).entries().size());
                        for (Spool.Item item : new Spool(Config.stateDirectory(ws.root()), 2, true)
                                .read()
                                .orElseThrow()) {
                            frozen.put(item.namespace() + "/" + item.name(), Sha256.hex(item.hash()));
                        }
                    }
                    try (Workspace ws = open(root)) {
                        assertEquals("LOCAL_COMMITTED", capture(ws).state());
                        Map<String, String> recovered = exactBytes(ws);
                        initial.forEach((key, value) -> assertEquals(value, recovered.get(key)));
                        frozen.forEach((key, value) -> assertEquals(value, recovered.get(key)));
                        assertEquals(2, inventory(ws).entries().size());
                    }
                }));
    }

    @Test
    void missingFrozenOrCommittedBytesAreAnIntegrityErrorRatherThanARecapture() throws Exception {
        Path root = dir.resolve("root");
        try (Workspace ws = init(root)) {
            Files.writeString(root.resolve("note.txt"), "pending");
            assertThrows(
                    PublisherRecoveryTest.Killed.class,
                    () -> new Publisher(ws, p -> {
                                if (p.equals("after-ready")) throw new PublisherRecoveryTest.Killed(p);
                            })
                            .publish());
            Files.delete(Config.stateDirectory(ws.root()).resolve("spool/1/index"));
        }
        try (Workspace ws = open(root)) {
            assertThrows(EngineException.class, () -> capture(ws));
            assertEquals(1, ws.state().lastReserved());
            assertEquals(0, inventory(ws).entries().size());
        }
        Path other = dir.resolve("committed");
        try (Workspace ws = init(other)) {
            Files.writeString(other.resolve("note.txt"), "committed");
            capture(ws);
            RetainedStore.Ref ref = inventory(ws).entries().getFirst().root();
            Path file = Config.stateDirectory(ws.root())
                    .resolve("retained/objects")
                    .resolve(ref.key().toString());
            Files.delete(file);
            assertThrows(StorageException.class, () -> inventory(ws));
            Files.writeString(other.resolve("note.txt"), "new data");
            assertThrows(StorageException.class, () -> capture(ws));
            assertEquals(1, ws.retainedStore().orElseThrow().usage().roots(), "new intent is not locally committed");
        }
    }

    @Test
    void boundedInventorySnapshotsCheckpointsAndGenerationAreStable() throws Exception {
        Path root = dir.resolve("root");
        Identifier generation;
        try (Workspace ws = init(root)) {
            var store = ws.retainedStore().orElseThrow();
            generation = store.generation();
            for (int i = 0; i < 3; i++) {
                Files.writeString(root.resolve("note.txt"), "captured version " + i);
                capture(ws);
            }
            var page = store.inventory(generation, 0, null, 1, 1024);
            assertEquals(1, page.entries().size());
            assertEquals(3, page.through());
            assertFalse(page.done());
            new Checkpoints(ws).write();
            assertEquals(0, new Checkpoints(ws).write().orElseThrow().objects(), "nothing new to cover");
            var next = store.inventory(generation, page.next(), page.through(), 128, 65_536);
            assertEquals(2, next.entries().size());
            assertTrue(next.done());
            assertEquals(4, inventory(ws).entries().size());
            assertEquals(1, new Checkpoints(ws).available().size());
            assertThrows(IllegalArgumentException.class, () -> store.inventory(generation, 4, 3L, 1, 1024));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> store.inventory(Identifier.random(RandomSource.secure()), 0, null, 1, 1024));
            assertThrows(IllegalArgumentException.class, () -> store.inventory(generation, 0, null, 129, 1024));
            for (var entry : inventory(ws).entries()) {
                var deps = store.dependencies(entry.offset(), null, 1);
                assertEquals(1, deps.size());
                assertEquals(Corpus.SIZE.b(), store.openExact(deps.getFirst()).readAllBytes().length);
            }
            assertEquals(
                    PosixFilePermissions.fromString("rw-------"),
                    Files.getPosixFilePermissions(
                            Config.stateDirectory(ws.root()).resolve("retained/generation")));
        }
        try (Workspace ws = open(root)) {
            assertEquals(generation, ws.retainedStore().orElseThrow().generation());
            assertEquals(4, inventory(ws).entries().size());
        }
        Files.delete(Config.stateDirectory(root).resolve("retained/generation"));
        assertThrows(StorageException.class, () -> open(root));
    }

    @Test
    void shortWritesLoopAndStalledWritesFail() throws Exception {
        List<Byte> observed = new ArrayList<>();
        WritableByteChannel partial = new WritableByteChannel() {
            public int write(ByteBuffer bytes) {
                observed.add(bytes.get());
                return 1;
            }

            public boolean isOpen() {
                return true;
            }

            public void close() {}
        };
        RetainedFiles.writeFully(partial, ByteBuffer.wrap(new byte[] {1, 2, 3, 4}));
        assertEquals(List.of((byte) 1, (byte) 2, (byte) 3, (byte) 4), observed);
        WritableByteChannel stalled = new WritableByteChannel() {
            public int write(ByteBuffer bytes) {
                return 0;
            }

            public boolean isOpen() {
                return true;
            }

            public void close() {}
        };
        assertThrows(IOException.class, () -> RetainedFiles.writeFully(stalled, ByteBuffer.wrap(new byte[] {1})));
    }

    @Test
    void removingADependencyFromFrozenIndexCannotCommitAnIncompleteRoot() throws Exception {
        Path root = dir.resolve("truncated-index");
        try (Workspace ws = init(root)) {
            Files.writeString(root.resolve("note.txt"), "required content bytes");
            assertThrows(
                    PublisherRecoveryTest.Killed.class,
                    () -> new Publisher(ws, p -> {
                                if (p.equals("after-ready")) throw new PublisherRecoveryTest.Killed(p);
                            })
                            .publish());
            Path index = Config.stateDirectory(ws.root()).resolve("spool/1/index");
            List<String> lines = Files.readAllLines(index);
            assertTrue(lines.getFirst().startsWith("DATA"));
            Files.write(index, lines.subList(1, lines.size()));
        }
        try (Workspace ws = open(root)) {
            assertThrows(io.fginc.syncr.crypto.FormatException.class, () -> capture(ws));
            assertEquals(0, inventory(ws).entries().size());
            assertEquals(1, ws.state().lastReserved());
            assertEquals(
                    1, ws.state().transaction(tx -> tx.outbox().unfinished()).size());
        }
    }

    @Test
    void storageRecoveryRotatesGenerationOnlyWithAFreshActor() throws Exception {
        Path root = dir.resolve("recover-generation");
        Identifier original;
        try (Workspace ws = init(root)) {
            Files.writeString(root.resolve("note.txt"), "retained");
            capture(ws);
            new Checkpoints(ws).write();
            original = ws.retainedStore().orElseThrow().generation();
            assertThrows(
                    IllegalArgumentException.class, () -> RetainedStore.afterActorRecovery(ws.state(), Corpus.SIZE));
        }
        Path stateDir = Config.stateDirectory(root.toRealPath());
        Files.delete(stateDir.resolve("incarnation.marker"));
        try (var state = io.fginc.syncr.state.h2.StateStore.openRecovering(stateDir)) {
            var recovered = RetainedStore.afterActorRecovery(state, Corpus.SIZE);
            assertNotEquals(original, recovered.generation());
            assertEquals(
                    2,
                    recovered
                            .inventory(recovered.generation(), 0, null, 128, 65_536)
                            .entries()
                            .size());
            assertThrows(IllegalArgumentException.class, () -> recovered.inventory(original, 0, null, 1, 1024));
        }
        try (Workspace ws = open(root)) {
            Files.writeString(root.resolve("note.txt"), "new actor version");
            assertEquals(1L, capture(ws).seq().orElseThrow());
            new Checkpoints(ws).write();
            assertEquals(4, inventory(ws).entries().size());
        }
    }

    @Test
    void pendingCommittedNotificationCannotBeReplayedAsAFreshActorsPublication() throws Exception {
        Path root = dir.resolve("notification-actor-recovery");
        Identifier originalActor;
        String committedHash;
        byte[] frozenIndex;
        try (Workspace ws = init(root)) {
            originalActor = ws.actor();
            Files.writeString(root.resolve("note.txt"), "committed before actor recovery");
            assertThrows(
                    PublisherRecoveryTest.Killed.class,
                    () -> new Publisher(ws, point -> {
                                if (point.equals("after-local-catalog")) throw new PublisherRecoveryTest.Killed(point);
                            })
                            .publish());
            assertTrue(
                    inventory(ws).entries().isEmpty(), "catalog commit must stay private until its marker is forced");
            ObjectKey commitKey =
                    new ObjectKey(ObjectSealer.commitNamespace(originalActor, 1), ObjectSealer.commitName(1));
            committedHash = ws.retainedStore()
                    .orElseThrow()
                    .presence(commitKey)
                    .orElseThrow()
                    .hash();
            frozenIndex = Files.readAllBytes(Config.stateDirectory(ws.root()).resolve("spool/1/index"));
        }
        Path stateDir = Config.stateDirectory(root.toRealPath());
        Files.delete(stateDir.resolve("incarnation.marker"));
        try (var state = io.fginc.syncr.state.h2.StateStore.openRecovering(stateDir)) {
            RetainedStore.afterActorRecovery(state, Corpus.SIZE);
        }
        try (Workspace ws = open(root)) {
            assertNotEquals(originalActor, ws.actor());
            Files.writeString(root.resolve("note.txt"), "unpublished fresh actor edit");
            EngineException refused = assertThrows(EngineException.class, () -> new Publisher(ws).resume());
            assertTrue(refused.getMessage().contains("notification belongs to an earlier actor"));
            assertThrows(EngineException.class, () -> capture(ws));
            assertEquals(0, ws.state().lastReserved(), "the fresh actor has no publication or reservation");
            assertEquals(1, inventory(ws).entries().size());
            assertEquals(
                    committedHash, inventory(ws).entries().getFirst().root().hash());
            assertArrayEquals(frozenIndex, Files.readAllBytes(stateDir.resolve("spool/1/index")));
            var notification = ws.state().transaction(tx -> tx.outbox().get(1).orElseThrow());
            assertEquals(originalActor.encoded(), notification.dot().actor().value());
            assertEquals(io.fginc.syncr.state.h2.Outbox.State.LOCAL_COMMITTED, notification.state());
            assertEquals("pending-notification", notification.detail());
            var history = new History(ws).list(NOTE);
            assertEquals(1, history.size());
            Path extracted = dir.resolve("notification-retained");
            new History(ws).extract(NOTE, history.getFirst().version().id(), extracted);
            assertEquals("committed before actor recovery", Files.readString(extracted.resolve("note.txt")));
        }
    }

    @Test
    void symlinkInsideRetainedNamespaceIsRefused() throws Exception {
        try (Workspace ws = init(dir.resolve("symlink"))) {
            var object = ws.sealer().seal(ObjectKind.DATA, new byte[] {1});
            Path elsewhere = Files.createDirectories(dir.resolve("elsewhere"));
            Path objects = Config.stateDirectory(ws.root()).resolve("retained/objects/objects");
            Files.createDirectories(objects);
            Files.createSymbolicLink(objects.resolve(object.namespace().substring("objects/".length())), elsewhere);
            assertThrows(
                    StorageException.class,
                    () -> ws.retainedStore()
                            .orElseThrow()
                            .put(new ObjectKey(object.namespace(), object.name()), object.bytes()));
            try (var files = Files.list(elsewhere)) {
                assertEquals(0, files.count());
            }
        }
    }

    @Test
    void prefreezeCapacityRefusalReleasesItsReservationAndPreservesCommittedHistory() throws Exception {
        try (Workspace ws = init(dir.resolve("capacity"))) {
            Files.writeString(ws.root().resolve("note.txt"), "first");
            capture(ws);
            var store = ws.retainedStore().orElseThrow();
            store.setByteLimit(store.usage().retainedBytes());
            Files.writeString(ws.root().resolve("note.txt"), "cannot fit yet");
            assertThrows(StorageException.class, () -> capture(ws));
            assertEquals(1, inventory(ws).entries().size());
            assertFalse(Files.exists(Config.stateDirectory(ws.root()).resolve("spool/2/index")));
            store.setByteLimit(Long.MAX_VALUE);
            assertEquals(2L, capture(ws).seq().orElseThrow());
            assertEquals(2, inventory(ws).entries().size());
        }
    }

    @Test
    void rotatedMembershipAndOldHistoryRemainReadableWithoutAnyPeer() throws Exception {
        Path root = dir.resolve("rotation");
        try (Workspace ws = init(root)) {
            Files.writeString(root.resolve("note.txt"), "before rotation");
            capture(ws);
            new Checkpoints(ws).write();
            new Members(ws)
                    .retire(List.of(Identifier.random(RandomSource.secure())), "changed passphrase".toCharArray());
        }
        try (Workspace ws = Workspace.openPeer(root, "changed passphrase".toCharArray())) {
            assertEquals(2, ws.epoch());
            assertEquals(1, new Checkpoints(ws).available().size(), "the checkpoint of the former epoch");
            var store = ws.retainedStore().orElseThrow();
            var control =
                    store.presence(new ObjectKey("membership", "0000000002")).orElseThrow();
            assertEquals(Corpus.SIZE.b(), store.openExact(control).readAllBytes().length);
            Files.writeString(root.resolve("note.txt"), "after rotation");
            assertEquals("LOCAL_COMMITTED", capture(ws).state());
            var history = new History(ws).list(NOTE);
            new History(ws).extract(NOTE, history.getFirst().version().id(), dir.resolve("old-epoch"));
            assertEquals("before rotation", Files.readString(dir.resolve("old-epoch/note.txt")));
        }
    }

    @Test
    void rotationResumesExactFrozenOldEpochWorkForAnActiveActor() throws Exception {
        Path root = dir.resolve("frozen-rotation");
        String frozenRoot;
        try (Workspace ws = init(root)) {
            Files.writeString(root.resolve("note.txt"), "first");
            capture(ws);
            Files.writeString(root.resolve("note.txt"), "frozen before rotation");
            assertThrows(
                    PublisherRecoveryTest.Killed.class,
                    () -> new Publisher(ws, p -> {
                                if (p.equals("after-ready")) throw new PublisherRecoveryTest.Killed(p);
                            })
                            .publish());
            frozenRoot = Sha256.hex(new Spool(Config.stateDirectory(ws.root()), 2, true)
                    .read()
                    .orElseThrow()
                    .getLast()
                    .hash());
            new Members(ws).retire(List.of(Identifier.random(RandomSource.secure())), "new secret".toCharArray());
        }
        try (Workspace ws = Workspace.openPeer(root, "new secret".toCharArray())) {
            Files.writeString(root.resolve("note.txt"), "changed after rotation");
            assertEquals(3L, capture(ws).seq().orElseThrow());
            assertEquals(3, inventory(ws).entries().size());
            assertEquals(frozenRoot, inventory(ws).entries().get(1).root().hash());
            var history = new History(ws).list(NOTE);
            assertEquals(3, history.size());
            new History(ws).extract(NOTE, history.get(1).version().id(), dir.resolve("frozen-epoch"));
            assertEquals("frozen before rotation", Files.readString(dir.resolve("frozen-epoch/note.txt")));
        }
    }

    @Test
    void unresolvedConflictingHistorySurvivesOfflineRestart() throws Exception {
        Path root = dir.resolve("conflict");
        try (Workspace ws = init(root)) {
            Files.writeString(root.resolve("note.txt"), "local side");
            capture(ws);
            ActorKey peerKey = ActorKey.generate(RandomSource.secure());
            Identifier peer = peerKey.actor();
            byte[] content = "peer side".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var version = io.fginc.syncr.model.Operations.create(
                    new io.fginc.syncr.model.VersionId(
                            Identifier.random(RandomSource.secure()).encoded()),
                    NOTE,
                    new io.fginc.syncr.model.Dot(new io.fginc.syncr.model.ActorId(peer.encoded()), 1),
                    new io.fginc.syncr.model.Content(Sha256.hex(Sha256.of(content)), content.length),
                    io.fginc.syncr.model.Attributes.none());
            var set = new io.fginc.syncr.format.RepositoryWriter(ws.sealer(), peerKey)
                    .write(
                            ws.config().repoId(),
                            ws.epoch(),
                            peer,
                            1,
                            Optional.empty(),
                            List.of(io.fginc.syncr.format.RepositoryWriter.Entry.file(
                                    version, io.fginc.syncr.format.ByteSource.of(content))),
                            System.currentTimeMillis());
            // A trusted in-process importer fixture exercises retained received history;
            // networking/receiver validation belongs to SYN-047.
            var store = ws.retainedStore().orElseThrow();
            List<RetainedStore.Ref> refs = new ArrayList<>();
            for (var object : set.uploadOrder()) {
                refs.add(store.installExact(
                        new ObjectKey(object.namespace(), object.name()),
                        Corpus.SIZE.b(),
                        Sha256.hex(object.hash()),
                        ReplayableSource.of(object.bytes())));
            }
            ws.state().transaction(tx -> {
                store.advertise(tx, refs.getLast(), refs);
                return null;
            });
            store.acknowledge();
            new Indexer(ws).poll();
            assertEquals(
                    2,
                    new History(ws)
                            .list(NOTE).stream().filter(History.Entry::head).count());
        }
        try (Workspace ws = open(root)) {
            var history = new History(ws).list(NOTE);
            assertEquals(2, history.stream().filter(History.Entry::head).count());
            for (var entry : history) {
                Path target = dir.resolve(entry.actor());
                new History(ws).extract(NOTE, entry.version().id(), target);
                assertTrue(List.of("local side", "peer side").contains(Files.readString(target.resolve("note.txt"))));
            }
            assertEquals(2, inventory(ws).entries().size());
        }
    }

    private Map<String, String> exactBytes(Workspace ws) throws IOException {
        Map<String, String> bytes = new TreeMap<>();
        Path objects = Config.stateDirectory(ws.root()).resolve("retained/objects");
        try (var paths = Files.walk(objects)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                bytes.put(objects.relativize(path).toString(), Sha256.hex(Sha256.of(Files.readAllBytes(path))));
            }
        }
        return bytes;
    }
}
