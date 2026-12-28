package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class StorePlacementTest {

    /** A Unix-domain socket path is short-limited, so the tree lives under /tmp when it exists. */
    private Path dir;

    private Path config;
    private Path pass;

    @BeforeEach
    void create() throws IOException {
        Path base =
                Files.isDirectory(Path.of("/tmp")) ? Path.of("/tmp") : Path.of(System.getProperty("java.io.tmpdir"));
        dir = Files.createTempDirectory(base, "syncr-stores-");
        config = dir.resolve("config");
        pass = Files.writeString(dir.resolve("pass"), Corpus.PASSPHRASE + "\n");
    }

    @AfterEach
    void delete() throws IOException {
        try (var files = Files.walk(dir)) {
            for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
        }
    }

    private Path folder(String name) throws IOException {
        Path folder = Files.createDirectories(dir.resolve(name));
        Files.writeString(folder.resolve("document.txt"), "abc");
        return folder;
    }

    private void register(Path root) throws IOException {
        Roots roots = Roots.load(config);
        roots.put(new Roots.Entry(root, Optional.of(pass), Optional.empty()));
        roots.save();
    }

    private Set<String> tree(Path base) throws IOException {
        try (var files = Files.walk(base)) {
            return files.map(f -> base.relativize(f).toString()).collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private String refused(org.junit.jupiter.api.function.Executable setup) throws IOException {
        Set<String> before = tree(dir);
        String message = assertThrows(EngineException.class, setup).getMessage();
        assertEquals(before, tree(dir), "a refused setup leaves no trace");
        assertTrue(message.contains("storage location"), message);
        return message;
    }

    private static FolderSetup.Request request(Path folder, Path location) {
        return new FolderSetup.Request(
                folder,
                "filesystem",
                Map.of("root", location.toString()),
                Map.of(),
                Corpus.PASSPHRASE.toCharArray(),
                Optional.empty(),
                Corpus.SIZE);
    }

    private static Path repository(Path root) {
        return Path.of(Config.load(root).providerConfig().get("root"));
    }

    private static void relocate(Path root, Path location) {
        Config old = Config.load(root);
        Path to = location.resolve(old.repoId().encoded());
        new Config(old.repoId(), old.size(), old.providerId(), Map.of("root", to.toString())).save(root);
    }

    private static Publisher.Outcome sync(Workspace ws) throws IOException {
        new Indexer(ws).poll();
        new Applier(ws).apply();
        return new Publisher(ws).publish();
    }

    private static Workspace connect(Path root, Path location, Identifier id) {
        return Workspace.connect(
                root,
                "filesystem",
                Map.of("root", location.toString()),
                id,
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover());
    }

    @Test
    void theAddFolderFlowRefusesBeforeWritingAnything() throws IOException {
        Path folder = folder("folder");
        refused(() -> FolderSetup.perform(config, request(folder, folder.resolve("provider"))));
        refused(() -> FolderSetup.perform(config, request(folder, folder)));
        assertFalse(Files.exists(config));

        Path other = folder("other");
        Corpus.init(other, dir.resolve("disk/store")).close();
        register(other);
        Path disk = dir.resolve("disk");
        refused(() -> FolderSetup.perform(config, request(disk, dir.resolve("elsewhere"))));
        refused(() -> FolderSetup.performPeer(config, disk, Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE));
        refused(() -> FolderSetup.perform(config, request(folder, other.resolve("provider"))));

        // Taking an existing syncr folder on is checked against what its configuration says.
        Path nested = folder("nested");
        Corpus.init(nested, nested.resolve("provider")).close();
        refused(() -> FolderSetup.watch(config, nested, Optional.of(Corpus.PASSPHRASE.toCharArray()), Map.of()));
        assertDoesNotThrow(() -> FolderSetup.perform(config, request(folder, disk.resolve("store"))));
    }

    @Test
    void onlyTheFilesystemProviderIsOnThisMachine() throws IOException {
        Path folder = folder("folder");
        String path = folder.resolve("provider").toString();
        for (String provider : List.of("sftp", "ftp", "dropbox", "memory")) {
            assertDoesNotThrow(() ->
                    StorePlacement.requireApart(config, folder, provider, Map.of("root", path), Optional.empty()));
        }
    }

    @Test
    void aStoreThatCannotBeReachedDoesNotStopTheSetupOfAnotherFolder() throws IOException {
        Path other = folder("other");
        Corpus.init(other, dir.resolve("store")).close();
        relocate(other, Files.writeString(dir.resolve("file"), "x").resolve("gone"));
        register(other);
        assertDoesNotThrow(() -> StorePlacement.requireApart(config, dir.resolve("folder")));
        assertEquals(List.of(), StorePlacement.warnings(config));
    }

    @Test
    void aRelativeLocationIsRecordedAsThePlaceThatWasChecked() throws IOException {
        Path folder = folder("folder");
        Path here = Path.of("").toAbsolutePath();
        assumeTrue(here.getRoot().equals(dir.getRoot()), "no relative path to another drive");
        Path relative = here.relativize(dir.toRealPath().resolve("store"));
        Corpus.init(folder, relative).close();
        assertTrue(repository(folder).isAbsolute(), repository(folder).toString());
        assertTrue(Files.isDirectory(repository(folder)));
    }

    @Test
    void aFolderLeavesItsOwnRepositoryOut() throws IOException {
        Path folder = folder("folder");
        try (Workspace ws = Corpus.init(folder, folder.resolve("provider"))) {
            assertTrue(sync(ws).published());
            Set<String> published = tree(repository(folder));
            for (int pass = 0; pass < 3; pass++) assertEquals("NOTHING_TO_PUBLISH", sync(ws).state());
            assertEquals(published, tree(repository(folder)));
            Files.writeString(folder.resolve("new.txt"), "new");
            assertEquals(1, sync(ws).files());
        }
    }

    @Test
    void theRepositoryIsLeftOutHoweverItsLocationIsSpelled() throws IOException {
        Path folder = folder("folder");
        Files.createDirectories(folder.resolve("Provider"));
        assumeTrue(Files.exists(folder.resolve("pROVIDER")), "names differ by case here");
        try (Workspace ws = Corpus.init(folder, folder.resolve("pROVIDER"))) {
            sync(ws);
            assertEquals("NOTHING_TO_PUBLISH", sync(ws).state());
        }
    }

    @Test
    void objectsPublishedEarlierAreNeitherDeletedElsewhereNorHereUntilTheRepositoryMoves() throws IOException {
        Path a = folder("a");
        Path b = dir.resolve("b");
        Path store = dir.resolve("store");
        String tracked;
        Identifier id;
        // What the loop left behind: an object of the repository published as a file of the folder.
        try (Workspace wa = Corpus.init(a, store)) {
            id = wa.config().repoId();
            tracked = "provider/" + id.encoded() + "/meta/bootstrap";
            Files.createDirectories(a.resolve(tracked).getParent());
            Files.copy(store.resolve(id.encoded()).resolve("meta/bootstrap"), a.resolve(tracked));
            sync(wa);
        }
        try (Workspace wb = connect(b, store, id)) {
            sync(wb);
            assertTrue(Files.exists(b.resolve(tracked)));
        }
        try (var copies = Files.walk(a.resolve("provider"))) {
            for (Path copy : copies.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(copy);
        }
        Files.move(store, a.resolve("provider"));
        relocate(a, a.resolve("provider"));
        relocate(b, a.resolve("provider"));

        try (Workspace wa = Corpus.open(a)) {
            assertEquals("NOTHING_TO_PUBLISH", sync(wa).state(), "the published copies stay published");
        }
        try (Workspace wb = Corpus.open(b)) {
            sync(wb);
            assertTrue(Files.exists(b.resolve(tracked)));
            Files.delete(b.resolve(tracked));
            assertEquals(1, sync(wb).tombstones());
        }
        try (Workspace wa = Corpus.open(a)) {
            sync(wa);
            assertTrue(Files.exists(a.resolve(tracked)), "a deletion elsewhere does not reach into the repository");
            assertTrue(new Verifier(wa).verify().ok());
        }

        // The remedy: once the repository is elsewhere, its former place is an ordinary part of the folder.
        Files.move(a.resolve("provider"), store);
        relocate(a, store);
        relocate(b, store);
        try (Workspace wa = Corpus.open(a)) {
            assertTrue(sync(wa).tombstones() > 0);
            assertEquals("NOTHING_TO_PUBLISH", sync(wa).state());
        }
        try (Workspace wb = Corpus.open(b)) {
            for (int level = 0; level < 3; level++) sync(wb); // each pass removes the innermost empty directory
            assertFalse(Files.exists(b.resolve("provider")));
            assertTrue(Files.exists(b.resolve("document.txt")));
        }
    }

    @Test
    void aMisplacedRepositoryIsReportedAndTheFolderStaysHosted() throws Exception {
        Path folder = folder("folder");
        Corpus.init(folder, folder.resolve("provider")).close();
        register(folder);
        Path other = folder("other");
        try (Workspace ws = Corpus.init(other, folder.resolve("second"))) {
            sync(ws); // idle from here on, so that nothing in it moves while the other folder reads it
        }
        register(other);
        try (Daemon daemon =
                Daemon.start(config, Roots.load(config), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(30)));
            assertEquals(2, daemon.sessions().size(), "both folders are hosted as before");
            String status = String.join("\n", daemon.handle("status"));
            assertTrue(status.contains("WARNING: the storage location " + repository(folder)), status);
            assertTrue(status.contains("left out of synchronization"), status);
            assertTrue(status.contains("WARNING: the storage location " + repository(other)), status);
            assertTrue(status.contains("publishes the repository's objects as its own files"), status);
            RootSession session = daemon.session(folder).orElseThrow();
            session.syncNow();
            Set<String> published = tree(repository(folder));
            session.syncNow();
            assertEquals(published, tree(repository(folder)));
        }
    }

    @Test
    void theDaemonRefusesABackendAJoinAndAnAdoptionBeforeTouchingAnything() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "direct P2P needs POSIX owner-only permissions");
        Path peer = folder("peer");
        FolderSetup.performPeer(config, peer, Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE);
        register(peer);
        Path other = folder("other");
        Corpus.init(other, dir.resolve("disk/store")).close();
        register(other);
        Path disk = dir.resolve("disk");
        try (Daemon daemon =
                Daemon.start(config, Roots.load(config), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(30)));
            for (Path location : List.of(peer.resolve("provider"), other.resolve("provider"))) {
                String reply = daemon.handle("peer-backend " + peer + "\tfilesystem\t\t\troot="
                                + URLEncoder.encode(location.toString(), StandardCharsets.UTF_8))
                        .getFirst();
                assertTrue(reply.startsWith("ERROR the storage location " + location), reply);
                assertFalse(Files.exists(location));
            }
            assertFalse(Config.load(peer).hasBackend());
            String join = daemon.handle("peer-join 127.0.0.1:1\t" + "ab".repeat(32) + "\t" + "cd".repeat(16) + "\t"
                            + pass + "\t" + disk)
                    .getFirst();
            assertTrue(join.startsWith("ERROR") && join.contains("storage location"), join);
            String adoption = assertThrows(
                            EngineException.class,
                            () -> daemon.adoptNearby(
                                    disk, "not reached", "127.0.0.1:1", Corpus.PASSPHRASE.toCharArray()))
                    .getMessage();
            assertTrue(adoption.contains("storage location"), adoption);
            assertEquals(2, daemon.sessions().size());
        }
        assertFalse(Files.exists(Config.stateDirectory(disk)));
    }

    @Test
    void aFolderDoesNotSwitchToARepositoryInsideASynchronizedFolder() throws IOException {
        Path folder = folder("folder");
        Path place = dir.resolve("place");
        Identifier before;
        try (Workspace ws = Corpus.init(folder, place.resolve("store"))) {
            before = ws.config().repoId();
            sync(ws);
            new Recreation(ws)
                    .recreate(
                            config,
                            "new passphrase".toCharArray(),
                            Corpus.SIZE,
                            false,
                            Providers.discover(),
                            Credentials.none());
        }
        // Registered by an earlier version around the location both repositories share.
        register(place);
        Set<String> tree = tree(dir);
        String message = assertThrows(
                        EngineException.class,
                        () -> Recreation.switchFolder(
                                config,
                                folder,
                                Corpus.PASSPHRASE.toCharArray(),
                                "new passphrase".toCharArray(),
                                Providers.discover(),
                                Credentials.none()))
                .getMessage();
        assertTrue(message.contains("storage location") && message.contains(place.toString()), message);
        assertEquals(before, Config.load(folder).repoId());
        assertEquals(tree, tree(dir), "no acknowledgment was written and the state was not set aside");

        String again = assertThrows(EngineException.class, () -> {
                    try (Workspace ws = Corpus.init(folder("late"), place.resolve("store"))) {
                        new Recreation(ws)
                                .recreate(
                                        config,
                                        "new passphrase".toCharArray(),
                                        Corpus.SIZE,
                                        false,
                                        Providers.discover(),
                                        Credentials.none());
                    }
                })
                .getMessage();
        assertTrue(again.contains(place.toString()), again);
    }
}
