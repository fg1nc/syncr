package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.state.h2.ApplyJournal;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BatchApplyTest {
    @TempDir
    Path dir;

    private Workspace prepare(int count) throws IOException {
        Path source = Files.createDirectory(dir.resolve("source"));
        Path store = Files.createDirectory(dir.resolve("store"));
        try (Workspace writer = Corpus.init(source, store)) {
            for (int i = 0; i < count; i++) Files.writeString(source.resolve("file-" + i), "remote-" + i);
            new Publisher(writer).publish();
            return Workspace.connect(
                    Files.createDirectory(dir.resolve("dest")),
                    "filesystem",
                    Map.of("root", store.toString()),
                    writer.config().repoId(),
                    Corpus.PASSPHRASE.toCharArray(),
                    Providers.discover());
        }
    }

    @ParameterizedTest
    @CsvSource({
        "after-plan, PLANNED",
        "after-stage, STAGED",
        "after-check, CHECKED",
        "before-replace, REPLACING",
        "after-replace, REPLACING"
    })
    void restartInspectsEachPathInTheInterruptedBatch(String point, ApplyJournal.State phase) throws IOException {
        Path root = dir.resolve("dest");
        try (Workspace ws = prepare(3)) {
            new Indexer(ws).poll();
            Applier apply = new Applier(ws, p -> {
                if (p.equals(point)) throw new PublisherRecoveryTest.Killed(p);
            });
            assertThrows(PublisherRecoveryTest.Killed.class, apply::apply);
        }
        try (Workspace ws = Corpus.open(root)) {
            var entries = ws.state().reader().unfinishedApplies();
            assertEquals(3, entries.size());
            assertTrue(entries.stream().allMatch(e -> e.state() == phase), entries.toString());
            assertTrue(ws.state().reader().materialized().isEmpty());
            assertEquals(point.equals("after-replace"), Files.exists(root.resolve("file-0")));
            assertFalse(Files.exists(root.resolve("file-1")));
            if (phase == ApplyJournal.State.PLANNED) {
                // A crash during staging can precede recording the path of a partial file.
                Path stage = Files.createDirectories(Config.stateDirectory(root).resolve("stage"));
                Files.writeString(stage.resolve(entries.getLast().id() + ".stage"), "partial");
            }
            Files.writeString(root.resolve("file-2"), "local while interrupted");
            var report = new Applier(ws).resume();
            assertEquals(2, report.applied());
            assertEquals(1, report.localChanges());
            assertEquals("remote-0", Files.readString(root.resolve("file-0")));
            assertEquals("remote-1", Files.readString(root.resolve("file-1")));
            assertEquals("local while interrupted", Files.readString(root.resolve("file-2")));
            assertFalse(ws.state().reader().materialized().containsKey(new RepositoryPath("file-2")));
            assertTrue(ws.state().reader().unfinishedApplies().isEmpty());
            try (var staged = Files.list(Config.stateDirectory(root).resolve("stage"))) {
                assertTrue(staged.findAny().isEmpty());
            }
        }
    }

    @Test
    void editOfNextSiblingAfterFirstRenameIsKept() throws IOException {
        try (Workspace ws = prepare(3)) {
            new Indexer(ws).poll();
            Path edited = ws.root().resolve("file-1");
            var report = new Applier(ws, p -> {
                        if (p.equals("after-replace") && !Files.exists(edited)) {
                            try {
                                Files.writeString(edited, "concurrent local edit");
                            } catch (IOException e) {
                                throw new UncheckedIOException(e);
                            }
                        }
                    })
                    .apply();
            assertEquals(2, report.applied());
            assertEquals(1, report.localChanges());
            assertEquals("concurrent local edit", Files.readString(edited));
            assertTrue(ws.state().reader().unfinishedApplies().isEmpty());
        }
    }

    @Test
    void damagedStageOfALaterSiblingIsNeverInstalled() throws IOException {
        try (Workspace ws = prepare(2)) {
            new Indexer(ws).poll();
            Applier apply = new Applier(ws, p -> {
                if (p.equals("after-replace")) {
                    var jobs = ws.state().reader().unfinishedApplies();
                    try {
                        Files.writeString(Path.of(jobs.getLast().stagedPath()), "damaged");
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            });
            assertThrows(IOException.class, apply::apply);
            assertEquals("remote-0", Files.readString(ws.root().resolve("file-0")));
            assertFalse(Files.exists(ws.root().resolve("file-1")));
            assertEquals(2, new Applier(ws).resume().applied());
            assertEquals("remote-1", Files.readString(ws.root().resolve("file-1")));
            assertTrue(ws.state().reader().unfinishedApplies().isEmpty());
        }
    }

    @Test
    void checkpointsArePerPhaseOfABoundedBatch() throws IOException {
        int count = FileInstaller.MAX_FILES + 1;
        try (Workspace ws = prepare(count)) {
            new Indexer(ws).poll();
            ws.state().transaction(tx -> {
                try (var s = tx.connection().createStatement()) {
                    s.execute("SET QUERY_STATISTICS TRUE");
                }
                return null;
            });
            assertEquals(count, new Applier(ws).apply().applied());
            ws.state().transaction(tx -> {
                try (var s = tx.connection().createStatement();
                        var rows = s.executeQuery(
                                "SELECT EXECUTION_COUNT FROM INFORMATION_SCHEMA.QUERY_STATISTICS WHERE SQL_STATEMENT = 'CHECKPOINT SYNC'")) {
                    assertTrue(rows.next());
                    assertEquals(1 + 2 * 5, rows.getInt(1), "enabling statistics plus five durable phases per batch");
                }
                return null;
            });
            assertTrue(ws.state().reader().unfinishedApplies().isEmpty());
            assertFalse(new Publisher(ws).publish().published());
            assertEquals(Corpus.snapshot(dir.resolve("source"), false), Corpus.snapshot(ws.root(), false));
        }
    }
}
