package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * NS-03 through the public entry points, with the naming rule of whatever
 * volume the temporary directory is on. Expectations follow that volume, so
 * the same tests cover a case-sensitive and a case-insensitive target.
 */
class CollisionOnThisVolumeTest {

    @TempDir
    Path dir;

    private String store;
    private Identifier repository;
    private boolean joins;

    @BeforeEach
    void askTheVolume() throws IOException {
        store = "collision-volume-" + System.nanoTime();
        Path probe = Files.createFile(dir.resolve("probe"));
        joins = Files.exists(dir.resolve("PROBE"));
        Files.delete(probe);
    }

    private Workspace client(String name) throws IOException {
        Path root = dir.resolve(name);
        if (Files.isDirectory(root)) {
            return Corpus.open(root);
        }
        Files.createDirectories(root);
        if (repository == null) {
            Workspace ws = Workspace.init(
                    root,
                    "memory",
                    Map.of("store", store),
                    Corpus.PASSPHRASE.toCharArray(),
                    Corpus.SIZE,
                    Providers.discover());
            repository = ws.config().repoId();
            return ws;
        }
        return Workspace.connect(
                root,
                "memory",
                Map.of("store", store),
                repository,
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover());
    }

    /** Writes and publishes without looking at what others did. */
    private void publishAlone(String client, String path, String text) throws IOException {
        try (Workspace ws = client(client)) {
            Path file = ws.root().resolve(path);
            Files.createDirectories(file.getParent());
            Files.writeString(file, text, StandardCharsets.UTF_8);
            assertTrue(new Publisher(ws).publish().published());
        }
    }

    /** Every file below {@code root} except syncr's own, by relative path. */
    private static Map<String, String> files(Path root) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                String relative = root.relativize(file).toString().replace('\\', '/');
                if (!relative.startsWith(".syncr")) {
                    out.put(relative, Files.readString(file));
                }
            }
        }
        return out;
    }

    private void check(Map<String, String> files, Set<String> ownNames) {
        assertEquals(Set.of("from A", "from B"), Set.copyOf(files.values()), files.toString());
        assertEquals(2, files.size(), files.toString());
        if (joins) {
            assertEquals(
                    1,
                    files.keySet().stream()
                            .filter(f -> f.contains(".syncr-collision-"))
                            .count(),
                    files.toString());
        } else {
            assertEquals(new TreeSet<>(ownNames), files.keySet());
        }
    }

    @Test
    void restoreKeepsBothFilesAndPreviewCountsThem() throws IOException {
        publishAlone("a", "Note.txt", "from A");
        publishAlone("b", "note.txt", "from B");
        try (Workspace reader = client("reader")) {
            new Indexer(reader).poll();
            Path into = dir.resolve("restored");
            Restorer.Report preview = new Restorer(reader).restore(into, true);
            assertFalse(Files.exists(into), "a preview leaves nothing behind");
            Restorer.Report report = new Restorer(reader).restore(into);
            assertEquals(preview, report);
            assertEquals(2, report.files());
            assertEquals(12, report.bytes());
            check(files(into), Set.of("Note.txt", "note.txt"));
        }
    }

    @Test
    void applyKeepsBothFilesAndPublishesNothingBack() throws IOException {
        publishAlone("a", "Note.txt", "from A");
        publishAlone("b", "note.txt", "from B");
        Map<String, String> expected = null;
        for (int pass = 0; pass < 3; pass++) {
            for (String name : new String[] {"a", "b", "c"}) {
                try (Workspace ws = client(name)) {
                    new Indexer(ws).poll();
                    Applier.Report report = new Applier(ws).apply();
                    assertEquals(
                            "NOTHING_TO_PUBLISH", new Publisher(ws).publish().state(), report.toString());
                    Map<String, String> files = files(ws.root());
                    check(files, Set.of("Note.txt", "note.txt"));
                    if (pass > 0) {
                        expected = expected == null ? files : expected;
                        assertEquals(expected, files, "every device shows the same names");
                        assertEquals(0, report.applied() + report.localChanges(), report.toString());
                    }
                }
            }
        }
    }

    @Test
    void directoriesDifferingInCaseStayTwoDirectories() throws IOException {
        publishAlone("a", "Docs/Plan.txt", "from A");
        publishAlone("b", "docs/plan.txt", "from B");
        try (Workspace reader = client("reader")) {
            new Indexer(reader).poll();
            Path into = dir.resolve("restored");
            Restorer.Report preview = new Restorer(reader).restore(into, true);
            assertEquals(preview, new Restorer(reader).restore(into));
            check(files(into), Set.of("Docs/Plan.txt", "docs/plan.txt"));
            for (int pass = 0; pass < 2; pass++) {
                new Applier(reader).apply();
                assertEquals(
                        "NOTHING_TO_PUBLISH", new Publisher(reader).publish().state());
                assertEquals(files(into), files(reader.root()));
            }
        }
    }
}
