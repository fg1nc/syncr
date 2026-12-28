package io.fginc.syncr.engine;

import static io.fginc.syncr.engine.BulkReview.Direction.INCOMING;
import static io.fginc.syncr.engine.BulkReview.Direction.OUTGOING;
import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BulkReviewTest {
    @TempDir
    Path dir;

    private static void populate(Path root, int count) throws IOException {
        for (int i = 0; i < count; i++) Files.writeString(root.resolve(i + ".txt"), "data " + i);
    }

    private static void remove(Path root, int from, int to) throws IOException {
        for (int i = from; i < to; i++) Files.delete(root.resolve(i + ".txt"));
    }

    private static BulkReview.Hold held(Workspace ws) throws IOException {
        var pending = ws.bulkReview().pending();
        assertEquals(1, pending.size());
        return pending.getFirst();
    }

    @Test
    void deletionAndRemoteApplicationNeedIndependentReviewedBatches() throws Exception {
        Path a = Files.createDirectory(dir.resolve("a"));
        Path b = Files.createDirectory(dir.resolve("b"));
        Path backend = dir.resolve("backend");
        populate(a, 30);
        try (Workspace first = Corpus.init(a, backend)) {
            assertTrue(new Publisher(first).publish().published());
            try (Workspace second = Workspace.connect(
                    b,
                    "filesystem",
                    Map.of("root", backend.toString()),
                    first.config().repoId(),
                    Corpus.PASSPHRASE.toCharArray(),
                    Providers.discover())) {
                new Indexer(second).poll();
                assertEquals(30, new Applier(second).apply().applied());
            }
            remove(a, 0, 20);
            var outcome = new Publisher(first).publish();
            assertEquals("HELD_FOR_REVIEW", outcome.state());
            assertEquals(1, outcome.changes().size());
            assertTrue(new Publisher(first).publish().changes().isEmpty());
            assertEquals(1, first.state().lastReserved());
            var original = held(first);
            assertEquals(20, original.paths().size());
            first.bulkReview().decide(OUTGOING, original.id(), false);
        }
        try (Workspace first = Corpus.open(a)) {
            var old = held(first);
            assertFalse(old.approved());
            first.bulkReview().decide(OUTGOING, old.id(), true);
            var racing = new Publisher(first, point -> {
                if (point.equals("after-scan")) {
                    try {
                        Files.writeString(a.resolve("0.txt"), "restored during capture");
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
            });
            assertEquals("HELD_FOR_REVIEW", racing.publish().state());
            assertFalse(held(first).approved());
            Files.delete(a.resolve("0.txt"));
            first.bulkReview().decide(OUTGOING, old.id(), true);
            Files.writeString(a.resolve("25.txt"), "a concurrent change");
            assertEquals("HELD_FOR_REVIEW", new Publisher(first).publish().state());
            assertThrows(
                    IllegalArgumentException.class, () -> first.bulkReview().decide(OUTGOING, old.id(), true));
            first.bulkReview().decide(OUTGOING, held(first).id(), true);
        }
        try (Workspace first = Corpus.open(a);
                Workspace second = Corpus.open(b)) {
            assertEquals(20, new Publisher(first).publish().tombstones());
            assertTrue(first.bulkReview().pending().isEmpty());
            new Indexer(second).poll();
            var blocked = new Applier(second).apply();
            assertEquals(21, blocked.deferredPaths());
            assertEquals(0, blocked.deleted());
            assertEquals("data 0", Files.readString(b.resolve("0.txt")));
            assertEquals("data 25", Files.readString(b.resolve("25.txt")));
            assertTrue(new Applier(second).apply().changes().isEmpty());
            second.bulkReview().decide(INCOMING, held(second).id(), true);
            Files.writeString(b.resolve("0.txt"), "new local bytes");
            assertEquals(19, new Applier(second).apply().deleted());
            assertEquals("new local bytes", Files.readString(b.resolve("0.txt")));
            assertEquals("a concurrent change", Files.readString(b.resolve("25.txt")));
        }
    }

    @Test
    void rollingWindowPersistsAndExpiresAcrossReopens() throws IOException {
        Path root = Files.createDirectory(dir.resolve("root"));
        populate(root, 60);
        var clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        try (var ws = Corpus.init(root, dir.resolve("store"))) {
            ws.bulkReview().clock = clock;
            new Publisher(ws).publish();
            remove(root, 0, 10);
            assertEquals(10, new Publisher(ws).publish().tombstones());
        }
        try (var ws = Corpus.open(root)) {
            ws.bulkReview().clock = Clock.offset(clock, java.time.Duration.ofSeconds(61));
            remove(root, 10, 20);
            assertEquals(10, new Publisher(ws).publish().tombstones());
        }
        try (var ws = Corpus.open(root)) {
            ws.bulkReview().clock = Clock.offset(clock, java.time.Duration.ofSeconds(75));
            remove(root, 20, 30);
            assertEquals("HELD_FOR_REVIEW", new Publisher(ws).publish().state());
            assertEquals(10, held(ws).paths().size());
            ws.bulkReview().decide(OUTGOING, held(ws).id(), true);
            var interrupted = new Publisher(ws, point -> {
                if (point.equals("before-reserve")) throw new IllegalStateException("simulated stop");
            });
            assertThrows(IllegalStateException.class, interrupted::publish);
        }
        try (var ws = Corpus.open(root)) {
            assertFalse(held(ws).approved());
            assertEquals("HELD_FOR_REVIEW", new Publisher(ws).publish().state());
            ws.bulkReview().decide(OUTGOING, held(ws).id(), true);
            assertEquals(10, new Publisher(ws).publish().tombstones());
        }
    }

    @Test
    void absoluteLimitAppliesEvenForASmallFractionOfALargeTree() throws Exception {
        Path root = Files.createDirectory(dir.resolve("root"));
        try (var ws = Corpus.init(root, dir.resolve("store"))) {
            var batch = new BulkReview.Batch();
            batch.population = 10000;
            for (int i = 0; i < 99; i++) batch.risky.add("old-" + i);
            assertTrue(ws.bulkReview().assess(OUTGOING, batch, false).isEmpty());
            batch.risky.add("last");
            assertTrue(ws.bulkReview().assess(OUTGOING, batch, false).isPresent());
            assertTrue(held(ws).reason().contains("100 distinct paths"));
        }
    }

    @Test
    void hybridRenameCannotEnterEitherRouteBeforeApproval() throws Exception {
        Assumptions.assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path root = Files.createDirectory(dir.resolve("hybrid"));
        Workspace.initPeer(root, Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE).close();
        try (var ws = Workspace.attachBackend(
                root,
                "filesystem",
                Map.of("root", dir.resolve("backend").toString()),
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover(),
                Credentials.none())) {
            populate(root, 20);
            new Publisher(ws).publish();
            assertTrue(new BackendDelivery(ws).deliverAll().complete());
            long height = ws.retainedStore().orElseThrow().catalogHeight();
            for (int i = 0; i < 20; i++) Files.move(root.resolve(i + ".txt"), root.resolve(i + ".txt.locked"));
            assertEquals("HELD_FOR_REVIEW", new Publisher(ws).publish().state());
            assertTrue(held(ws).reason().contains("extension"));
            assertEquals(40, held(ws).paths().size());
            assertEquals(height, ws.retainedStore().orElseThrow().catalogHeight());
            assertTrue(new BackendDelivery(ws).deliverAll().complete());
            ws.bulkReview().decide(OUTGOING, held(ws).id(), true);
            assertEquals("LOCAL_COMMITTED", new Publisher(ws).publish().state());
            assertTrue(new BackendDelivery(ws).deliverAll().complete());

            long approvedHeight = ws.retainedStore().orElseThrow().catalogHeight();
            Path third = Files.createDirectory(dir.resolve("third"));
            try (var remote = Workspace.connect(
                    third,
                    "filesystem",
                    Map.of("root", dir.resolve("backend").toString()),
                    ws.config().repoId(),
                    Corpus.PASSPHRASE.toCharArray(),
                    Providers.discover())) {
                new Indexer(remote).poll();
                assertEquals(20, new Applier(remote).apply().applied());
                for (int i = 0; i < 20; i++) Files.delete(third.resolve(i + ".txt.locked"));
                assertEquals("HELD_FOR_REVIEW", new Publisher(remote).publish().state());
                remote.bulkReview().decide(OUTGOING, held(remote).id(), true);
                assertEquals(20, new Publisher(remote).publish().tombstones());
            }
            new Indexer(ws).poll();
            assertEquals(0, new Applier(ws).apply().deleted());
            assertTrue(ws.bulkReview().forwardingBlocked());
            assertEquals(approvedHeight, ws.retainedStore().orElseThrow().catalogHeight());
            ws.bulkReview().decide(INCOMING, held(ws).id(), true);
            assertEquals(20, new Applier(ws).apply().deleted());
            new Indexer(ws).poll();
            assertTrue(ws.retainedStore().orElseThrow().catalogHeight() > approvedHeight);
        }
    }

    @Test
    void buildImportEditsAndLegitimateBulkChanges() throws Exception {
        Path root = Files.createDirectory(dir.resolve("root"));
        try (Workspace ws = Corpus.init(root, dir.resolve("store"))) {
            populate(root, 60);
            assertEquals(60, new Publisher(ws).publish().files());
            Files.writeString(root.resolve(".syncrignore"), "build/\n");
            populate(Files.createDirectory(root.resolve("build")), 100);
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
            for (int i = 0; i < 5; i++) Files.writeString(root.resolve(i + ".txt"), "small edit " + i);
            assertEquals(5, new Publisher(ws).publish().files());
            for (int i = 0; i < 30; i++) Files.writeString(root.resolve(i + ".txt"), "bulk rewrite number " + i);
            assertEquals("HELD_FOR_REVIEW", new Publisher(ws).publish().state());
            assertTrue(held(ws).reason().contains("rapid rewrites"));
            ws.bulkReview().decide(OUTGOING, held(ws).id(), true);
            assertEquals(30, new Publisher(ws).publish().files());
            for (int i = 0; i < 30; i++) Files.move(root.resolve(i + ".txt"), root.resolve("renamed-" + i + ".txt"));
            assertEquals("HELD_FOR_REVIEW", new Publisher(ws).publish().state());
            assertTrue(held(ws).reason().contains("mass renames"));
        }
    }
}
