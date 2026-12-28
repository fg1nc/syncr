package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.format.ManifestEntry;
import io.fginc.syncr.format.ObjectRef;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SegmentReuseTest {
    private static final int P = Corpus.SIZE.payloadCapacity();
    private static final RepositoryPath PATH = new RepositoryPath("large.bin");

    @TempDir
    Path dir;

    private FileManifest publish(Workspace ws, byte[] bytes) throws IOException {
        Files.write(ws.root().resolve(PATH.value()), bytes);
        Publisher.Outcome outcome = new Publisher(ws).publish(Scanner.HashPolicy.ALL);
        assertTrue(outcome.published(), outcome.toString());
        return current(ws);
    }

    private FileManifest current(Workspace ws) {
        Indexer.Index index = new Indexer(ws).snapshot();
        return index.manifests().get(index.presented().get(PATH).id());
    }

    private Workspace join(Workspace ws, Path location) throws IOException {
        return Workspace.connect(
                Files.createDirectory(dir.resolve("other")),
                "filesystem",
                Map.of("root", location.toString()),
                ws.config().repoId(),
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover());
    }

    @Test
    void anotherClientRestoresBothGenerationsAndCanReuseTheReceivedManifest() throws IOException {
        Path location = dir.resolve("store");
        byte[] original = Corpus.bytes(94, P * 3 + 10);
        byte[] changed = original.clone();
        changed[P + 5] ^= 1;
        try (Workspace ws = Corpus.init(Files.createDirectory(dir.resolve("root")), location)) {
            FileManifest before = publish(ws, original);
            FileManifest after = publish(ws, changed);
            for (int i : List.of(0, 2, 3)) {
                assertEquals(before.entries().get(i), after.entries().get(i));
            }
            assertNotEquals(before.entries().get(1), after.entries().get(1));
            var commit = ws.reader().readCommit(ws.fetcher(), ws.actor(), 2).commit();
            assertTrue(commit.dependencies()
                    .containsAll(
                            after.entries().stream().map(ManifestEntry::object).toList()));
            assertTrue(ws.reader().dependenciesComplete(ws.fetcher(), commit));
            try (Workspace other = join(ws, location)) {
                assertEquals(2, new Indexer(other).poll().indexed());
                assertEquals(1, new Applier(other).apply().applied());
                assertArrayEquals(changed, Files.readAllBytes(other.root().resolve(PATH.value())));
                ByteArrayOutputStream history = new ByteArrayOutputStream();
                other.reader().restore(other.fetcher(), before, history);
                assertArrayEquals(original, history.toByteArray());
                FileManifest reverted = publish(other, original);
                assertEquals(after.entries().getFirst(), reverted.entries().getFirst());
                assertNotEquals(before.entries().get(1), reverted.entries().get(1), "only use the immediate parent");
                assertTrue(new Verifier(other).verify(true).ok());
            }
        }
    }

    @Test
    void aMissingOrDamagedCandidateIsReplacedWithNewObjects() throws IOException {
        Path location = dir.resolve("store");
        byte[] bytes = Corpus.bytes(10, P * 4);
        try (Workspace ws = Corpus.init(Files.createDirectory(dir.resolve("root")), location)) {
            FileManifest before = publish(ws, bytes);
            ObjectRef missing = before.entries().get(0).object();
            ObjectRef damaged = before.entries().get(1).object();
            ws.provider()
                    .delete(new ObjectKey(missing.namespace(), missing.name().encoded()));
            byte[] corrupt = ws.fetcher().fetchVerified(damaged);
            corrupt[corrupt.length / 2] ^= 1;
            try (var files = Files.walk(location)) {
                Files.write(
                        files.filter(p -> p.getFileName()
                                        .toString()
                                        .equals(damaged.name().encoded()))
                                .findFirst()
                                .orElseThrow(),
                        corrupt);
            }
            bytes[P * 2] ^= 1;
            FileManifest after = publish(ws, bytes);
            for (int i = 0; i < 3; i++)
                assertNotEquals(before.entries().get(i), after.entries().get(i));
            assertEquals(before.entries().getLast(), after.entries().getLast());
            ByteArrayOutputStream rebuilt = new ByteArrayOutputStream();
            ws.reader().restore(ws.fetcher(), after, rebuilt);
            assertArrayEquals(bytes, rebuilt.toByteArray());
            assertArrayEquals(
                    corrupt,
                    ws.fetcher().fetch(damaged.namespace(), damaged.name().encoded()),
                    "immutable name");
        }
    }

    @Test
    void aRestartReplaysEveryFrozenByteEvenWhenTheBorrowedObjectHasSinceDisappeared() throws IOException {
        Path root = Files.createDirectory(dir.resolve("root"));
        byte[] bytes = Corpus.bytes(19, 2 * P + 6);
        ObjectRef borrowed;
        try (Workspace ws = Corpus.init(root, dir.resolve("store"))) {
            borrowed = publish(ws, bytes).entries().getFirst().object();
            bytes[P + 7] ^= 1;
            Files.write(root.resolve(PATH.value()), bytes);
            Publisher interrupted = new Publisher(ws, point -> {
                if (point.equals("after-ready")) throw new PublisherRecoveryTest.Killed(point);
            });
            assertThrows(PublisherRecoveryTest.Killed.class, () -> interrupted.publish(Scanner.HashPolicy.ALL));
            ws.provider()
                    .delete(new ObjectKey(borrowed.namespace(), borrowed.name().encoded()));
        }
        Files.delete(root.resolve(PATH.value()));
        try (Workspace ws = Corpus.open(root)) {
            assertTrue(new Publisher(ws).resume().orElseThrow().published());
            assertEquals(borrowed, current(ws).entries().getFirst().object());
            Path restored = dir.resolve("restored");
            new Restorer(ws).restore(restored);
            assertArrayEquals(bytes, Files.readAllBytes(restored.resolve(PATH.value())));
        }
    }

    @Test
    void aNewEpochSealsFreshDataEvenWhenTheOldKeysCanReadTheParent() throws IOException {
        Path location = dir.resolve("store");
        Path root = Files.createDirectory(dir.resolve("root"));
        byte[] bytes = Corpus.bytes(10, 2 * P + 13);
        FileManifest before;
        String nextPassphrase = "a different passphrase after retirement";
        try (Workspace ws = Corpus.init(root, location);
                Workspace other = join(ws, location)) {
            before = publish(ws, bytes);
            Files.writeString(other.root().resolve("note"), "identify the retiring actor");
            assertTrue(new Publisher(other).publish().published());
            new Indexer(ws).poll();
            new Members(ws).retire(List.of(other.actor()), nextPassphrase.toCharArray());
        }
        try (Workspace ws = Workspace.open(root, nextPassphrase.toCharArray(), Providers.discover())) {
            assertEquals(2, ws.epoch());
            bytes[P] ^= 1;
            FileManifest after = publish(ws, bytes);
            for (int i = 0; i < before.entries().size(); i++)
                assertNotEquals(before.entries().get(i), after.entries().get(i));
        }
    }
}
