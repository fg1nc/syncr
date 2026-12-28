package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.state.h2.Migrator;
import io.fginc.syncr.state.h2.StateException;
import io.fginc.syncr.state.h2.StateStore;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.DriverManager;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalFormatCompatibilityTest {
    @TempDir
    Path directory;

    private Config configuration() {
        return new Config(
                Identifier.parse("aaaaaaaaaaaaaaaaaaaaaaaaaa"),
                Corpus.SIZE,
                "filesystem",
                Map.of("root", directory.resolve("remote").toString()));
    }

    @Test
    void legacyConfigurationAndRegistryLoadWithoutRewritingAndRoundTripWithVersions() throws Exception {
        Path root = directory.resolve("folder");
        Config expected = configuration();
        expected.save(root);
        Path file = Config.file(root);
        String legacy = Files.readString(file).replaceAll("(?m)^formatVersion=1\\R", "");
        Files.writeString(file, legacy);
        assertEquals(expected, Config.load(root));
        assertEquals(legacy, Files.readString(file));
        assertFalse(Files.exists(Config.stateDirectory(root).resolve("state.mv.db")));
        expected.save(root);
        assertTrue(Files.readString(file).contains("formatVersion=1"));

        Path registryDir = Files.createDirectory(directory.resolve("registry"));
        Path registry = registryDir.resolve(Roots.FILE_NAME);
        String legacyRegistry = "root.0.path=" + propertyPath(root) + "\nroot.0.passphraseFile="
                + propertyPath(directory.resolve("passphrase")) + "\n";
        Files.writeString(registry, legacyRegistry);
        Roots roots = Roots.load(registryDir);
        assertEquals(legacyRegistry, Files.readString(registry));
        assertEquals(root, roots.entries().getFirst().root());
        assertEquals(
                Optional.of(directory.resolve("passphrase")),
                roots.entries().getFirst().passphraseFile());
        roots.save();
        assertTrue(Files.readString(registry).contains("formatVersion=1"));
        assertEquals(roots.entries(), Roots.load(registryDir).entries());
    }

    @Test
    void futureConfigurationRefusesLoadsAndSavesBeforePermissionOrFileChanges() throws Exception {
        Path root = directory.resolve("folder");
        Config config = configuration();
        config.save(root);
        // Version two is a root that keeps retained history beside a backend, which this release
        // understands; three is the next one it does not.
        Files.writeString(Config.file(root), "formatVersion=3\nfutureField=keep me\n");
        widen(Config.stateDirectory(root));
        Map<Path, Snapshot> before = snapshot(directory);
        EngineException error = assertThrows(EngineException.class, () -> Config.load(root));
        assertTrue(error.getMessage().contains("unsupported local format version 3"), error.getMessage());
        assertThrows(EngineException.class, () -> config.save(root));
        assertThrows(EngineException.class, () -> config.saveFile(Config.file(root)));
        assertUnchanged(before, snapshot(directory));
    }

    @Test
    void futureRegistryRefusesLoadEnsureAndStaleSavesBeforeChangingAnything() throws Exception {
        Path registryDir = Files.createDirectory(directory.resolve("registry"));
        Roots roots = Roots.load(registryDir);
        roots.put(new Roots.Entry(directory.resolve("folder"), Optional.empty(), Optional.empty()));
        roots.save();
        Files.writeString(registryDir.resolve(Roots.FILE_NAME), "formatVersion=2\nfutureRoot=keep me\n");
        widen(registryDir);
        Map<Path, Snapshot> before = snapshot(directory);
        assertThrows(EngineException.class, () -> Roots.load(registryDir));
        assertThrows(EngineException.class, () -> Roots.ensureConfigDirectory(registryDir));
        assertThrows(EngineException.class, roots::save);
        assertUnchanged(before, snapshot(directory));
    }

    @Test
    void newerDatabaseIsRefusedBeforeWorkspacePermissionsProviderOrSecretWrites() throws Exception {
        Path root = directory.resolve("folder");
        configuration().save(root);
        Path state = Config.stateDirectory(root);
        try (StateStore store = StateStore.open(state)) {
            store.transaction(tx -> tx.reserve());
        }
        try (var connection = DriverManager.getConnection("jdbc:h2:file:" + state.resolve("state"), "sa", "");
                var statement = connection.createStatement()) {
            statement.execute(
                    "INSERT INTO schema_version (version, script) VALUES (" + (Migrator.LATEST + 1) + ", 'future')");
        }
        widen(state);
        Path registryDir = directory.resolve("registry");
        Map<Path, Snapshot> before = snapshot(directory);
        assertThrows(StateException.class, () -> Config.load(root));
        assertThrows(StateException.class, () -> configuration().save(root));
        assertThrows(StateException.class, () -> Workspace.open(root, new char[0], Providers.discover()));
        assertThrows(
                StateException.class,
                () -> FolderSetup.watch(
                        registryDir, root, Optional.of(new char[] {'x'}), Map.of("password", "new secret")));
        assertThrows(StateException.class, () -> FolderSetup.updatePassphrase(registryDir, root, new char[] {'x'}));
        assertUnchanged(before, snapshot(directory));
    }

    @Test
    void aFutureRegistryStopsSetupBeforeCreatingAFolderOrSecrets() throws Exception {
        Path registryDir = Files.createDirectory(directory.resolve("registry"));
        Files.writeString(registryDir.resolve(Roots.FILE_NAME), "formatVersion=2\n");
        widen(registryDir);
        Map<Path, Snapshot> before = snapshot(directory);
        FolderSetup.Request request = new FolderSetup.Request(
                directory.resolve("folder"),
                "memory",
                Map.of("store", "upgrade-test"),
                Map.of(),
                new char[] {'x'},
                Optional.empty(),
                Corpus.SIZE);
        assertThrows(EngineException.class, () -> FolderSetup.perform(registryDir, request));
        assertUnchanged(before, snapshot(directory));
    }

    @Test
    void malformedAndNegativePropertyVersionsAreRejected() throws Exception {
        Path root = directory.resolve("folder");
        configuration().save(root);
        for (String version : new String[] {"-1", "garbled"}) {
            Files.writeString(Config.file(root), "formatVersion=" + version + "\n");
            assertThrows(EngineException.class, () -> Config.load(root));
        }
    }

    private static void widen(Path path) throws IOException {
        if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    private static String propertyPath(Path path) {
        return path.toString().replace("\\", "\\\\");
    }

    private record Snapshot(byte[] bytes, java.nio.file.attribute.FileTime modified, Object permissions) {}

    private static Map<Path, Snapshot> snapshot(Path directory) throws IOException {
        Map<Path, Snapshot> result = new LinkedHashMap<>();
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.toList()) {
                result.put(
                        directory.relativize(path),
                        new Snapshot(
                                Files.isDirectory(path) ? new byte[0] : Files.readAllBytes(path),
                                Files.getLastModifiedTime(path),
                                path.getFileSystem()
                                                .supportedFileAttributeViews()
                                                .contains("posix")
                                        ? Files.getPosixFilePermissions(path)
                                        : "unsupported"));
            }
        }
        return result;
    }

    private static void assertUnchanged(Map<Path, Snapshot> before, Map<Path, Snapshot> after) {
        assertEquals(before.keySet(), after.keySet());
        before.forEach((path, original) -> {
            Snapshot current = after.get(path);
            assertArrayEquals(original.bytes(), current.bytes(), path.toString());
            assertEquals(original.modified(), current.modified(), path.toString());
            assertEquals(original.permissions(), current.permissions(), path.toString());
        });
    }
}
