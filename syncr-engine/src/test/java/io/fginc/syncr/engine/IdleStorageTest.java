package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.model.RepositoryPath;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IdleStorageTest {
    @TempDir
    Path dir;

    @Test
    void unchangedPathsDoNotForceTheDatabaseOrReadManifests() throws IOException {
        Path root = Files.createDirectory(dir.resolve("folder"));
        try (Workspace ws = Corpus.init(root, Files.createDirectory(dir.resolve("store")))) {
            Corpus.write(root);
            for (int i = 0; i < 50; i++) Files.writeString(root.resolve("file-" + i), "same");
            assertTrue(new Publisher(ws).publish().published());
            Files.writeString(root.resolve("hello.txt"), "second version");
            assertTrue(new Publisher(ws).publish().published());
            ws.state().transaction(tx -> {
                try (var s = tx.connection().createStatement()) {
                    s.execute("SET QUERY_STATISTICS TRUE");
                }
                return null;
            });

            assertEquals(0, new Indexer(ws).poll().indexed());
            assertEquals(0, new Applier(ws).apply().applied());
            assertFalse(new Publisher(ws).publish().published());
            assertEquals(
                    2, new History(ws).list(new RepositoryPath("hello.txt")).size());
            assertTrue(new Conflicts(ws).list().isEmpty());

            ws.state().transaction(tx -> {
                int syncs = 0;
                long selects = 0;
                try (var s = tx.connection().createStatement();
                        var rows = s.executeQuery(
                                "SELECT SQL_STATEMENT, EXECUTION_COUNT FROM INFORMATION_SCHEMA.QUERY_STATISTICS")) {
                    while (rows.next()) {
                        String sql = rows.getString(1);
                        if (sql.equals("CHECKPOINT SYNC")) syncs += rows.getInt(2);
                        if (sql.startsWith("SELECT")) {
                            selects += rows.getLong(2);
                            assertFalse(sql.contains("version_object"), sql);
                        }
                    }
                }
                assertEquals(1, syncs, "the only durable transaction enabled query statistics");
                assertTrue(selects > 0 && selects < 50, "unexpected SELECT count: " + selects);
                return null;
            });

            // Explicit full-history consumers still get every manifest, including old and empty files.
            Indexer.Index snapshot = new Indexer(ws).snapshot();
            assertEquals(57, snapshot.manifests().size());
            assertEquals(2, snapshot.commits().size());
        }
    }
}
