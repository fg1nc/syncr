package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.fginc.syncr.engine.Config;
import io.fginc.syncr.engine.Invite;
import io.fginc.syncr.engine.Roots;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A repository never lies in a folder syncr publishes, whichever of the two is set up first. */
class StorePlacementCliTest {

    private static final String REPOSITORY = "aaaaaaaaaaaaaaaaaaaaaaaaaa";

    @TempDir
    Path dir;

    private String previousConfig;
    private Path root;
    private Path store;
    private String pass;

    private record Result(int exit, String out, String err) {}

    @BeforeEach
    void isolate() throws IOException {
        previousConfig = System.getProperty("syncr.config");
        System.setProperty("syncr.config", dir.resolve("config").toString());
        root = Files.createDirectory(dir.resolve("root"));
        Files.writeString(root.resolve("document.txt"), "abc");
        store = dir.resolve("store");
        pass = Files.writeString(dir.resolve("pass"), "disposable synthetic passphrase")
                .toString();
    }

    @AfterEach
    void restore() {
        if (previousConfig == null) System.clearProperty("syncr.config");
        else System.setProperty("syncr.config", previousConfig);
    }

    private static Result run(String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        int exit = SyncrCli.commandLine()
                .setOut(new PrintWriter(out))
                .setErr(new PrintWriter(err))
                .execute(args);
        return new Result(exit, out.toString(), err.toString());
    }

    private static Result ok(String... args) {
        Result result = run(args);
        assertEquals(Exit.OK, result.exit(), result.err());
        return result;
    }

    private Set<String> tree(Path base) throws IOException {
        try (var files = Files.walk(base)) {
            return files.map(f -> base.relativize(f).toString()).collect(Collectors.toCollection(TreeSet::new));
        }
    }

    /** Refused with the location and a remedy named, and nothing created, moved or registered. */
    private String refused(Path location, String... args) throws IOException {
        Set<String> before = tree(dir);
        List<Roots.Entry> registered = Roots.load(dir.resolve("config")).entries();
        Result result = run(args);
        assertNotEquals(Exit.OK, result.exit(), String.join(" ", args) + "\n" + result.out());
        assertTrue(result.err().contains("storage location " + location), result.err());
        assertTrue(result.err().contains("Choose") || result.err().contains("provider.root"), result.err());
        assertTrue(result.err().contains("Nothing was changed"), result.err());
        assertEquals(before, tree(dir), String.join(" ", args));
        assertEquals(registered, Roots.load(dir.resolve("config")).entries());
        return result.err();
    }

    private String[] init(Path folder, Path location) {
        return new String[] {
            "init",
            folder.toString(),
            "--backend",
            "filesystem",
            "--location",
            location.toString(),
            "--object-size",
            "262144",
            "--passphrase-file",
            pass
        };
    }

    private String[] connect(Path folder, Path location, String repository) {
        return new String[] {
            "connect",
            folder.toString(),
            "--backend",
            "filesystem",
            "--location",
            location.toString(),
            "--repository",
            repository,
            "--passphrase-file",
            pass
        };
    }

    private Result sync(Path folder) {
        return ok("sync", "--folder", folder.toString(), "--passphrase-file", pass);
    }

    private static Path link(Path at, Path target) {
        try {
            return Files.createSymbolicLink(at, target);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "symbolic links unavailable");
            throw new IllegalStateException(e);
        }
    }

    /** What an earlier version accepted: the repository moves into the folder and the configuration follows it. */
    private Path moveStoreInto(Path folder) throws IOException {
        Path inside = folder.resolve("provider");
        Files.move(store, inside);
        relocate(folder, inside);
        return inside.resolve(Config.load(folder).repoId().encoded());
    }

    private static void relocate(Path folder, Path location) {
        Config config = Config.load(folder);
        new Config(
                        config.repoId(),
                        config.size(),
                        config.providerId(),
                        Map.of(
                                "root",
                                location.resolve(config.repoId().encoded()).toString()))
                .save(folder);
    }

    @Test
    void initRefusesAStoreInOrAtTheFolder() throws IOException {
        for (Path location : List.of(root.resolve("provider"), root.resolve("not/there/yet"), root)) {
            refused(location, init(root, location));
        }
        // A folder that does not exist yet is compared by name.
        Path unborn = dir.resolve("unborn");
        refused(unborn.resolve("provider"), init(unborn, unborn.resolve("provider")));
        assertFalse(Files.exists(unborn));
    }

    @Test
    void aValidSiblingPublishesOnceAndThenStaysIdle() throws IOException {
        // The name starts like the folder's, and the location encloses nothing it should not.
        for (Path location : List.of(dir.resolve("root-store"), dir.resolve("deep/er/store"))) {
            Path folder = Files.createDirectory(dir.resolve("folder-" + location.getFileName()));
            Files.writeString(folder.resolve("document.txt"), "abc");
            ok(init(folder, location));
            sync(folder);
            Set<String> published = tree(location);
            assertTrue(published.stream().anyMatch(name -> name.contains("commits")), published.toString());
            sync(folder);
            sync(folder);
            assertEquals(published, tree(location), "an idle pass publishes nothing");
        }
    }

    @Test
    void aFolderBesideItsRepositoryInTheSameLocationIsValid() throws IOException {
        Path disk = Files.createDirectory(dir.resolve("disk"));
        Path folder = Files.createDirectory(disk.resolve("notes"));
        Files.writeString(folder.resolve("document.txt"), "abc");
        ok(init(folder, disk));
        sync(folder);
        Set<String> published = tree(disk);
        sync(folder);
        assertEquals(published, tree(disk));
    }

    @Test
    void aLinkHidesNeitherTheStoreNorTheFolder() throws IOException {
        Path alias = link(dir.resolve("alias"), root);
        refused(alias.resolve("provider"), init(root, alias.resolve("provider")));
        refused(root.resolve("provider"), init(alias, root.resolve("provider")));
        Path dangling = link(dir.resolve("dangling"), root.resolve("later"));
        refused(dangling, init(root, dangling));

        // A link in the folder that leads out of it is not followed by a scan, so this one is harmless.
        Path outward = link(root.resolve("outward"), Files.createDirectory(store));
        ok(init(root, outward));
        sync(root);
        Set<String> published = tree(store);
        sync(root);
        assertEquals(published, tree(store));
    }

    @Test
    void aStoreInAnotherRegisteredFolderIsRefused() throws IOException {
        ok(init(root, store));
        Path second = Files.createDirectory(dir.resolve("second"));
        refused(root.resolve("provider"), init(second, root.resolve("provider")));
        refused(root, connect(second, root, REPOSITORY));

        // Unregistered, the folder still tells by its own state.
        ok("daemon", "remove", root.toString());
        refused(root.resolve("provider"), init(second, root.resolve("provider")));
    }

    @Test
    void aNewFolderMayNotEncloseOrEnterAnExistingStore() throws IOException {
        ok(init(root, dir.resolve("disk/store")));
        sync(root);
        Path repository =
                dir.resolve("disk/store").resolve(Config.load(root).repoId().encoded());
        for (Path folder : List.of(dir.resolve("disk"), dir.resolve("disk/store"), repository)) {
            String message = refused(repository, init(folder, dir.resolve("elsewhere")));
            assertTrue(message.contains(folder + " contains the") && message.contains(root.toString()), message);
            refused(repository, "peer", "init", folder.toString(), "--passphrase-file", pass);
        }
        Path within = repository.resolve("commits");
        assertTrue(refused(repository, init(within, dir.resolve("elsewhere"))).contains(within + " is inside"));
        refused(
                repository,
                "peer",
                "enroll",
                within.toString(),
                "--repository",
                "ab".repeat(16),
                "--object-size",
                "262144",
                "--epoch",
                "1",
                "--bootstrap-hash",
                "cd".repeat(32));
        refused(
                repository,
                "peer",
                "join",
                dir.resolve("disk").toString(),
                "--address",
                "127.0.0.1:1",
                "--peer-device",
                "ab".repeat(32),
                "--peer-actor",
                "cd".repeat(16),
                "--passphrase-file",
                pass);
        // The same without a registration to go by: joining says which repository it is.
        ok("daemon", "remove", root.toString());
        refused(
                dir.resolve("disk/store"),
                connect(
                        within,
                        dir.resolve("disk/store"),
                        repository.getFileName().toString()));
    }

    @Test
    void connectChecksTheLocationAnInviteCarries() throws IOException {
        Path location = root.resolve("provider");
        refused(location, connect(root, location, REPOSITORY));
        String invite =
                new Invite("filesystem", Map.of("root", location.toString()), REPOSITORY, Optional.empty()).encode();
        refused(location, "connect", root.toString(), "--invite", invite, "--passphrase-file", pass);
    }

    @Test
    void aBackendAttachedToAPeerFolderIsChecked() throws IOException {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "direct P2P needs POSIX owner-only permissions");
        ok("peer", "init", root.toString(), "--passphrase-file", pass);
        List<String> attach = new ArrayList<>(
                List.of("peer", "backend", "--folder", root.toString(), "--backend", "filesystem", "--location"));
        List<String> inside = new ArrayList<>(attach);
        inside.addAll(List.of(root.resolve("provider").toString(), "--passphrase-file", pass));
        refused(root.resolve("provider"), inside.toArray(String[]::new));
        assertFalse(Config.load(root).hasBackend());
        List<String> beside = new ArrayList<>(attach);
        beside.addAll(List.of(store.toString(), "--passphrase-file", pass));
        ok(beside.toArray(String[]::new));
    }

    @Test
    void registrationAndRebuildCheckTheRecordedLocation() throws IOException {
        ok(init(root, store));
        sync(root);
        Path kit = dir.resolve("kit");
        ok("repo", "kit", "--folder", root.toString(), "--into", kit.toString());
        Path repository = Path.of(Config.load(root).providerConfig().get("root"));

        refused(repository, "repo", "rebuild", store.toString(), "--kit", kit.toString(), "--passphrase-file", pass);

        ok("daemon", "remove", root.toString());
        Path inside = moveStoreInto(root);
        refused(inside, "daemon", "add", root.toString(), "--passphrase-file", pass);
        refused(inside, "repo", "rebuild", root.toString(), "--force", "--passphrase-file", pass);
    }

    @Test
    void aFolderSetUpBeforeTheRuleKeepsSyncingWithoutPublishingItsStore() throws IOException {
        ok(init(root, store));
        sync(root);
        Path repository = moveStoreInto(root);

        Files.writeString(root.resolve("later.txt"), "still synchronized");
        Result first = sync(root);
        assertTrue(first.err().contains("WARNING: the storage location " + repository), first.err());
        assertTrue(first.err().contains("provider.root"), first.err());
        Set<String> published = tree(repository);
        sync(root);
        sync(root);
        assertEquals(published, tree(repository), "the loop has stopped");

        Path second = dir.resolve("second");
        String message = refused(
                root.resolve("provider"),
                connect(
                        second,
                        root.resolve("provider"),
                        repository.getFileName().toString()));
        assertTrue(message.contains(root.toString()), message);
        refused(
                root.resolve("provider"),
                "repo",
                "recreate",
                "--folder",
                root.toString(),
                "--passphrase-file",
                pass,
                "--same-passphrase");

        // The remedy it names.
        Files.move(root.resolve("provider"), store);
        relocate(root, store);
        assertEquals("", sync(root).err());
        Path restored = dir.resolve("restored");
        ok("restore", "--folder", root.toString(), "--passphrase-file", pass, "--into", restored.toString());
        Set<String> files = tree(restored);
        assertTrue(files.contains("document.txt") && files.contains("later.txt"), files.toString());
        assertTrue(
                files.stream()
                        .noneMatch(
                                name -> name.contains(repository.getFileName().toString())),
                files.toString());
    }
}
