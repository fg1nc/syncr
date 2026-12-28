package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A restore says so, and stops, when this device knows of a commit it cannot include. */
class RestoreCompletenessTest {

    @TempDir
    Path dir;

    /** Two devices on one filesystem store: both have commits 1 and 2, the store alone has commit 3. */
    private final class Two implements AutoCloseable {
        final Path store = dir.resolve("store");
        final Path rootA = Files.createDirectories(dir.resolve("a"));
        final Workspace a = Corpus.init(rootA, Files.createDirectories(store));
        final Workspace b;
        final List<Path> latestObjects;
        final Path latestCommit;

        Two() throws IOException {
            Files.writeString(rootA.resolve("note.txt"), "first");
            assertTrue(new Publisher(a).publish().published());
            Files.writeString(rootA.resolve("note.txt"), "previous");
            assertTrue(new Publisher(a).publish().published());
            b = Workspace.connect(
                    Files.createDirectories(dir.resolve("b")),
                    "filesystem",
                    Map.of("root", store.toString()),
                    a.config().repoId(),
                    Corpus.PASSPHRASE.toCharArray(),
                    Providers.discover());
            assertEquals(2, new Indexer(b).poll().indexed());
            Set<Path> before = new HashSet<>(files());
            Files.writeString(rootA.resolve("note.txt"), "latest version");
            assertTrue(new Publisher(a).publish().published());
            List<Path> added = new ArrayList<>(files());
            added.removeAll(before);
            latestCommit = added.stream()
                    .filter(p -> p.toString().contains("commits"))
                    .findFirst()
                    .orElseThrow();
            added.remove(latestCommit);
            latestObjects = added;
        }

        List<Path> files() throws IOException {
            try (Stream<Path> walk = Files.walk(store)) {
                return walk.filter(Files::isRegularFile).toList();
            }
        }

        @Override
        public void close() {
            a.close();
            b.close();
        }
    }

    private static void hide(Path object) throws IOException {
        Files.move(object, object.resolveSibling(".hidden-" + object.getFileName()));
    }

    private static void show(Path object) throws IOException {
        Files.move(object.resolveSibling(".hidden-" + object.getFileName()), object);
    }

    private static void damage(Path object) throws IOException {
        byte[] bytes = Files.readAllBytes(object);
        bytes[bytes.length / 2] ^= 1;
        Files.write(object, bytes);
    }

    private static Restorer.IncompleteException refused(Workspace ws, Path into, boolean preview) {
        Restorer.IncompleteException e =
                assertThrows(Restorer.IncompleteException.class, () -> new Restorer(ws).restore(into, preview, false));
        assertFalse(Files.exists(into), "nothing is written");
        assertTrue(e.getMessage().contains("--allow-incomplete"), e.getMessage());
        return e;
    }

    @Test
    void aMissingObjectStopsTheRestoreUntilItIsThere() throws IOException {
        try (Two two = new Two()) {
            Path into = dir.resolve("restored");
            for (Path object : two.latestObjects) {
                hide(object);
                for (boolean preview : new boolean[] {true, false}) {
                    String why = refused(two.b, into, preview).getMessage();
                    assertTrue(why.contains("commit 3 of device " + Gaps.label(two.a.actorId())), why);
                    assertTrue(why.contains("missing from the storage"), why);
                    assertTrue(why.contains("Run the restore again"), why);
                }
                show(object);
            }
            Restorer.Report report = new Restorer(two.b).restore(into);
            assertTrue(report.gaps().none());
            assertEquals("latest version", Files.readString(into.resolve("note.txt")));
        }
    }

    @Test
    void aDamagedObjectStopsTheRestoreUntilItIsRepaired() throws IOException {
        try (Two two = new Two()) {
            Path into = dir.resolve("restored");
            for (Path object : two.latestObjects) {
                byte[] good = Files.readAllBytes(object);
                damage(object);
                String why = refused(two.b, into, false).getMessage();
                assertTrue(why.contains("missing from the storage or damaged"), why);
                Files.write(object, good);
            }
            new Restorer(two.b).restore(into);
            assertEquals("latest version", Files.readString(into.resolve("note.txt")));
        }
    }

    @Test
    void anIncompleteRestoreIsPossibleWhenAskedForAndSaysWhatItIs() throws IOException {
        try (Two two = new Two()) {
            hide(two.latestObjects.getFirst());
            Path into = dir.resolve("restored");
            for (boolean preview : new boolean[] {true, false}) {
                Restorer.Report report = new Restorer(two.b).restore(into, preview, true);
                assertEquals(Map.of(two.a.actorId(), 2L), report.through(), "the state that was restored");
                assertEquals(1, report.gaps().commits().size());
                Gaps.Commit gap = report.gaps().commits().getFirst();
                assertEquals(two.a.actorId(), gap.actor());
                assertEquals(3, gap.sequence());
                assertEquals(Gaps.State.WAITING, gap.state());
                assertEquals(!preview, Files.exists(into));
            }
            assertEquals("previous", Files.readString(into.resolve("note.txt")));
        }
    }

    @Test
    void aRefusedCommitIsReportedOnEveryRestoreAndDoesNotBlockItForGood() throws IOException {
        try (Two two = new Two()) {
            damage(two.latestCommit);
            Path into = dir.resolve("restored");
            assertEquals(1, new Indexer(two.b).poll().invalid());
            // A later pass skips it and counts nothing; it is still missing.
            Indexer.PollReport later = new Indexer(two.b).poll();
            assertEquals(0, later.invalid());
            assertEquals(Gaps.State.REFUSED, later.gaps().commits().getFirst().state());
            String why = refused(two.b, into, false).getMessage();
            assertTrue(why.contains("refused: "), why);
            assertTrue(why.contains("waiting does not bring them back"), why);
            assertFalse(why.contains("Run the restore again"), why);

            new Restorer(two.b).restore(into, false, true);
            assertEquals("previous", Files.readString(into.resolve("note.txt")));
        }
    }

    @Test
    void anOldVersionIsRestoredWhileANewerCommitIsMissing() throws IOException {
        try (Two two = new Two()) {
            new Applier(two.b).apply();
            hide(two.latestObjects.getFirst());
            assertEquals(1, new Indexer(two.b).poll().pending());
            RepositoryPath path = new RepositoryPath("note.txt");
            History history = new History(two.b);
            VersionId first = history.list(path).getFirst().version().id();

            Path into = dir.resolve("old");
            history.extract(path, first, into);
            assertEquals("first", Files.readString(into.resolve("note.txt")));
            assertTrue(history.restoreInPlace(path, first).published().isPresent());
            assertEquals("first", Files.readString(dir.resolve("b").resolve("note.txt")));

            VersionId missing =
                    new History(two.a).list(path).getLast().version().id();
            String why = assertThrows(EngineException.class, () -> history.extract(path, missing, into))
                    .getMessage();
            assertTrue(why.contains("commit 3 of device"), why);
        }
    }

    @Test
    void aStorageThatCannotBeReachedIsSaidAsSuch() throws IOException {
        try (Two two = new Two()) {
            Path commits = two.latestCommit.getParent().getParent().getParent();
            assertEquals("commits", commits.getFileName().toString());
            Path into = dir.resolve("restored");
            // An unmounted disk lists as an empty folder.
            hide(commits);
            String why = refused(two.b, into, false).getMessage();
            assertTrue(why.contains("newer commits can exist: the storage lists no commits"), why);
            assertFalse(why.contains("commit 3"), "nothing said there is one: " + why);
            Restorer.Report report = new Restorer(two.b).restore(into, true, true);
            assertTrue(report.gaps().commits().isEmpty());
            assertTrue(report.gaps().unchecked().isPresent());
            show(commits);

            Assumptions.assumeTrue(
                    dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
            Files.setPosixFilePermissions(commits, Set.of());
            try {
                Assumptions.assumeFalse(Files.isReadable(commits), "root reads everything");
                why = refused(two.b, into, false).getMessage();
                assertTrue(why.contains("the storage cannot be reached"), why);
            } finally {
                Files.setPosixFilePermissions(commits, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
            new Restorer(two.b).restore(into);
            assertEquals("latest version", Files.readString(into.resolve("note.txt")));
        }
    }

    @Test
    void aFolderThatKeepsItsHistoryIsRestoredWithoutItsStorageWhenAskedFor() throws Exception {
        Assumptions.assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path root = Files.createDirectories(dir.resolve("hybrid"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        Workspace.initPeer(root, Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE).close();
        try (Workspace ws = Workspace.attachBackend(
                root,
                "filesystem",
                Map.of("root", backend.toString()),
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover(),
                Credentials.none())) {
            Files.writeString(root.resolve("note.txt"), "kept here");
            new Publisher(ws).publish();
            // A storage that was never given anything has nothing to say, and nothing is missing.
            new Restorer(ws).restore(dir.resolve("before-delivery"));
            assertTrue(new BackendDelivery(ws).deliverAll().complete());
            new Restorer(ws).restore(dir.resolve("online"));

            Files.move(backend, dir.resolve("unmounted"));
            Path into = dir.resolve("offline");
            refused(ws, into, false);
            Restorer.Report report = new Restorer(ws).restore(into, false, true);
            assertTrue(report.gaps().unchecked().isPresent());
            assertEquals("kept here", Files.readString(into.resolve("note.txt")));
        }
    }

    @Test
    void whatARetiredDevicePublishedAfterwardsIsNotMissing() throws IOException {
        String rotated = "rotated passphrase";
        try (Two two = new Two()) {
            Files.writeString(dir.resolve("b").resolve("from-b.txt"), "accepted");
            new Applier(two.b).apply();
            assertTrue(new Publisher(two.b).publish().published());
            new Indexer(two.a).poll();
            new Members(two.a).retire(List.of(two.b.actor()), rotated.toCharArray());
            Files.writeString(dir.resolve("b").resolve("from-b.txt"), "too late");
            assertTrue(new Publisher(two.b).ignoringFence().publish().published());

            // The old passphrase cannot say what came after the rotation.
            String why = refused(two.b, dir.resolve("retired"), false).getMessage();
            assertTrue(why.contains("moved to epoch 2"), why);
        }
        try (Workspace a = Workspace.open(dir.resolve("a"), rotated.toCharArray(), Providers.discover())) {
            assertEquals(1, new Indexer(a).poll().invalid());
            Path into = dir.resolve("restored");
            assertTrue(new Restorer(a).restore(into).gaps().none());
            assertEquals("accepted", Files.readString(into.resolve("from-b.txt")));
        }
    }
}
