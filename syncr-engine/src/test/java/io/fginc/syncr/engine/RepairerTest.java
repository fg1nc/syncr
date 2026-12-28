package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.format.ObjectRef;
import io.fginc.syncr.storage.spi.ObjectKey;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Current files whose store objects are gone or flipped are republished from the local copies. */
class RepairerTest {

    @TempDir
    Path dir;

    @Test
    void missingStoreObjectsAreRepairedFromLocalFiles() throws IOException {
        damageAndRepair(false);
    }

    @Test
    void corruptStoreObjectsAreRepairedFromLocalFiles() throws IOException {
        damageAndRepair(true);
    }

    @Test
    void aMissingChangesetOfACurrentFileIsRepaired() throws IOException {
        Path root = dir.resolve("root");
        Path location = dir.resolve("provider");
        Corpus.write(root);
        try (Workspace ws = Corpus.init(root, location)) {
            assertTrue(new Publisher(ws).publish().published());
            io.fginc.syncr.format.Commit first =
                    ws.reader().readCommit(ws.fetcher(), ws.actor(), 1).commit();
            Files.writeString(root.resolve("hello.txt"), "hello, world\n and more\n");
            assertTrue(new Publisher(ws).publish().published());
            ObjectRef changeset = first.changesetRoot();
            ws.provider()
                    .delete(new ObjectKey(
                            changeset.namespace(), changeset.name().encoded()));
            assertFalse(
                    new Verifier(ws).verify().ok(),
                    new Verifier(ws).verify().problems().toString());
            Repairer.Report report = new Repairer(ws).repair();
            assertTrue(report.repaired() > 0, report.notes().toString());
            assertTrue(
                    new Verifier(ws).verify().ok(),
                    new Verifier(ws).verify().problems().toString());
        }
    }

    @Test
    void aDeletedObjectPrefixIsRepairedByRepublishingCurrentFiles() throws IOException {
        Path root = dir.resolve("root");
        Path location = dir.resolve("provider");
        Corpus.write(root);
        try (Workspace ws = Corpus.init(root, location)) {
            assertTrue(new Publisher(ws).publish().published());
            Path prefix;
            try (Stream<Path> walk = Files.walk(location)) {
                prefix = walk.filter(Files::isDirectory)
                        .filter(p -> p.getFileName().toString().length() == 2)
                        .filter(p -> p.getParent() != null
                                && p.getParent().getFileName().toString().equals("objects"))
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("no objects/<prefix> directory"));
            }
            try (Stream<Path> files = Files.list(prefix)) {
                for (Path f : files.toList()) {
                    if (Files.isRegularFile(f)) {
                        Files.delete(f);
                    }
                }
            }
            Repairer.Report report = new Repairer(ws).repair();
            assertTrue(report.repaired() > 0, report.notes().toString());
            assertTrue(
                    new Verifier(ws).verify().ok(),
                    new Verifier(ws).verify().problems().toString());
            Path restored = dir.resolve("restored-prefix");
            Restorer.Report r = new Restorer(ws).restore(restored);
            assertEquals(6, r.files());
            assertEquals(Corpus.snapshot(root, false), Corpus.snapshot(restored, true));
        }
    }

    @Test
    void aHealthyRepositoryNeedsNoRepair() throws IOException {
        Path root = dir.resolve("root");
        Corpus.write(root);
        try (Workspace ws = Corpus.init(root, dir.resolve("provider"))) {
            new Publisher(ws).publish();
            Repairer.Report report = new Repairer(ws).repair();
            assertEquals(0, report.repaired());
            assertTrue(report.ok(), report.notes().toString());
            assertTrue(
                    report.notes().getFirst().contains("no missing or corrupt"),
                    report.notes().toString());
        }
    }

    private void damageAndRepair(boolean corrupt) throws IOException {
        Path root = dir.resolve("root");
        Path location = dir.resolve("provider");
        Corpus.write(root);
        try (Workspace ws = Corpus.init(root, location)) {
            assertTrue(new Publisher(ws).publish().published());
            FileManifest manifest = new Indexer(ws)
                    .snapshot().manifests().values().stream()
                            .filter(m -> !m.entries().isEmpty())
                            .findFirst()
                            .orElseThrow();
            ObjectRef victim = manifest.entries().getFirst().object();
            ws.fetcher().fetchVerified(victim);
            Path object;
            try (Stream<Path> walk = Files.walk(location)) {
                object = walk.filter(p -> Files.isRegularFile(p)
                                && p.getFileName()
                                        .toString()
                                        .equals(victim.name().encoded()))
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("store object not on disk: " + victim.name()));
            }
            if (corrupt) {
                byte[] bytes = Files.readAllBytes(object);
                bytes[bytes.length / 2] ^= 1;
                Files.write(object, bytes);
            } else {
                ws.provider()
                        .delete(new ObjectKey(victim.namespace(), victim.name().encoded()));
            }
            Verifier.Report light = new Verifier(ws).verify();
            if (corrupt) {
                assertTrue(light.ok(), "a flipped payload is still listed; light verify does not download it");
            } else {
                assertFalse(light.ok(), light.problems().toString());
                assertTrue(
                        light.problems().stream().anyMatch(p -> p.contains("not present")),
                        light.problems().toString());
            }
            Verifier.Report broken = new Verifier(ws).verify(true);
            assertFalse(broken.ok(), broken.problems().toString());
            assertThrows(FormatException.class, () -> new Restorer(ws).restore(dir.resolve("broken")));
            Repairer.Report dry = new Repairer(ws).repair(true);
            assertTrue(dry.repaired() > 0, dry.notes().toString());
            assertTrue(
                    dry.notes().stream().anyMatch(n -> n.contains("would republish")),
                    dry.notes().toString());
            Repairer.Report report = new Repairer(ws).repair();
            assertTrue(report.repaired() > 0, report.notes().toString());
            assertEquals(0, report.skipped(), report.notes().toString());
            assertEquals(0, report.failed(), report.notes().toString());
            Path restored = dir.resolve("restored");
            Restorer.Report r = new Restorer(ws).restore(restored);
            assertEquals(6, r.files());
            assertEquals(Corpus.snapshot(root, false), Corpus.snapshot(restored, true));
            assertTrue(
                    new Verifier(ws).verify().ok(),
                    new Verifier(ws).verify().problems().toString());
        }
    }
}
