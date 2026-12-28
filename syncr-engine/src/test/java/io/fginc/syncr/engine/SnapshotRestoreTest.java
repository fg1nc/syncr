package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SnapshotRestoreTest {
    @TempDir
    Path dir;

    @Test
    void previewCancelAndCopyLeaveLiveFilesAndHistoryAlone() throws Exception {
        Path root = Files.createDirectory(dir.resolve("live"));
        Path into = dir.resolve("out");
        try (Workspace ws = Corpus.init(root, Files.createDirectory(dir.resolve("store")))) {
            Files.writeString(root.resolve("old"), "deleted");
            Files.writeString(root.resolve("file"), "first");
            assertTrue(new Publisher(ws).publish().published());
            Instant cutoff = Instant.ofEpochMilli(
                    ws.reader().readCommit(ws.fetcher(), ws.actor(), 1).commit().displayTimestamp());
            Thread.sleep(20);
            Files.delete(root.resolve("old"));
            Files.writeString(root.resolve("late"), "added");
            Files.writeString(root.resolve("file"), "second");
            assertTrue(new Publisher(ws).publish().published());
            var before = new Indexer(ws).snapshot().commits();
            var preview = SnapshotRestore.run(ws, cutoff, into, true, null);
            assertTrue(preview.report().contains("1 added, 1 changed, 1 absent, 0 conflicts"), preview.report());
            assertFalse(Files.exists(into));
            assertEquals(before, new Indexer(ws).snapshot().commits());
            assertThrows(EngineException.class, () -> SnapshotRestore.run(ws, Instant.EPOCH, into, true, null));
            assertThrows(
                    EngineException.class, () -> SnapshotRestore.run(ws, cutoff, root.resolve("other"), false, null));
            assertThrows(
                    EngineException.class,
                    () -> SnapshotRestore.run(
                            ws,
                            cutoff,
                            Path.of(ws.config().providerConfig().get("root")).resolve("other"),
                            false,
                            null));
            assertThrows(
                    EngineException.class,
                    () -> SnapshotRestore.run(ws, cutoff.plusSeconds(2), into, false, preview.revision()));
            assertFalse(Files.exists(into));
            SnapshotRestore.run(ws, cutoff, into, false, preview.revision());
            assertEquals("deleted", Files.readString(into.resolve("old")));
            assertEquals("first", Files.readString(into.resolve("file")));
            assertFalse(Files.exists(into.resolve("late")));
            assertThrows(EngineException.class, () -> SnapshotRestore.run(ws, cutoff, into, false, null));
            assertEquals("second", Files.readString(root.resolve("file")));
            assertEquals("added", Files.readString(root.resolve("late")));
            assertFalse(Files.exists(root.resolve("old")));
            assertEquals(before, new Indexer(ws).snapshot().commits());
        }
    }

    @Test
    void missingObjectStopsBeforeAnyWrite() throws Exception {
        Path root = Files.createDirectory(dir.resolve("live"));
        Path into = dir.resolve("out");
        try (Workspace ws = Corpus.init(root, Files.createDirectory(dir.resolve("store")))) {
            Files.writeString(root.resolve("file"), "first");
            assertTrue(new Publisher(ws).publish().published());
            var ref = new Indexer(ws)
                    .snapshot()
                    .manifests()
                    .values()
                    .iterator()
                    .next()
                    .entries()
                    .getFirst()
                    .object();
            ws.provider().delete(new ObjectKey(ref.namespace(), ref.name().encoded()));
            var error = assertThrows(
                    FormatException.class, () -> SnapshotRestore.run(ws, Instant.now(), into, false, null));
            assertTrue(error.getMessage().contains("missing object"), error.getMessage());
            assertFalse(Files.exists(into));
            assertEquals("first", Files.readString(root.resolve("file")));
        }
    }

    @Test
    void checkpointAndCrossDeviceChildPreserveCausalOrder() throws Exception {
        Path root = Files.createDirectory(dir.resolve("live"));
        Path other = Files.createDirectory(dir.resolve("other"));
        Path store = Files.createDirectory(dir.resolve("store"));
        try (Workspace a = Corpus.init(root, store)) {
            Files.writeString(root.resolve("file"), "first");
            assertTrue(new Publisher(a).publish().published());
            Files.writeString(root.resolve("file"), "second");
            assertTrue(new Publisher(a).publish().published());
            new Checkpoints(a).write().orElseThrow();
            try (Workspace b = Workspace.connect(
                    other,
                    "filesystem",
                    Map.of("root", store.toString()),
                    a.config().repoId(),
                    Corpus.PASSPHRASE.toCharArray(),
                    Providers.discover())) {
                new Indexer(b).poll();
                var indexed = new Indexer(b).snapshot();
                assertEquals("", indexed.commits().getFirst().wireHash());
                SnapshotRestore.run(b, Instant.now(), dir.resolve("copy"), false, null);
                assertEquals("second", Files.readString(dir.resolve("copy/file")));
                new Applier(b).apply();
                Files.writeString(other.resolve("file"), "third");
                Files.writeString(other.resolve("sibling"), "same commit");
                assertTrue(new Publisher(b).publish().published());
                var actor = new ActorId(a.actor().encoded());
                var skew = Map.of(
                        new Dot(actor, 1),
                        Instant.EPOCH,
                        new Dot(actor, 2),
                        Instant.EPOCH.plusSeconds(5),
                        new Dot(new ActorId(b.actor().encoded()), 1),
                        Instant.EPOCH);
                var selection = SnapshotRestore.select(new Indexer(b).snapshot(), skew, Instant.EPOCH);
                assertEquals(1, selection.commits().size());
                assertEquals(1, selection.presented().size());
                assertEquals(
                        1,
                        selection.presented().values().iterator().next().dot().sequence());
                assertEquals(
                        actor,
                        selection.presented().values().iterator().next().dot().actor());
            }
        }
    }

    @Test
    void concurrentHistoriesAndSkewedParentTimes() throws Exception {
        Path root = Files.createDirectory(dir.resolve("live"));
        Path other = Files.createDirectory(dir.resolve("other"));
        Path store = Files.createDirectory(dir.resolve("store"));
        try (Workspace a = Corpus.init(root, store);
                Workspace b = Workspace.connect(
                        other,
                        "filesystem",
                        Map.of("root", store.toString()),
                        a.config().repoId(),
                        Corpus.PASSPHRASE.toCharArray(),
                        Providers.discover())) {
            Files.writeString(root.resolve("file"), "first");
            Files.writeString(other.resolve("file"), "different");
            assertTrue(new Publisher(a).publish().published());
            assertTrue(new Publisher(b).publish().published());
            new Indexer(a).poll();
            var preview = SnapshotRestore.run(a, Instant.now(), dir.resolve("out"), true, null);
            assertTrue(preview.report().contains("1 conflicts"), preview.report());
            assertTrue(preview.report().contains("concurrent versions"));
            Files.writeString(root.resolve("extra"), "later commit");
            assertTrue(new Publisher(a).publish().published());
            var actor = new ActorId(a.actor().encoded());
            var skew = Map.of(
                    new Dot(actor, 1),
                    Instant.EPOCH.plusSeconds(1),
                    new Dot(actor, 2),
                    Instant.EPOCH,
                    new Dot(new ActorId(b.actor().encoded()), 1),
                    Instant.EPOCH);
            var selection = SnapshotRestore.select(new Indexer(a).snapshot(), skew, Instant.EPOCH);
            assertEquals(1, selection.commits().size());
            assertEquals(b.actor(), selection.commits().getFirst().actor());
        }
    }
}
