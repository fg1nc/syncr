package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** INV-07 through the publisher: only a path a scan proved absent is published as deleted. */
class DeletionInferenceTest {

    @TempDir
    Path dir;

    private Path root;

    @BeforeEach
    void trackedFiles() throws IOException {
        assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix")
                && !"root".equals(System.getProperty("user.name")));
        root = Files.createDirectories(dir.resolve("root"));
        Files.writeString(root.resolve("one.txt"), "first file", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("two.txt"), "second file", StandardCharsets.UTF_8);
        Files.createDirectories(root.resolve("sub/deep"));
        Files.writeString(root.resolve("sub/three.txt"), "third file", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("sub/deep/four.txt"), "fourth file", StandardCharsets.UTF_8);
    }

    private static void permissions(Path path, String permissions) throws IOException {
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
    }

    private Map<String, String> restored(Workspace ws, String name) throws IOException {
        Path destination = dir.resolve(name);
        new Restorer(ws).restore(destination);
        return Corpus.snapshot(destination, true);
    }

    @Test
    void aRootThatCannotBeListedPublishesNothingAndTheNextScanFindsEverything() throws IOException {
        Map<String, String> original = Corpus.snapshot(root, false);
        try (Workspace ws = Corpus.init(root, dir.resolve("provider"))) {
            new Publisher(ws).publish();
            permissions(root, "-wx------");
            try {
                EngineException refused = assertThrows(EngineException.class, () -> new Publisher(ws).publish());
                assertTrue(refused.getMessage().contains("AccessDeniedException"), refused.getMessage());
            } finally {
                permissions(root, "rwx------");
            }
            assertEquals(1, new Indexer(ws).index().commits().size(), "no commit from the failed scan");
            assertEquals(original, restored(ws, "restored-during"));

            assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
            assertEquals(original, restored(ws, "restored-after"));

            Files.delete(root.resolve("one.txt"));
            assertEquals(1, new Publisher(ws).publish().tombstones(), "a real deletion still goes out");
        }
    }

    @Test
    void aPeerFolderWithAnUnlistableRootIsPendingAndLosesNothing() throws IOException {
        try (Workspace ws = Workspace.initPeer(root, Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE)) {
            new Publisher(ws).publish();
            PeerProgress progress = new PeerProgress(ws);
            progress.reconcile();
            assertEquals("APPLIED", progress.application().state());
            long published = ws.state().lastReserved();
            permissions(root, "-wx------");
            try {
                assertThrows(EngineException.class, () -> new Publisher(ws).publish());
                progress.reconcile();
                assertEquals("APPLICATION_PENDING", progress.application().state());
            } finally {
                permissions(root, "rwx------");
            }
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
            assertEquals(published, ws.state().lastReserved());
            progress.reconcile();
            assertEquals("APPLIED", progress.application().state());
        }
    }

    @Test
    void anInaccessibleSubtreeIsNamedAndDeletesNothingUntilItIsReadAgain() throws IOException {
        try (Workspace ws = Corpus.init(root, dir.resolve("provider"))) {
            new Publisher(ws).publish();
            Map<String, String> original = Corpus.snapshot(root, false);
            for (String permissions : new String[] {"-wx------", "rw-------", "---------"}) {
                permissions(root.resolve("sub"), permissions);
                try {
                    Publisher.Outcome outcome = new Publisher(ws).publish();
                    assertEquals("NOTHING_TO_PUBLISH", outcome.state(), permissions);
                    assertEquals(0, outcome.tombstones(), permissions);
                    assertTrue(
                            outcome.notes().stream().anyMatch(n -> n.startsWith("sub: ") && n.contains("no deletion")),
                            permissions + " " + outcome.notes());
                } finally {
                    permissions(root.resolve("sub"), "rwx------");
                }
            }
            Files.writeString(root.resolve("new.txt"), "written meanwhile", StandardCharsets.UTF_8);
            permissions(root.resolve("sub"), "---------");
            try {
                Publisher.Outcome outcome = new Publisher(ws).publish();
                assertEquals(1, outcome.files(), "readable files are still captured");
                assertEquals(0, outcome.tombstones());
                assertTrue(outcome.notes().stream().anyMatch(n -> n.startsWith("sub: ")), outcome.notes()::toString);
            } finally {
                permissions(root.resolve("sub"), "rwx------");
            }
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
            Map<String, String> latest = restored(ws, "restored");
            assertEquals(Corpus.snapshot(root, false), latest);
            original.forEach((path, bytes) -> assertEquals(bytes, latest.get(path), path));

            Files.delete(root.resolve("sub/deep/four.txt"));
            assertEquals(1, new Publisher(ws).publish().tombstones(), "a real deletion still goes out");
        }
    }

    @Test
    void aTrackedPathReplacedByASymlinkIsNotAbsent() throws IOException {
        Map<String, String> original = Corpus.snapshot(root, false);
        try (Workspace ws = Corpus.init(root, dir.resolve("provider"))) {
            new Publisher(ws).publish();
            Path outside = dir.resolve("outside");
            Files.move(root.resolve("sub"), outside);
            Files.createSymbolicLink(root.resolve("sub"), outside);
            Files.delete(root.resolve("one.txt"));

            Publisher.Outcome outcome = new Publisher(ws).publish();
            assertEquals(1, outcome.tombstones(), "one.txt is gone; everything under sub is behind the link");
            assertTrue(
                    outcome.notes().stream().anyMatch(n -> n.startsWith("sub: ") && n.contains("4 tracked paths")),
                    outcome.notes()::toString);

            Files.delete(root.resolve("sub"));
            Files.move(outside, root.resolve("sub"));
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
            Map<String, String> latest = restored(ws, "restored");
            assertEquals(original.get("sub/three.txt"), latest.get("sub/three.txt"));
            assertEquals(original.get("sub/deep/four.txt"), latest.get("sub/deep/four.txt"));
        }
    }
}
