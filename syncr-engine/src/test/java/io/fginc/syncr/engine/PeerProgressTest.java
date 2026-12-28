package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.filesystem.IgnoreRules;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.format.ObjectSealer;
import io.fginc.syncr.storage.spi.ObjectKey;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PeerProgressTest {
    private static final String DEVICE = "11".repeat(32);
    private static final String GENERATION = "22".repeat(16);
    private static final Identifier GENERATION_ID =
            new Identifier(HexFormat.of().parseHex(GENERATION));

    @TempDir
    Path dir;

    @BeforeEach
    void supportedFilesystem() {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
    }

    private Workspace init() {
        return Workspace.initPeer(dir.resolve("root"), Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE);
    }

    private Workspace reopen() {
        return Workspace.openPeer(dir.resolve("root"), Corpus.PASSPHRASE.toCharArray());
    }

    private RetainedStore.Ref ref(Workspace ws, long sequence, String hash) {
        return new RetainedStore.Ref(
                new ObjectKey(ObjectSealer.commitNamespace(ws.actor(), sequence), ObjectSealer.commitName(sequence)),
                Corpus.SIZE.b(),
                hash.repeat(64));
    }

    private long queued(Workspace ws) {
        return ws.state().transaction(tx -> {
            try (var p = tx.connection().prepareStatement("SELECT COUNT(*) FROM peer_history_root");
                    var rs = p.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    @Test
    void discoveryCursorAndRootsAreAtomicAndSurviveGenerationChange() {
        try (Workspace ws = init()) {
            var progress = new PeerProgress(ws);
            var first = ref(ws, 1, "a");
            var second = ref(ws, 3, "b");
            progress.discover(
                    DEVICE,
                    GENERATION,
                    new RetainedStore.Page(GENERATION_ID, 7, List.of(new RetainedStore.Entry(2, first)), 2, false));
            assertEquals(new PeerProgress.Cursor(2, 7L), progress.cursor(DEVICE, GENERATION));
            assertEquals(1, queued(ws));
            // Discovery of second followed by a conflicting immutable first root must roll back together.
            var collision = ref(ws, 1, "c");
            assertThrows(
                    RuntimeException.class,
                    () -> progress.discover(
                            DEVICE,
                            GENERATION,
                            new RetainedStore.Page(
                                    GENERATION_ID,
                                    7,
                                    List.of(new RetainedStore.Entry(3, second), new RetainedStore.Entry(7, collision)),
                                    7,
                                    true)));
            assertEquals(new PeerProgress.Cursor(2, 7L), progress.cursor(DEVICE, GENERATION));
            assertEquals(1, queued(ws));
            progress.discover(
                    DEVICE,
                    GENERATION,
                    new RetainedStore.Page(GENERATION_ID, 7, List.of(new RetainedStore.Entry(7, second)), 7, true));
            assertEquals(new PeerProgress.Cursor(7, null), progress.cursor(DEVICE, GENERATION));
        }
        try (Workspace ws = reopen()) {
            var progress = new PeerProgress(ws);
            assertEquals(new PeerProgress.Cursor(7, null), progress.cursor(DEVICE, GENERATION));
            assertEquals(2, queued(ws));
            String newGeneration = "33".repeat(16);
            assertEquals(new PeerProgress.Cursor(0, null), progress.cursor(DEVICE, newGeneration));
            progress.reset(DEVICE, GENERATION);
            assertEquals(new PeerProgress.Cursor(0, null), progress.cursor(DEVICE, GENERATION));
            assertEquals(2, queued(ws));
        }
    }

    @Test
    void malformedPageNeverAdvancesCursorOrErasesPendingWork() {
        try (Workspace ws = init()) {
            var progress = new PeerProgress(ws);
            var root = ref(ws, 1, "a");
            assertThrows(
                    IllegalArgumentException.class,
                    () -> progress.discover(
                            DEVICE,
                            GENERATION,
                            new RetainedStore.Page(
                                    GENERATION_ID, 2, List.of(new RetainedStore.Entry(2, root)), 1, false)));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> progress.discover(
                            DEVICE,
                            GENERATION,
                            new RetainedStore.Page(
                                    GENERATION_ID,
                                    2,
                                    List.of(new RetainedStore.Entry(2, root), new RetainedStore.Entry(1, root)),
                                    2,
                                    true)));
            assertEquals(new PeerProgress.Cursor(0, null), progress.cursor(DEVICE, GENERATION));
            assertEquals(0, queued(ws));
        }
    }

    @Test
    void receiptsAndFairPollingCursorRemainScopedToExactEpochGenerationAndCiphertext() {
        RetainedStore.Ref root;
        var applied = new PeerProgress.Application("cc".repeat(32), "APPLIED", 0);
        try (Workspace ws = init()) {
            var progress = new PeerProgress(ws);
            root = ref(ws, 3, "a");
            var receipt = new PeerProgress.Receipt(root, "INDEXED", true, true, applied, null);
            progress.receipts(DEVICE, GENERATION, 1, List.of(receipt), 9);
            progress.receipts(DEVICE, GENERATION, 1, List.of(receipt), 9);
            assertEquals(receipt, progress.receipt(DEVICE, GENERATION, 1, root).orElseThrow());
            assertEquals(9, progress.statusCursor(DEVICE, GENERATION, 1));
            assertTrue(progress.receipt(DEVICE, GENERATION, 2, root).isEmpty());
            assertTrue(progress.receipt(DEVICE, "33".repeat(16), 1, root).isEmpty());
            assertTrue(progress.receipt(DEVICE, GENERATION, 1, ref(ws, 3, "b")).isEmpty());
            assertEquals(0, progress.statusCursor(DEVICE, GENERATION, 2));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> progress.receipts(DEVICE, GENERATION, 1, List.of(receipt, receipt), 11));
            assertEquals(9, progress.statusCursor(DEVICE, GENERATION, 1));
        }
        try (Workspace ws = reopen()) {
            var progress = new PeerProgress(ws);
            assertEquals(
                    applied,
                    progress.receipt(DEVICE, GENERATION, 1, root).orElseThrow().application());
            assertEquals(9, progress.statusCursor(DEVICE, GENERATION, 1));
            // A current STATUS can retract APPLIED without changing the opaque token's meaning.
            var pending = new PeerProgress.Application("dd".repeat(32), "APPLICATION_PENDING", 2);
            progress.receipts(
                    DEVICE,
                    GENERATION,
                    1,
                    List.of(new PeerProgress.Receipt(root, "INDEXED", true, true, pending, null)),
                    0);
            assertEquals(
                    pending,
                    progress.receipt(DEVICE, GENERATION, 1, root).orElseThrow().application());
            assertEquals(0, progress.statusCursor(DEVICE, GENERATION, 1));
        }
    }

    @Test
    void localObservationInvalidatesAppliedBeforeCaptureAndRestartRequiresRepair() throws Exception {
        String appliedToken;
        try (Workspace ws = init()) {
            var progress = new PeerProgress(ws);
            progress.reconcile();
            assertEquals("APPLIED", progress.application().state());
            appliedToken = progress.application().projectionToken();
            Files.writeString(ws.root().resolve("note.txt"), "captured later");
            assertThrows(
                    InterruptedCapture.class,
                    () -> new Publisher(ws, point -> {
                                if (point.equals("after-scan")) throw new InterruptedCapture();
                            })
                            .publish(Scanner.HashPolicy.ALL));
            assertEquals(0, ws.state().lastReserved());
            assertEquals("APPLICATION_PENDING", progress.application().state());
            assertNotEquals(appliedToken, progress.application().projectionToken());
            new Publisher(ws).publish(Scanner.HashPolicy.ALL);
            new Applier(ws).apply();
            assertEquals("APPLIED", progress.application().state());
            appliedToken = progress.application().projectionToken();
        }
        try (Workspace ws = reopen()) {
            var progress = new PeerProgress(ws);
            assertEquals("APPLICATION_PENDING", progress.application().state());
            assertNotEquals(appliedToken, progress.application().projectionToken());
            progress.reconcile();
            assertEquals("APPLIED", progress.application().state());
        }
    }

    @Test
    void repeatedUnchangedScansDoNotHideLaterDeletion() throws Exception {
        try (Workspace ws = init()) {
            Files.writeString(ws.root().resolve("note.txt"), "persisted");
            new Publisher(ws).publish(Scanner.HashPolicy.ALL);
            var progress = new PeerProgress(ws);
            progress.reconcile();
            String token = progress.application().projectionToken();
            progress.observe(
                    Scanner.fresh(ws.root(), IgnoreRules.load(ws.root())).scan());
            progress.observe(
                    Scanner.fresh(ws.root(), IgnoreRules.load(ws.root())).scan());
            assertEquals(token, progress.application().projectionToken());
            Files.delete(ws.root().resolve("note.txt"));
            progress.observe(
                    Scanner.fresh(ws.root(), IgnoreRules.load(ws.root())).scan());
            assertNotEquals(token, progress.application().projectionToken());
            assertEquals("APPLICATION_PENDING", progress.application().state());
            progress.reconcile();
            assertEquals(1, progress.application().pendingPaths());
        }
    }

    @Test
    void alreadyAbsentIncomingTombstoneNeedsNoFilesystemJournalToBeApplied() throws Exception {
        try (Workspace ws = init()) {
            Files.writeString(ws.root().resolve("note.txt"), "historical bytes");
            new Publisher(ws).publish(Scanner.HashPolicy.ALL);
            Files.delete(ws.root().resolve("note.txt"));
            assertEquals(1, new Publisher(ws).publish(Scanner.HashPolicy.ALL).tombstones());
            assertTrue(new Indexer(ws).snapshot().presented().isEmpty());
            // Incoming indexing saves versions before the fresh joiner has any materialization row.
            ws.state().transaction(tx -> {
                try (var p =
                        tx.connection().prepareStatement("DELETE FROM local_materialization WHERE path='note.txt'")) {
                    p.executeUpdate();
                }
                PeerProgress.invalidate(tx);
                return null;
            });
            new Applier(ws).apply();
            var application = new PeerProgress(ws).application();
            assertEquals("APPLIED", application.state(), application.toString());
            assertEquals(0, application.pendingPaths());
        }
    }

    private long scans(Workspace ws) {
        return ws.state().transaction(tx -> {
            try (var statement = tx.connection().createStatement();
                    var rs = statement.executeQuery("SELECT scan_generation FROM peer_projection WHERE singleton=1")) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    @Test
    void idleLinksShareOneRepairUntilInvalidationOrDeadline() throws Exception {
        try (Workspace ws = init()) {
            var file = Files.writeString(ws.root().resolve("note.txt"), "published");
            new Publisher(ws).publish();
            var first = new PeerReplicator(ws);
            var second = new PeerReplicator(ws);
            var time = new java.util.concurrent.atomic.AtomicLong();
            ws.peerVerification.clock = time::get;
            first.apply();
            long initial = scans(ws);
            assertTrue(ws.state().reader().idlePeerRevision() >= 0);
            first.apply();
            second.apply();
            assertEquals(initial, scans(ws));
            PeerProgress.invalidate(ws);
            second.apply();
            assertEquals(initial + 1, scans(ws));
            Files.writeString(file, "unobserved edit");
            time.set(Duration.ofMinutes(1).toNanos());
            first.apply();
            assertEquals(initial + 2, scans(ws));
            assertEquals(
                    "APPLICATION_PENDING", new PeerProgress(ws).application().state());
            assertEquals("unobserved edit", Files.readString(file));
            assertTrue(new Publisher(ws).publish().published());
            second.apply();
            assertEquals("APPLIED", new PeerProgress(ws).application().state());
        }
    }

    @Test
    void pausedWatcherInvalidatesAppliedBeforeAnyPublication() throws Exception {
        try (Workspace ws = init()) {
            Files.writeString(ws.root().resolve("note.txt"), "captured baseline");
            new Publisher(ws).publish(Scanner.HashPolicy.ALL);
            var progress = new PeerProgress(ws);
            progress.reconcile();
            String token = progress.application().projectionToken();
            var settings = new LocalSync.Settings(
                    Duration.ofMillis(100),
                    Duration.ofSeconds(5),
                    Duration.ofHours(1),
                    Duration.ofHours(1),
                    Duration.ofHours(1));
            try (LocalSync local = LocalSync.start(ws, settings, LocalSync.Listener.NONE)) {
                long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                while (local.status().lastScan().equals(Instant.EPOCH) && System.nanoTime() < deadline)
                    Thread.sleep(20);
                assertNotEquals(Instant.EPOCH, local.status().lastScan());
                local.pause();
                assertEquals("APPLIED", progress.application().state());
                Files.writeString(ws.root().resolve("note.txt"), "unrecorded local change");
                while (progress.application().state().equals("APPLIED") && System.nanoTime() < deadline)
                    Thread.sleep(20);
                assertEquals("APPLICATION_PENDING", progress.application().state());
                assertNotEquals(token, progress.application().projectionToken());
                assertEquals(1, ws.state().lastReserved(), "the paused capture must not reserve a new author sequence");
                assertEquals(
                        "unrecorded local change", Files.readString(ws.root().resolve("note.txt")));
            }
        }
    }

    @Test
    void baselineGateSurvivesRestartAndCannotSpendAuthorSequences() throws Exception {
        try (Workspace ws = init()) {
            new PeerProgress(ws).requireBaseline();
            Files.writeString(ws.root().resolve("unrelated.txt"), "keep until baseline is known");
            assertEquals("PEER_BASELINE_PENDING", new Publisher(ws).publish().state());
            assertEquals(0, ws.state().lastReserved());
        }
        try (Workspace ws = reopen()) {
            var progress = new PeerProgress(ws);
            assertFalse(progress.baselineReady());
            assertEquals("PEER_BASELINE_PENDING", new Publisher(ws).publish().state());
            progress.acceptBaseline();
            assertEquals("LOCAL_COMMITTED", new Publisher(ws).publish().state());
        }
    }

    private static final class InterruptedCapture extends RuntimeException {}
}
