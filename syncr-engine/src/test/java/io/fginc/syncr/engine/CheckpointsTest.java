package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.testkit.MemoryStores;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SYN-026: a fresh client starts from a confirmed checkpoint and indexes only what came after; a broken one is ignored. */
class CheckpointsTest {

    @TempDir
    Path dir;

    private long clock = System.currentTimeMillis() + 60_000;

    private void write(Path root, String name, String text) throws IOException {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(clock += 2_000));
    }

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

    @Test
    void aFreshClientAdoptsTheCheckpointAndIndexesOnlyTheTail() throws IOException {
        String store = "checkpoints";
        Path a = Files.createDirectories(dir.resolve("a"));
        Identifier repoId;
        Checkpoints.Written written;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
            for (int i = 1; i <= 5; i++) {
                write(a, "notes.txt", "v" + i);
                write(a, "docs/f" + i + ".txt", "file " + i);
                assertTrue(new Publisher(wa).publish().published());
            }
            Files.delete(a.resolve("docs/f1.txt"));
            new Publisher(wa).publish();
            Checkpoints checkpoints = new Checkpoints(wa);
            assertFalse(checkpoints.due(), "6 commits are below the threshold");
            written = checkpoints.write().orElseThrow();
            assertEquals(1, written.actors());
            assertTrue(written.versions() >= 11, "every retained version, not only heads: " + written);
            List<Checkpoints.Available> available = checkpoints.available();
            assertEquals(1, available.size());
            assertEquals(6, available.getFirst().commitsCovered());
            // Two more commits after the checkpoint.
            write(a, "notes.txt", "v6");
            new Publisher(wa).publish();
            write(a, "after.txt", "late");
            new Publisher(wa).publish();
        }
        Path b = Files.createDirectories(dir.resolve("b"));
        try (Workspace wb = connect(b, store, repoId)) {
            Indexer.PollReport poll = new Indexer(wb).poll();
            assertTrue(
                    poll.notes().stream().anyMatch(n -> n.startsWith("restored checkpoint")),
                    poll.notes().toString());
            assertEquals(2, poll.indexed(), "only the commits above the frontier are read: " + poll);
            assertEquals(8, wb.state().transaction(tx -> tx.commitLog().all()).size());
            new Applier(wb).apply();
            assertEquals("v6", Files.readString(b.resolve("notes.txt")));
            assertEquals("late", Files.readString(b.resolve("after.txt")));
            assertFalse(Files.exists(b.resolve("docs/f1.txt")), "the deletion before the checkpoint holds");
            assertEquals(
                    6, new History(wb).list(new RepositoryPath("notes.txt")).size(), "history survived the checkpoint");
            assertEquals(0, new Indexer(wb).poll().indexed(), "idempotent");
            assertTrue(new Verifier(wb).verify().ok());
        }
        MemoryStores.forget(store);
    }

    @Test
    void aCheckpointTheStoreDoesNotConfirmIsIgnoredAndTheNextOneIsTaken() throws IOException {
        String store = "checkpoints-bad";
        Path a = Files.createDirectories(dir.resolve("a"));
        Identifier repoId;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
            write(a, "notes.txt", "v1");
            new Publisher(wa).publish();
            new Checkpoints(wa).write().orElseThrow();
            // A checkpoint whose frontier vouches for a commit hash the store does not hold: exactly what a
            // tampered or stale anchor looks like. It sorts first (same coverage, higher sequence).
            io.fginc.syncr.format.RepositoryWriter.CheckpointSet forged = wa.writer()
                    .writeCheckpoint(
                            repoId,
                            wa.descriptor().epoch(),
                            wa.actor(),
                            99,
                            List.of(new io.fginc.syncr.format.Checkpoint.Frontier(
                                    wa.actor(), 1, io.fginc.syncr.format.Sha256.of(new byte[] {9}))),
                            List.of(),
                            0L);
            for (var object : forged.uploadOrder()) {
                wa.provider().put(new ObjectKey(object.namespace(), object.name()), object.bytes());
            }
            assertEquals(99, new Checkpoints(wa).available().getFirst().seq(), "the forged one is tried first");
        }
        Path b = Files.createDirectories(dir.resolve("b"));
        try (Workspace wb = connect(b, store, repoId)) {
            List<String> notes = new java.util.ArrayList<>();
            Optional<Checkpoints.Restored> restored = new Checkpoints(wb).restoreIfFresh(notes);
            assertTrue(
                    notes.stream().anyMatch(n -> n.contains("99") && n.contains("does not confirm")), notes.toString());
            assertTrue(restored.isPresent(), "the honest checkpoint is taken instead: " + notes);
            assertEquals(1, restored.get().seq());
            assertEquals(1, wb.state().transaction(tx -> tx.commitLog().all()).size());
        }
        MemoryStores.forget(store);
    }

    @Test
    void aRebuiltFolderAdoptsMatchingFilesInstallsMissingOnesAndKeepsEdits() throws IOException {
        String store = "rebuild";
        Path a = Files.createDirectories(dir.resolve("a"));
        Identifier repoId;
        Config kit;
        String oldActor;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
            oldActor = wa.actor().toString();
            write(a, "same.txt", "unchanged");
            write(a, "gone.txt", "will be missing locally");
            write(a, "edited.txt", "original");
            write(a, "docs/plan.md", "plan");
            new Publisher(wa).publish();
            kit = wa.config();
        }
        // Disaster: the state directory is lost, one file too, one was edited meanwhile.
        try (var walk = Files.walk(Config.stateDirectory(a))) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
        }
        Files.delete(a.resolve("gone.txt"));
        write(a, "edited.txt", "edited after the loss");
        try (Workspace again = Workspace.rejoin(
                a,
                kit,
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover(),
                io.fginc.syncr.storage.spi.Credentials.none())) {
            assertFalse(again.actor().toString().equals(oldActor), "a fresh actor, never the old incarnation");
            new Indexer(again).poll();
            Rebuilder.Report report = new Rebuilder(again).rebuild();
            assertEquals(3, report.adopted(), "same.txt, docs/plan.md and docs: " + report);
            assertEquals(1, report.installed(), "gone.txt comes back: " + report);
            assertEquals("will be missing locally", Files.readString(a.resolve("gone.txt")));
            assertEquals("edited after the loss", Files.readString(a.resolve("edited.txt")), "the edit is kept");
            Publisher.Outcome published = new Publisher(again).publish();
            assertTrue(published.published(), published.toString());
            assertEquals(
                    1,
                    published.files(),
                    "only the edited file is published, nothing else is re-uploaded: " + published);
            new Applier(again).apply();
            assertEquals(
                    2,
                    new Indexer(again)
                            .snapshot()
                            .histories()
                            .get(new RepositoryPath("edited.txt"))
                            .heads()
                            .size(),
                    "the edit sits beside the version it could not prove descent from");
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(again).publish().state());
        }
        MemoryStores.forget(store);
    }
}
