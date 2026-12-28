package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.engine.SecretPlacement.Kind;
import io.fginc.syncr.engine.SecretPlacement.Secret;
import io.fginc.syncr.engine.peer.RelayConfiguration;
import io.fginc.syncr.engine.peer.RelayRoutes;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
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

class SecretPlacementTest {

    /** A Unix-domain socket path is short-limited, so the tree lives under /tmp when it exists. */
    private Path dir;

    private Path config;

    @BeforeEach
    void create() throws IOException {
        Path base =
                Files.isDirectory(Path.of("/tmp")) ? Path.of("/tmp") : Path.of(System.getProperty("java.io.tmpdir"));
        dir = Files.createTempDirectory(base, "syncr-secrets-");
        config = dir.resolve("config");
    }

    @AfterEach
    void delete() throws IOException {
        try (var files = Files.walk(dir)) {
            for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
        }
    }

    private Path root(String name) throws IOException {
        Path root = Files.createDirectories(dir.resolve(name));
        Workspace.init(
                        root,
                        "memory",
                        Map.of("store", "placement-" + dir.getFileName() + name),
                        Corpus.PASSPHRASE.toCharArray(),
                        Corpus.SIZE,
                        Providers.discover())
                .close();
        return root;
    }

    private Path secret(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        return Files.writeString(file, Corpus.PASSPHRASE + "\n");
    }

    /** What an earlier version accepted: the registry is written without any check. */
    private void register(Path root, Path passphrase, Path credentials) throws IOException {
        Roots roots = Roots.load(config);
        roots.put(new Roots.Entry(root, Optional.ofNullable(passphrase), Optional.ofNullable(credentials)));
        roots.save();
    }

    private Set<String> tree() throws IOException {
        try (var files = Files.walk(dir)) {
            return files.map(f -> dir.relativize(f).toString()).collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private String refused(org.junit.jupiter.api.function.Executable setup) throws IOException {
        Set<String> before = tree();
        String message = assertThrows(EngineException.class, setup).getMessage();
        assertEquals(before, tree(), "a refused setup leaves no trace");
        assertFalse(message.contains(Corpus.PASSPHRASE), message);
        return message;
    }

    private FolderSetup.Request request(Path folder, String provider, Map<String, String> providerConfig) {
        return new FolderSetup.Request(
                folder,
                provider,
                providerConfig,
                Map.of(),
                Corpus.PASSPHRASE.toCharArray(),
                Optional.empty(),
                Corpus.SIZE);
    }

    @Test
    void aNamedSecretIsRefusedInTheNewFolderAndInARegisteredOne() throws IOException {
        Path registered = root("registered");
        register(registered, secret(dir.resolve("keys/pass")), null);
        Path folder = Files.createDirectory(dir.resolve("folder"));
        for (Path root : List.of(folder, registered)) {
            Path file = secret(root.resolve("sub/secret"));
            for (Secret named : List.of(
                    new Secret(Kind.PASSPHRASE, file),
                    new Secret(Kind.CREDENTIALS, file),
                    new Secret(Kind.PRIVATE_KEY, file))) {
                String message = refused(() -> SecretPlacement.requireOutside(config, folder, List.of(named)));
                assertTrue(message.contains(file.toString()) && message.contains(root.toString()), message);
                assertTrue(message.contains("Move it outside"), message);
            }
        }
        Path beside = secret(dir.resolve("folder-secrets/pass"));
        assertDoesNotThrow(() -> SecretPlacement.requireOutside(
                config, folder, List.of(new Secret(Kind.PASSPHRASE, beside), new Secret(Kind.CREDENTIALS, beside))));
    }

    @Test
    void aNewFolderMayNotEncloseASecretAnotherFolderUses() throws IOException {
        Path other = root("other");
        register(other, secret(dir.resolve("keys/pass/file")), secret(dir.resolve("keys/creds/file")));
        for (String kind : List.of("pass", "creds")) {
            Path enclosing = dir.resolve("keys").resolve(kind);
            String message = refused(() -> FolderSetup.perform(
                    config, request(enclosing, "memory", Map.of("store", "enclosing-" + dir.getFileName()))));
            assertTrue(message.contains(enclosing.resolve("file").toString()), message);
            assertTrue(message.contains("syncr daemon add " + other), message);
            refused(() -> FolderSetup.performPeer(config, enclosing, Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE));
        }
    }

    @Test
    void aNewFolderMayNotEncloseAPrivateKeyOrTheInterfacePassword() throws IOException {
        Path other = root("other");
        Path key = secret(dir.resolve("ssh/id"));
        Config created = Config.load(other);
        new Config(
                        created.repoId(),
                        created.size(),
                        "sftp",
                        Map.of("host", "h", "user", "u", "root", "/r", "identity", key.toString()))
                .save(other);
        register(other, secret(dir.resolve("keys/pass")), null);
        String message = refused(() -> SecretPlacement.requireOutside(config, dir.resolve("ssh"), List.of()));
        assertTrue(message.contains(key.toString()) && message.contains("provider.identity"), message);

        DaemonConfig.load(config).uiPasswordFile(secret(dir.resolve("ui/pass"))).save();
        assertTrue(refused(() -> SecretPlacement.requireOutside(config, dir.resolve("ui"), List.of()))
                .contains("ui.passwordFile"));
    }

    @Test
    void theAddFolderFlowRefusesAKeyInsideTheFolderBeforeWritingAnything() throws IOException {
        Path folder = Files.createDirectory(dir.resolve("folder"));
        Path key = secret(folder.resolve("id"));
        String message = refused(() -> FolderSetup.perform(
                config,
                request(
                        folder,
                        "sftp",
                        Map.of("host", "127.0.0.1", "user", "u", "root", "/r", "identity", key.toString()))));
        assertTrue(message.contains("private key " + key), message);
    }

    @Test
    void theConfigurationDirectoryMayNotLieInAnyRegisteredFolder() throws IOException {
        Path registered = root("registered");
        config = registered.resolve("config");
        register(registered, secret(dir.resolve("keys/pass")), null);
        Path folder = Files.createDirectory(dir.resolve("folder"));
        String message = refused(() -> FolderSetup.perform(config, request(folder, "memory", Map.of("store", "x"))));
        assertTrue(message.contains("configuration directory") && message.contains("SYNCR_CONFIG"), message);

        // Another configuration directory has no record of the folder; its own state tells.
        Path elsewhere = registered.resolve("second-config");
        refused(() -> FolderSetup.perform(elsewhere, request(folder, "memory", Map.of("store", "x"))));
    }

    @Test
    void aFolderThatCannotBeReachedDoesNotStopTheSetupOfAnother() throws IOException {
        Path file = Files.writeString(dir.resolve("file"), "x");
        register(file.resolve("gone"), dir.resolve("file/pass"), null);
        assertDoesNotThrow(() -> SecretPlacement.requireOutside(config, dir.resolve("folder"), List.of()));
    }

    @Test
    void onlyAFileAlreadyInUseIsStillReadFromASynchronizedFolder() throws IOException {
        Path registered = root("registered");
        Path used = secret(registered.resolve("pass"));
        Path other = secret(registered.resolve("other"));
        register(registered, used, null);
        assertDoesNotThrow(() -> SecretPlacement.requireReadable(config, SecretPlacement.named(used, null)));
        refused(() -> SecretPlacement.requireReadable(config, SecretPlacement.named(other, null)));
    }

    @Test
    void anExistingMisplacedSecretIsReportedAndTheFolderStaysHosted() throws Exception {
        Path root = root("root");
        Path misplaced = secret(root.resolve("pass"));
        register(root, misplaced, null);
        List<String> notes = new java.util.concurrent.CopyOnWriteArrayList<>();
        RootSession.Listener listener = new RootSession.Listener() {
            @Override
            public void published(Workspace ws, Publisher.Outcome outcome) {}

            @Override
            public void pulled(Workspace ws, Indexer.PollReport poll, Applier.Report applied) {}

            @Override
            public void note(Workspace ws, String note) {
                notes.add(note);
            }
        };
        try (Daemon daemon = Daemon.start(config, Roots.load(config), Daemon.PassphraseSource.NONE, listener)) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(30)));
            assertEquals(1, daemon.sessions().size(), "the folder is hosted as before");
            assertTrue(Files.exists(misplaced));
            String status = String.join("\n", daemon.handle("status"));
            assertTrue(status.contains("WARNING: the passphrase file " + misplaced), status);
            assertTrue(status.contains("new passphrase"), status);
            assertFalse(status.contains(Corpus.PASSPHRASE), status);
            assertTrue(String.join("", daemon.handle("status-json")).contains("\"warnings\":[\"WARNING"));
            assertEquals(1, notes.stream().filter(n -> n.startsWith("WARNING")).count(), notes.toString());

            // The remedy it names: move the file, register the new place, and it is quiet for good.
            Path moved = dir.resolve("moved");
            Files.move(misplaced, moved);
            register(root, moved, null);
            assertTrue(daemon.handle("add " + root).getFirst().startsWith("OK"));
            assertFalse(String.join("\n", daemon.handle("status")).contains("WARNING"));
            daemon.addRoot(new Roots.Entry(root("second"), Optional.of(moved), Optional.empty()));
            assertEquals(
                    Optional.of(moved),
                    Roots.load(config).find(root).orElseThrow().passphraseFile(),
                    "a later save by the daemon keeps the new place");
        }
    }

    @Test
    void theDaemonRefusesAPeerJoinABackendAndAnAdoptionBeforeTouchingAnything() throws Exception {
        Path root = root("root");
        register(root, secret(dir.resolve("keys/pass")), null);
        Path inside = secret(root.resolve("inside"));
        Path folder = Files.createDirectory(dir.resolve("folder"));
        Path own = secret(folder.resolve("own"));
        try (Daemon daemon =
                Daemon.start(config, Roots.load(config), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(30)));
            String peer = "peer-join 127.0.0.1:1\t" + "ab".repeat(32) + "\t" + "cd".repeat(16) + "\t";
            for (Path file : List.of(inside, own)) {
                String reply = daemon.handle(peer + file + "\t" + folder).getFirst();
                assertTrue(reply.startsWith("ERROR the passphrase file " + file), reply);
            }
            String backend = daemon.handle("peer-backend " + root + "\tfilesystem\t" + inside + "\t\troot=x")
                    .getFirst();
            assertTrue(backend.startsWith("ERROR the passphrase file"), backend);
            String credentials = daemon.handle("peer-backend " + root + "\tfilesystem\t\t" + inside + "\troot=x")
                    .getFirst();
            assertTrue(credentials.startsWith("ERROR the credentials file"), credentials);
            String key = daemon.handle("peer-backend " + root + "\tsftp\t\t\tidentity="
                            + java.net.URLEncoder.encode(inside.toString(), java.nio.charset.StandardCharsets.UTF_8))
                    .getFirst();
            assertTrue(key.startsWith("ERROR the private key"), key);
            assertEquals(1, daemon.sessions().size());

            String adoption = assertThrows(
                            EngineException.class,
                            () -> daemon.adoptNearby(
                                    dir.resolve("keys"), "not reached", "127.0.0.1:1", Corpus.PASSPHRASE.toCharArray()))
                    .getMessage();
            assertTrue(adoption.contains(dir.resolve("keys/pass").toString()), adoption);
            assertFalse(Files.exists(Config.stateDirectory(dir.resolve("keys"))));
        }
        assertFalse(Files.exists(Config.stateDirectory(folder)));
    }

    @Test
    void aRelayCredentialIsNotImportedFromASynchronizedFolder() throws IOException {
        Path root = root("root");
        register(root, secret(dir.resolve("keys/pass")), null);
        Path credential = secret(root.resolve("relay.credential"));
        String message = refused(() -> RelayRoutes.admit(
                config, "ab".repeat(16), "cd".repeat(32), "ef".repeat(32), "127.0.0.1", 1, credential, null));
        assertTrue(message.contains("relay credential " + credential), message);
        assertFalse(Files.exists(RelayConfiguration.directory(config)));
    }
}
