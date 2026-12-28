package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.storage.spi.ListPage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RepositoryCapacityTest {
    @Test
    void samplesTrackGrowthAndQuotaWithoutInventingMissingDates(@TempDir Path temp) throws Exception {
        Path file = temp.resolve("sample");
        var today = java.time.LocalDate.of(2026, 1, 1);
        var first = CapacityReport.sample(file, today, "backend", 100L, null, 200L);
        assertNull(first.overhead());
        assertNull(first.available());
        assertNull(first.daysLeft());
        assertNull(first.week());
        assertFalse(first.warning());
        var next = CapacityReport.sample(file, today.plusDays(7), "backend", 170L, 1000L, 50L);
        assertEquals(70L, next.week());
        assertEquals(100L, next.daysLeft());
        assertNull(next.month());
        assertFalse(next.warning());
        assertFalse(CapacityReport.sample(file, today.plusDays(23), "backend", 390L, 1000L, 50L)
                .warning());
        var last = CapacityReport.sample(file, today.plusDays(30), "backend", 400L, 40L, 50L);
        assertTrue(last.warning());
        assertEquals(300L, last.month());
        assertEquals(10L, last.week());
        assertEquals(4L, last.daysLeft());
        assertEquals(350L, last.overhead());
        var flat = CapacityReport.sample(file, today.plusDays(30), "backend", 100L, 60L, 50L);
        assertNull(flat.daysLeft());
        assertFalse(flat.warning());
        assertEquals(4, Files.readAllLines(file).size());
    }

    @Test
    void oneSmallCommitAddsThreeObjectsAcrossWireSizes(@TempDir Path temp) throws Exception {
        for (int size : new int[] {256 << 10, 1 << 20, 4 << 20}) {
            Path root = Files.createDirectory(temp.resolve("root" + size));
            Path backend = Files.createDirectory(temp.resolve("backend" + size));
            try (var ws = Workspace.init(
                    root,
                    "filesystem",
                    java.util.Map.of("root", backend.toString()),
                    Corpus.PASSPHRASE.toCharArray(),
                    new io.fginc.syncr.crypto.WireSize(size),
                    io.fginc.syncr.storage.spi.Providers.discover())) {
                Files.writeString(root.resolve("one"), "one");
                Files.writeString(root.resolve("two"), "two");
                assertTrue(new Publisher(ws).publish().published());
                var initial = CapacityReport.measure(ws);
                assertEquals(6, initial.logical());
                assertEquals(size, initial.current());
                Files.writeString(root.resolve("one"), "changed");
                assertTrue(new Publisher(ws).publish().published());
                var changed = CapacityReport.measure(ws);
                assertEquals(
                        CapacityReport.smallCommitBytes(size, 1),
                        changed.destinations().getFirst().used()
                                - initial.destinations().getFirst().used());
                assertEquals(0, changed.history(), "the old pack is still current for two");
                assertEquals(2L * size, changed.current());
                Files.writeString(root.resolve("two"), "another");
                assertTrue(new Publisher(ws).publish().published());
                var history = CapacityReport.measure(ws);
                assertEquals(size, history.history());
                assertEquals(2L * size, history.current());
                assertEquals(6L, CapacityReport.smallCommitPuts(2));
            }
        }
    }

    @Test
    void countsUniqueNamesAndChildrenAcrossPages() {
        var result = RepositoryCapacity.observe(
                (ns, cursor) -> switch (ns) {
                    case "objects" -> new ListPage(List.of(), List.of("aa", "aa"), Optional.empty());
                    case "objects/aa" ->
                        new ListPage(
                                List.of("a", cursor.orElse("a")),
                                cursor.isPresent() ? Optional.empty() : Optional.of("b"));
                    case "meta" -> new ListPage(List.of("bootstrap"), Optional.empty());
                    default -> new ListPage(List.of(), Optional.empty());
                },
                256);
        assertEquals(new RepositoryCapacity(3, 768), result);
    }

    @Test
    void brokenListingsFailRatherThanReportPartialUse() {
        assertThrows(
                EngineException.class,
                () -> RepositoryCapacity.observe((ns, c) -> new ListPage(List.of(), Optional.of("again")), 256));
        assertThrows(
                EngineException.class,
                () -> RepositoryCapacity.observe(
                        (ns, c) -> new ListPage(List.of(), List.of("../other"), Optional.empty()), 256));
    }

    @Test
    void persistedBudgetSurvivesReopeningAndPreservesHistory(@TempDir Path temp) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                temp.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path root = Files.createDirectory(temp.resolve("root"));
        long bytes;
        try (Workspace ws = Workspace.initPeer(root, Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE)) {
            var store = ws.retainedStore().orElseThrow();
            bytes = store.usage().retainedBytes();
            store.saveByteLimit(bytes);
        }
        try (Workspace ws = Workspace.openPeer(root, Corpus.PASSPHRASE.toCharArray())) {
            var store = ws.retainedStore().orElseThrow();
            assertEquals(bytes, store.byteLimit());
            assertThrows(
                    io.fginc.syncr.storage.spi.StorageException.class, () -> store.checkCaptureSpace(Corpus.SIZE.b()));
            assertEquals(bytes, store.usage().retainedBytes());
            store.saveByteLimit(Long.MAX_VALUE);
        }
        try (Workspace ws = Workspace.openPeer(root, Corpus.PASSPHRASE.toCharArray())) {
            ws.retainedStore().orElseThrow().checkCaptureSpace(Corpus.SIZE.b());
        }
    }
}
