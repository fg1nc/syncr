package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FolderSetupSecurityTest {

    @TempDir
    Path directory;

    private static void symlink(Path link, Path target) throws IOException {
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            assumeTrue(false, "symbolic links unavailable: " + e.getClass().getSimpleName());
        }
    }

    private static FolderSetup.Request request(Path folder) {
        return new FolderSetup.Request(
                folder,
                "memory",
                Map.of("store", "setup-security"),
                Map.of(),
                Corpus.PASSPHRASE.toCharArray(),
                Optional.empty(),
                Corpus.SIZE);
    }

    @Test
    void aSymlinkAncestorCannotHideSecretFilesInsideTheSyncRoot() throws IOException {
        Path folder = Files.createDirectory(directory.resolve("folder"));
        Path alias = directory.resolve("alias");
        symlink(alias, folder);
        Path config = alias.resolve("not-created/config");
        assertThrows(EngineException.class, () -> FolderSetup.perform(config, request(folder)));
        assertFalse(Files.exists(folder.resolve("not-created")));
        assertFalse(Config.exists(folder));
        assertThrows(
                EngineException.class,
                () -> FolderSetup.updatePassphrase(config, folder, Corpus.PASSPHRASE.toCharArray()));
        assertThrows(
                EngineException.class,
                () -> FolderSetup.watch(config, folder, Optional.of(Corpus.PASSPHRASE.toCharArray()), Map.of()));
        assertFalse(Files.exists(folder.resolve("not-created")));
    }

    @Test
    void theSyncRootAliasCannotHideAnExistingConfigurationDirectory() throws IOException {
        Path parent = Files.createDirectory(directory.resolve("real"));
        Path folder = Files.createDirectory(parent.resolve("folder"));
        Path config = Files.createDirectory(folder.resolve("config"));
        Path alias = directory.resolve("alias");
        symlink(alias, parent);
        assertThrows(EngineException.class, () -> FolderSetup.perform(config, request(alias.resolve("folder"))));
        assertThrows(
                EngineException.class,
                () -> FolderSetup.watch(
                        config, alias.resolve("folder"), Optional.of(Corpus.PASSPHRASE.toCharArray()), Map.of()));
        assertFalse(Files.exists(config.resolve("secrets")));
        assertFalse(Config.exists(folder));
    }
}
