package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LocalPathSecurityTest {
    @TempDir
    Path dir;

    private Workspace init(Path root) {
        return Workspace.init(
                root,
                "memory",
                Map.of("store", "local-security"),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover());
    }

    private static void symlink(Path link, Path target) throws IOException {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException e) {
            assumeTrue(false, "symbolic links unavailable: " + e.getClass().getSimpleName());
        }
    }

    @Test
    void applyRefusesExistingSymlinkAncestorAndKeepsOutsideBytes() throws IOException {
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Path outside = Files.createDirectories(dir.resolve("outside"));
        Files.createDirectory(a.resolve("docs"));
        Files.writeString(a.resolve("docs/file.txt"), "remote");
        Files.writeString(outside.resolve("file.txt"), "outside");
        try (Workspace wa = init(a)) {
            new Publisher(wa).publish();
            try (Workspace wb = Workspace.connect(
                    b,
                    "memory",
                    Map.of("store", "local-security"),
                    wa.config().repoId(),
                    Corpus.PASSPHRASE.toCharArray(),
                    Providers.discover())) {
                symlink(b.resolve("docs"), outside);
                new Indexer(wb).poll();
                assertThrows(EngineException.class, () -> new Applier(wb).apply());
                assertEquals("outside", Files.readString(outside.resolve("file.txt")));
                assertTrue(wb.state()
                        .transaction(tx -> tx.materialization().get(new RepositoryPath("docs/file.txt")))
                        .isEmpty());
            }
        }
    }

    @Test
    void applyRechecksParentAfterDownloadAndBeforeReplacement() throws IOException {
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Path outside = Files.createDirectories(dir.resolve("outside"));
        Files.createDirectory(a.resolve("docs"));
        Files.writeString(a.resolve("docs/file.txt"), "remote");
        Path probe = dir.resolve("link-probe");
        symlink(probe, outside);
        Files.delete(probe);
        try (Workspace wa = init(a)) {
            new Publisher(wa).publish();
            try (Workspace wb = Workspace.connect(
                    b,
                    "memory",
                    Map.of("store", "local-security"),
                    wa.config().repoId(),
                    Corpus.PASSPHRASE.toCharArray(),
                    Providers.discover())) {
                new Indexer(wb).poll();
                Applier applier = new Applier(wb, point -> {
                    if (point.equals("before-replace")) {
                        try {
                            Files.delete(b.resolve("docs"));
                            Files.createSymbolicLink(b.resolve("docs"), outside);
                        } catch (IOException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                });
                assertThrows(EngineException.class, applier::apply);
                assertFalse(Files.exists(outside.resolve("file.txt")));
                assertFalse(
                        wb.state().transaction(tx -> tx.journal().unfinished()).isEmpty());
                assertThrows(EngineException.class, () -> new Applier(wb).resume());
            }
        }
    }

    @Test
    void historyExtractionRejectsSymlinkAncestorsAndPreservesLegacyTemporaryNames() throws IOException {
        Path a = Files.createDirectories(dir.resolve("a"));
        Files.createDirectory(a.resolve("docs"));
        Files.writeString(a.resolve("docs/file.txt"), "remote");
        Path into = Files.createDirectories(dir.resolve("extract"));
        Path outside = Files.createDirectories(dir.resolve("outside"));
        try (Workspace ws = init(a)) {
            new Publisher(ws).publish();
            History history = new History(ws);
            RepositoryPath path = new RepositoryPath("docs/file.txt");
            var version = history.list(path).getFirst().version().id();
            symlink(into.resolve("docs"), outside);
            assertThrows(EngineException.class, () -> history.extract(path, version, into));
            assertFalse(Files.exists(outside.resolve("file.txt")));
            Files.delete(into.resolve("docs"));
            Files.createDirectory(into.resolve("docs"));
            Path unrelated = into.resolve("docs/file.txt.syncr-restore-tmp");
            Files.writeString(unrelated, "unrelated user file");
            history.extract(path, version, into);
            assertEquals("unrelated user file", Files.readString(unrelated));
            assertEquals("remote", Files.readString(into.resolve("docs/file.txt")));
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                ".syncr/config.properties",
                ".SYNCR/state.mv.db",
                ".syncrignore",
                "C:/escape",
                "docs/NUL",
                "../escape",
                "docs/file:stream",
                "docs/trailing."
            })
    void localIoRejectsReservedAndNonportablePaths(String relative) {
        assertThrows(EngineException.class, () -> LocalPaths.resolve(dir, relative));
    }

    @Test
    void secretUpdatesRefuseSymlinksAndUseOwnerOnlyPermissions() throws IOException {
        Path config = PrivateFiles.directory(dir.resolve("config"));
        Path secret = config.resolve("secret");
        Path outside = Files.writeString(dir.resolve("outside.txt"), "keep");
        symlink(secret, outside);
        assertThrows(IOException.class, () -> PrivateFiles.write(secret, "secret value"));
        assertEquals("keep", Files.readString(outside));
        Files.delete(secret);
        PrivateFiles.write(secret, "first");
        PrivateFiles.write(secret, "second");
        assertEquals("second", Files.readString(secret));
        if (config.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(config));
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(secret));
        }
    }

    @Test
    void setupRefusesSecretsInsideTheSyncedTreeBeforeWritingThem() {
        Path folder = dir.resolve("root");
        FolderSetup.Request request = new FolderSetup.Request(
                folder,
                "memory",
                Map.of("store", "secret-test"),
                Map.of(),
                Corpus.PASSPHRASE.toCharArray(),
                Optional.empty(),
                Corpus.SIZE);
        assertThrows(EngineException.class, () -> FolderSetup.perform(folder.resolve("config"), request));
        assertFalse(Files.exists(folder));
    }
}
