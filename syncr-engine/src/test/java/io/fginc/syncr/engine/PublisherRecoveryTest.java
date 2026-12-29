package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.state.h2.Outbox;
import io.fginc.syncr.storage.spi.Capabilities;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * SYN-012 acceptance: every upload boundary has a recovery test. The
 * process "dies" at a named point; a fresh Publisher over the same state
 * resumes and the repository ends with exactly one intact commit.
 */
class PublisherRecoveryTest {

    @TempDir
    Path dir;

    static final class Killed extends RuntimeException {
        Killed(String point) {
            super("killed at " + point);
        }
    }

    private static Publisher.Hooks killAt(String point) {
        return p -> {
            if (p.equals(point)) {
                throw new Killed(point);
            }
        };
    }

    @TestFactory
    Stream<DynamicTest> everyCrashPointRecoversToOneIntactCommit() {
        List<String> points = List.of(
                "before-reserve",
                "after-write",
                "after-reserve",
                "after-spool",
                "after-ready",
                "after-object-1",
                "after-object-3",
                "after-verified",
                "after-root-put");
        return points.stream()
                .map(point -> DynamicTest.dynamicTest(point, () -> {
                    Path root = dir.resolve("root-" + point);
                    Path location = dir.resolve("provider-" + point);
                    Corpus.write(root);
                    try (Workspace ws = Corpus.init(root, location)) {
                        try {
                            new Publisher(ws, killAt(point)).publish();
                            throw new AssertionError("the hook did not fire at " + point);
                        } catch (Killed expected) {
                            // the process is gone; state and spool are whatever was durable
                        }
                    }
                    try (Workspace ws = Corpus.open(root)) {
                        Publisher.Outcome outcome = new Publisher(ws).publish();
                        assertTrue(
                                outcome.published() || "NOTHING_TO_PUBLISH".equals(outcome.state()),
                                point + ": " + outcome);
                        List<Outbox.Job> unfinished =
                                ws.state().transaction(tx -> tx.outbox().unfinished());
                        assertTrue(unfinished.isEmpty(), point + ": " + unfinished);
                        Indexer.Index index = new Indexer(ws).index();
                        assertEquals(1, index.commits().size(), point + ": exactly one commit");
                        assertTrue(new Verifier(ws).verify().ok());
                        Path restored = dir.resolve("restored-" + point);
                        new Restorer(ws).restore(restored);
                        assertEquals(Corpus.snapshot(root, false), Corpus.snapshot(restored, true));
                        assertTrue(
                                Files.notExists(Config.stateDirectory(root)
                                                .resolve("spool")
                                                .resolve("1"))
                                        || Files.list(Config.stateDirectory(root)
                                                        .resolve("spool")
                                                        .resolve("1"))
                                                .findAny()
                                                .isEmpty(),
                                "spool released after publication");
                    }
                }));
    }

    /**
     * One relaunch is enough: the sync that finishes an interrupted upload also publishes what was
     * edited since, and reports itself complete.
     */
    @TestFactory
    Stream<DynamicTest> theSyncAfterAKilledUploadIsComplete() {
        return Stream.of("after-reserve", "after-ready", "after-object-1", "after-verified", "after-root-put")
                .map(point -> DynamicTest.dynamicTest(point, () -> {
                    Path root = Files.createDirectories(dir.resolve("relaunch-" + point));
                    Files.write(root.resolve("big.bin"), Corpus.bytes(4, 3 * Corpus.SIZE.payloadCapacity()));
                    try (Workspace ws = Corpus.init(root, dir.resolve("relaunch-store-" + point))) {
                        assertThrows(Killed.class, () -> new Publisher(ws, killAt(point)).publish());
                    }
                    Files.writeString(root.resolve("since.txt"), "edited before the relaunch");
                    try (Workspace ws = Corpus.open(root)) {
                        SyncResult result = ManualSync.run(ws, dir).result();
                        assertTrue(result.complete(), point + ": " + result.detail());
                        Path restored = dir.resolve("relaunch-restored-" + point);
                        new Restorer(ws).restore(restored);
                        assertEquals(Corpus.snapshot(root, false), Corpus.snapshot(restored, true), point);
                    }
                }));
    }

    @TestFactory
    Stream<DynamicTest> aPublicationKilledBeforeItsObjectsAreFrozenLeavesNoMissingSequence() {
        return Stream.of("after-reserve", "after-write")
                .map(point -> DynamicTest.dynamicTest(point, () -> {
                    Path root = Files.createDirectories(dir.resolve("sequence-" + point));
                    Files.writeString(root.resolve("notes.txt"), "1");
                    try (Workspace ws = Corpus.init(root, dir.resolve("sequence-store-" + point))) {
                        assertEquals(
                                Optional.of(1L), new Publisher(ws).publish().seq());
                        Files.writeString(root.resolve("notes.txt"), "second");
                        assertThrows(Killed.class, () -> new Publisher(ws, killAt(point)).publish());
                    }
                    try (Workspace ws = Corpus.open(root)) {
                        assertEquals(2, ws.state().lastReserved());
                        // Covers what is published and not the number that the interrupted publication holds.
                        assertEquals(
                                1, new Checkpoints(ws).write().orElseThrow().lastSeq());
                        assertEquals(
                                Optional.of(2L), new Publisher(ws).publish().seq());
                        assertEquals(
                                2, new Checkpoints(ws).write().orElseThrow().lastSeq());
                        assertEquals(
                                List.of(1L, 2L),
                                new Indexer(ws)
                                        .index().commits().stream()
                                                .map(Indexer.IndexedCommit::seq)
                                                .toList());
                        assertTrue(new Verifier(ws).verify().ok());
                    }
                }));
    }

    @TestFactory
    Stream<DynamicTest> ambiguousAndLostUploadsAreRetriedWithIdenticalBytes() {
        return Stream.of("unknown-after-store", "lost-then-ok")
                .map(mode -> DynamicTest.dynamicTest(mode, () -> {
                    Path root = dir.resolve("root-" + mode);
                    Path location = dir.resolve("provider-" + mode);
                    Corpus.write(root);
                    try (Workspace ws = Corpus.init(root, location)) {
                        Flaky flaky = new Flaky(ws.provider(), mode);
                        Workspace wrapped = new WorkspaceWithProvider(ws, flaky).workspace();
                        Publisher.Outcome first = new Publisher(wrapped).publish();
                        if (mode.equals("lost-then-ok")) {
                            assertEquals("UPLOADING", first.state(), "a lost put leaves the job resumable");
                            Publisher.Outcome second = new Publisher(wrapped).publish();
                            assertTrue(second.published(), second.toString());
                        } else {
                            assertTrue(first.published(), first.toString());
                        }
                        assertTrue(flaky.putsSeen >= 2);
                        assertTrue(new Verifier(ws).verify().ok());
                        assertEquals(1, new Indexer(ws).index().commits().size());
                    }
                }));
    }

    @Test
    void failureDuringAParentReadLeavesTheEntireEditFrozenForOfflineRetry() throws IOException {
        Path root = Files.createDirectory(dir.resolve("root"));
        byte[] bytes = Corpus.bytes(15, 3 * Corpus.SIZE.payloadCapacity());
        Path file = root.resolve("large.bin");
        try (Workspace ws = Corpus.init(root, dir.resolve("store"))) {
            Files.write(file, bytes);
            assertTrue(new Publisher(ws).publish().published());
            bytes[bytes.length / 2] ^= 1;
            Files.write(file, bytes);
            Flaky flaky = new Flaky(ws.provider(), "parent-outage");
            Workspace wrapped = new WorkspaceWithProvider(ws, flaky).workspace();
            StorageException failure = assertThrows(
                    StorageException.class,
                    () -> new Publisher(wrapped).publish(io.fginc.syncr.filesystem.Scanner.HashPolicy.ALL));
            assertEquals(FailureKind.RETRYABLE_TRANSPORT, failure.kind());
            assertEquals(1, flaky.failedParentReads);
            assertEquals(0, flaky.putsSeen);
            assertEquals(
                    Outbox.State.READY,
                    ws.state()
                            .transaction(
                                    tx -> tx.outbox().unfinished().getFirst().state()));
        }
        Files.delete(file);
        try (Workspace ws = Corpus.open(root)) {
            assertTrue(new Publisher(ws).resume().orElseThrow().published());
            Path restored = dir.resolve("restored");
            new Restorer(ws).restore(restored);
            assertArrayEquals(bytes, Files.readAllBytes(restored.resolve("large.bin")));
        }
    }

    /** Wraps the workspace's provider with fault behaviour for one test. */
    private static final class WorkspaceWithProvider {
        private final Workspace ws;

        WorkspaceWithProvider(Workspace ws, StorageProvider provider) {
            this.ws = ws;
            try {
                var field = Workspace.class.getDeclaredField("provider");
                field.setAccessible(true);
                field.set(ws, provider);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        Workspace workspace() {
            return ws;
        }
    }

    /** Reports UNKNOWN after storing, or loses the first put entirely. */
    private static final class Flaky implements StorageProvider {
        private final StorageProvider delegate;
        private final String mode;
        int putsSeen;
        int failedParentReads;

        Flaky(StorageProvider delegate, String mode) {
            this.delegate = delegate;
            this.mode = mode;
        }

        @Override
        public Capabilities capabilities() {
            return delegate.capabilities();
        }

        @Override
        public ListPage list(String namespace, Optional<String> pageToken) {
            return delegate.list(namespace, pageToken);
        }

        @Override
        public long get(ObjectKey key, OutputStream destination, long maxLength) {
            if (mode.equals("parent-outage") && key.namespace().startsWith("objects/")) {
                failedParentReads++;
                throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "offline");
            }
            return delegate.get(key, destination, maxLength);
        }

        @Override
        public PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
            putsSeen++;
            if (mode.equals("lost-then-ok") && putsSeen == 1) {
                return PutOutcome.UNKNOWN; // nothing stored: the readback finds nothing and the job waits
            }
            PutOutcome outcome = delegate.put(key, source, length);
            return mode.equals("unknown-after-store") ? PutOutcome.UNKNOWN : outcome;
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    @SuppressWarnings("unused")
    private static void unused() throws IOException {}
}
