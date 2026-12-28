package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.storage.spi.Providers;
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

/** SYN-025: every version stays listable in causal order; old bytes come back without rewriting history. */
class HistoryTest {

    private static final RepositoryPath NOTES = new RepositoryPath("notes.txt");

    @TempDir
    Path dir;

    private long clock = System.currentTimeMillis() + 60_000;

    private void write(Path root, String text) throws IOException {
        Files.writeString(root.resolve("notes.txt"), text, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(root.resolve("notes.txt"), FileTime.fromMillis(clock += 2_000));
    }

    @Test
    void versionsAreListedInCausalOrderAndOldOnesRestoreWithoutRewritingHistory() throws IOException {
        String store = "history";
        Path a = Files.createDirectories(dir.resolve("a"));
        write(a, "v1");
        try (Workspace wa = Workspace.init(
                a,
                "memory",
                Map.of("store", store),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover())) {
            new Publisher(wa).publish();
            write(a, "v2 longer");
            new Publisher(wa).publish();
            write(a, "v3");
            new Publisher(wa).publish();
            History history = new History(wa);
            List<History.Entry> entries = history.list(NOTES);
            assertEquals(3, entries.size());
            assertEquals(
                    List.of(1L, 2L, 3L),
                    entries.stream().map(History.Entry::sequence).toList(),
                    "oldest first");
            assertEquals(
                    List.of(false, false, true),
                    entries.stream().map(History.Entry::head).toList());
            assertTrue(entries.get(2).atPath());
            assertEquals(
                    entries.get(0).version().id(),
                    entries.get(1).parents().iterator().next(),
                    "parents are shown");
            assertEquals(9, entries.get(1).size());
            assertTrue(entries.get(1).mtime().isPresent());

            // Extract: bytes come back outside the folder, history untouched.
            VersionId v2 = entries.get(1).version().id();
            Path into = dir.resolve("extracted");
            History.Outcome extracted = history.extract(NOTES, v2, into);
            assertEquals("v2 longer", Files.readString(into.resolve("notes.txt")));
            assertTrue(extracted.published().isEmpty());
            assertEquals(3, history.list(NOTES).size());
            assertEquals("v3", Files.readString(a.resolve("notes.txt")));

            // Restore in place: a fourth version with the old bytes, descending from v3.
            History.RestorePlan plan = history.plan(NOTES, v2, Optional.empty());
            assertTrue(plan.inPlace());
            assertEquals(
                    entries.get(2).version().id(), plan.parent().orElseThrow().id());
            History.Outcome restored = history.restoreInPlace(NOTES, v2);
            assertEquals("v2 longer", Files.readString(a.resolve("notes.txt")));
            List<History.Entry> after = history.list(NOTES);
            assertEquals(4, after.size(), "history grew; nothing was rewritten");
            History.Entry newest = after.get(3);
            assertEquals(restored.published().orElseThrow(), newest.version().id());
            assertTrue(newest.head() && newest.atPath());
            assertEquals(
                    java.util.Set.of(entries.get(2).version().id()),
                    newest.parents(),
                    "the restore descends from the head, not from v2");
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(wa).publish().state(), "the restore is already published");
            assertTrue(Files.exists(Config.stateDirectory(a).resolve("preimages")), "the replaced bytes are kept");

            // A deleted file comes back the same way: the parent is the tombstone.
            Files.delete(a.resolve("notes.txt"));
            new Publisher(wa).publish();
            List<History.Entry> gone = history.list(NOTES);
            assertEquals(Kind.TOMBSTONE, gone.get(4).kind());
            assertThrows(
                    EngineException.class,
                    () -> history.plan(NOTES, gone.get(4).version().id(), Optional.empty()),
                    "a tombstone has no bytes");
            history.restoreInPlace(NOTES, v2);
            assertEquals("v2 longer", Files.readString(a.resolve("notes.txt")));
            assertEquals(6, history.list(NOTES).size());
            assertThrows(EngineException.class, () -> history.plan(NOTES, new VersionId("nope"), Optional.empty()));
        }
    }

    @Test
    void aRestoreIntoAConflictIsRefusedUntilResolved() throws IOException {
        String store = "history-conflict";
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        write(a, "v1");
        Identifier repoId;
        try (Workspace wa = Workspace.init(
                a,
                "memory",
                Map.of("store", store),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover())) {
            repoId = wa.config().repoId();
            new Publisher(wa).publish();
        }
        try (Workspace wb = Workspace.connect(
                b, "memory", Map.of("store", store), repoId, Corpus.PASSPHRASE.toCharArray(), Providers.discover())) {
            new Indexer(wb).poll();
            new Applier(wb).apply();
            write(b, "edited on B");
            new Publisher(wb).publish();
        }
        write(a, "edited on A");
        try (Workspace wa = Corpus.open(a)) {
            new Publisher(wa).publish();
            new Indexer(wa).poll();
            new Applier(wa).apply();
            History history = new History(wa);
            List<History.Entry> entries = history.list(NOTES);
            assertEquals(2, entries.stream().filter(History.Entry::head).count(), entries.toString());
            VersionId v1 = entries.get(0).version().id();
            EngineException refused = assertThrows(EngineException.class, () -> history.restoreInPlace(NOTES, v1));
            assertTrue(refused.getMessage().contains("resolve the conflict first"), refused.getMessage());
            assertEquals(
                    2, history.list(NOTES).stream().filter(History.Entry::head).count(), "both siblings preserved");
            Path into = dir.resolve("out");
            history.extract(NOTES, v1, into);
            assertEquals("v1", Files.readString(into.resolve("notes.txt")), "extracting is always fine");
            new Resolver(wa).discard(NOTES);
            history.restoreInPlace(NOTES, v1);
            assertEquals("v1", Files.readString(a.resolve("notes.txt")));
            assertFalse(new Conflicts(wa).list().stream().anyMatch(c -> c.path().equals(NOTES)));
        }
    }
}
