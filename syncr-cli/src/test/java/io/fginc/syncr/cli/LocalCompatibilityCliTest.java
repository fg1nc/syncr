package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.Config;
import io.fginc.syncr.engine.Roots;
import io.fginc.syncr.state.h2.Migrator;
import io.fginc.syncr.state.h2.StateStore;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.DriverManager;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalCompatibilityCliTest {
    @TempDir
    Path directory;

    private String previousConfig;
    private Path configDirectory;

    @BeforeEach
    void useIsolatedRegistry() throws IOException {
        previousConfig = System.getProperty("syncr.config");
        configDirectory = Files.createDirectory(directory.resolve("config"));
        System.setProperty("syncr.config", configDirectory.toString());
    }

    @AfterEach
    void restoreRegistryLocation() {
        if (previousConfig == null) {
            System.clearProperty("syncr.config");
        } else {
            System.setProperty("syncr.config", previousConfig);
        }
    }

    private record Result(int exit, String error) {}

    private static Result run(String... arguments) {
        StringWriter errors = new StringWriter();
        int exit = SyncrCli.commandLine()
                .setOut(new PrintWriter(new StringWriter()))
                .setErr(new PrintWriter(errors))
                .execute(arguments);
        return new Result(exit, errors.toString());
    }

    @Test
    void forcedBackendRebuildCannotMoveAPeerRetainedStoreAside() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                directory.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path root = directory.resolve("peer-root");
        try (var workspace = io.fginc.syncr.engine.Workspace.initPeer(
                root, "test passphrase".toCharArray(), new WireSize(WireSize.MIN))) {
            Files.writeString(root.resolve("important.txt"), "captured offline");
            new io.fginc.syncr.engine.Publisher(workspace).publish();
        }
        byte[] before = Files.readAllBytes(Config.stateDirectory(root).resolve("retained/generation"));
        Result result = run("repo", "rebuild", root.toString(), "--force");
        assertEquals(Exit.FAILURE, result.exit());
        assertTrue(result.error().contains("existing state preserved"));
        assertArrayEquals(before, Files.readAllBytes(Config.stateDirectory(root).resolve("retained/generation")));
        try (var paths = Files.list(root)) {
            assertTrue(paths.noneMatch(p -> p.getFileName().toString().startsWith(".syncr.broken")));
        }
    }

    @Test
    void initAndConnectRefuseANewerRegistryBeforeCreatingAnyLocalOrRemoteState() throws Exception {
        Files.writeString(configDirectory.resolve(Roots.FILE_NAME), "formatVersion=2\nfutureField=keep me\n");
        Path passphrase = directory.resolve("passphrase");
        Files.writeString(passphrase, "upgrade test passphrase\n");
        Map<Path, Snapshot> before = snapshot();
        Result init = run(
                "init",
                directory.resolve("new-root").toString(),
                "--backend",
                "filesystem",
                "--location",
                directory.resolve("remote").toString(),
                "--passphrase-file",
                passphrase.toString());
        assertEquals(Exit.FAILURE, init.exit(), init.error());
        assertTrue(init.error().contains("unsupported local format version 2"), init.error());
        Result connect = run(
                "connect",
                directory.resolve("connected-root").toString(),
                "--backend",
                "filesystem",
                "--location",
                directory.resolve("remote").toString(),
                "--repository",
                "aaaaaaaaaaaaaaaaaaaaaaaaaa",
                "--passphrase-file",
                passphrase.toString());
        assertEquals(Exit.FAILURE, connect.exit(), connect.error());
        assertTrue(connect.error().contains("unsupported local format version 2"), connect.error());
        assertUnchanged(before, snapshot());
    }

    @Test
    void daemonAddRefusesANewerRootConfigurationBeforeWritingTheRegistry() throws Exception {
        Path root = directory.resolve("root");
        Path state = Files.createDirectories(Config.stateDirectory(root));
        // Two is the hybrid root this release understands; three is a version it does not.
        Files.writeString(state.resolve("config.properties"), "formatVersion=3\nfutureField=keep me\n");
        Map<Path, Snapshot> before = snapshot();
        Result result = run("daemon", "add", root.toString());
        assertEquals(Exit.FAILURE, result.exit(), result.error());
        assertTrue(result.error().contains("unsupported local format version 3"), result.error());
        assertUnchanged(before, snapshot());
    }

    @Test
    void daemonAddRefusesANewerSchemaBeforeWritingRegistryOrChangingRootPermissions() throws Exception {
        Path root = directory.resolve("root");
        new Config(
                        Identifier.parse("aaaaaaaaaaaaaaaaaaaaaaaaaa"),
                        new WireSize(WireSize.DEFAULT),
                        "filesystem",
                        Map.of("root", directory.resolve("remote").toString()))
                .save(root);
        Path state = Config.stateDirectory(root);
        try (StateStore store = StateStore.open(state)) {
            store.transaction(tx -> tx.reserve());
        }
        try (var connection = DriverManager.getConnection("jdbc:h2:file:" + state.resolve("state"), "sa", "");
                var statement = connection.createStatement()) {
            statement.execute(
                    "INSERT INTO schema_version (version, script) VALUES (" + (Migrator.LATEST + 1) + ", 'future')");
        }
        if (state.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        Map<Path, Snapshot> before = snapshot();
        Result result = run("daemon", "add", root.toString());
        assertEquals(Exit.FAILURE, result.exit(), result.error());
        assertTrue(result.error().contains("newer than supported"), result.error());
        assertUnchanged(before, snapshot());
    }

    private record Snapshot(byte[] bytes, java.nio.file.attribute.FileTime modified, Object permissions) {}

    private Map<Path, Snapshot> snapshot() throws IOException {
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
