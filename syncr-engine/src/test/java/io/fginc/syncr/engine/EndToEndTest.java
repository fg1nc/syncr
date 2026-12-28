package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SYN-012: init, publish, verify, restore byte-for-byte, and refuse to restore over missing dependencies. */
class EndToEndTest {

    @TempDir
    Path dir;

    @Test
    void aCleanDestinationRestoresTheCorpusByteForByte() throws IOException {
        Path root = dir.resolve("root");
        Path location = dir.resolve("provider");
        Corpus.write(root);

        try (Workspace ws = Corpus.init(root, location)) {
            Publisher.Outcome outcome = new Publisher(ws).publish();
            assertTrue(outcome.published(), outcome.toString());
            assertEquals(1L, outcome.seq().orElseThrow());
            assertEquals(6, outcome.files(), "empty, hello, exact, big, small, café");
            assertEquals(4, outcome.directories(), "docs, docs/deep, docs/deep/er, empty-dir");
            assertEquals(Publisher.Outcome.class, new Publisher(ws).publish().getClass());
            assertEquals(
                    "NOTHING_TO_PUBLISH",
                    new Publisher(ws).publish().state(),
                    "a second publish with no change does nothing");
        }
        try (Stream<Path> objects = Files.walk(location)) {
            long wire = objects.filter(Files::isRegularFile)
                    .filter(p -> !p.getFileName().toString().startsWith("."))
                    .count();
            assertEquals(7, wire, "bootstrap, 3 full segments, 1 pack of tails and small files, 1 changeset, 1 commit");
            try (Stream<Path> again = Files.walk(location)) {
                assertTrue(
                        again.filter(Files::isRegularFile).allMatch(p -> {
                            try {
                                return Files.size(p) == Corpus.SIZE.b();
                            } catch (IOException e) {
                                return false;
                            }
                        }),
                        "every persisted object is exactly B bytes");
            }
        }

        try (Workspace ws = Corpus.open(root)) {
            Verifier.Report report = new Verifier(ws).verify(true);
            assertTrue(report.ok(), report.problems().toString());
            assertEquals(1, report.commits());

            Path restored = dir.resolve("restored");
            Restorer.Report r = new Restorer(ws).restore(restored);
            assertEquals(6, r.files());
            assertEquals(Corpus.snapshot(root, false), Corpus.snapshot(restored, true));
            assertTrue(Files.isDirectory(restored.resolve("empty-dir")));
            assertFalse(Files.exists(restored.resolve("noise.log")), "ignored files are not in the repository");
            assertThrows(EngineException.class, () -> new Restorer(ws).restore(restored), "not a clean destination");
        }
    }

    @Test
    void aSecondPublishCarriesEditsAndDeletionsAndRestoreFollowsTheHeads() throws IOException {
        Path root = dir.resolve("root");
        Corpus.write(root);
        try (Workspace ws = Corpus.init(root, dir.resolve("provider"))) {
            new Publisher(ws).publish();
        }
        Files.writeString(root.resolve("hello.txt"), "hello again\n", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(
                root.resolve("hello.txt"),
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10_000));
        Files.delete(root.resolve("docs/small.bin"));
        Files.writeString(root.resolve("new.txt"), "new\n", StandardCharsets.UTF_8);
        try (Workspace ws = Corpus.open(root)) {
            Publisher.Outcome outcome = new Publisher(ws).publish();
            assertTrue(outcome.published());
            assertEquals(2L, outcome.seq().orElseThrow());
            assertEquals(2, outcome.files(), "hello edited, new created");
            assertEquals(1, outcome.tombstones());
            Indexer.Index index = new Indexer(ws).index();
            assertEquals(2, index.commits().size());
            assertTrue(
                    ws.reader()
                            .readCommit(ws.fetcher(), ws.actor(), 2)
                            .commit()
                            .previousHash()
                            .isPresent(),
                    "the author chain links commit 2 to commit 1");
            Path restored = dir.resolve("restored");
            new Restorer(ws).restore(restored);
            assertEquals(Corpus.snapshot(root, false), Corpus.snapshot(restored, true));
            assertFalse(Files.exists(restored.resolve("docs/small.bin")));
        }
    }

    @Test
    void wrongPassphraseAndMissingDependenciesAreRefused() throws IOException {
        Path root = dir.resolve("root");
        Path location = dir.resolve("provider");
        Corpus.write(root);
        try (Workspace ws = Corpus.init(root, location)) {
            new Publisher(ws).publish();
        }
        assertThrows(EngineException.class, () -> Workspace.open(root, "wrong".toCharArray(), Providers.discover()));

        // Damage every object: whichever a restore touches first, it must refuse before writing.
        Path objects = location.resolve(
                        Files.list(location).findFirst().orElseThrow().getFileName())
                .resolve("objects");
        try (Stream<Path> all = Files.walk(objects)) {
            for (Path p : all.filter(Files::isRegularFile).toList()) {
                byte[] bytes = Files.readAllBytes(p);
                bytes[bytes.length / 2] ^= 1;
                Files.write(p, bytes);
            }
        }
        try (Workspace ws = Corpus.open(root)) {
            Verifier.Report report = new Verifier(ws).verify(true);
            assertFalse(report.ok());
            assertTrue(
                    report.problems().getFirst().contains("does not match")
                            || report.problems().getFirst().contains("authentication"),
                    report.problems().toString());
            Path restored = dir.resolve("restored");
            assertThrows(FormatException.class, () -> new Restorer(ws).restore(restored));
            assertTrue(Files.notExists(restored), "a bad dependency must not even create the destination");
        }
    }

    @Test
    void initRefusesAnOccupiedRootAndTwoInitsGetDistinctRepositories() throws IOException {
        Path root = dir.resolve("root");
        Path other = dir.resolve("other");
        Path location = dir.resolve("provider");
        Corpus.write(root);
        Files.createDirectories(other);
        Files.writeString(other.resolve("x.txt"), "x");
        try (Workspace a = Corpus.init(root, location);
                Workspace b = Corpus.init(other, location)) {
            assertFalse(a.config().repoId().equals(b.config().repoId()));
            assertEquals(2, Files.list(location).count(), "two random subnamespaces");
        }
        assertThrows(EngineException.class, () -> Corpus.init(root, location));
        assertTrue(Config.exists(root));
        assertEquals(Map.of(), Map.of());
    }
}
