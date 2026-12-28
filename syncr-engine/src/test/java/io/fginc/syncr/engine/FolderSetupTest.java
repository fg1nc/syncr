package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FolderSetupTest {

    @TempDir
    Path directory;

    private FolderSetup.Request request(Path folder, String store) {
        return new FolderSetup.Request(
                folder,
                "memory",
                Map.of("store", store),
                Map.of(),
                Corpus.PASSPHRASE.toCharArray(),
                Optional.empty(),
                Corpus.SIZE);
    }

    /**
     * A new root starts with the defaults in a file it owns, and an inventory that counts what
     * they leave out: a folder registered without either is how 18 GB of build output reaches a
     * repository before anyone notices.
     */
    @Test
    void anewRootGetsTheDefaultIgnoreFileAndCountsWhatItLeavesOut() throws IOException {
        Path folder = Files.createDirectory(directory.resolve("folder"));
        Path config = Files.createDirectory(directory.resolve("config"));
        Files.createDirectories(folder.resolve("node_modules/react"));
        Files.writeString(folder.resolve("node_modules/react/index.js"), "module.exports = {}\n");
        Files.writeString(folder.resolve("notes.md"), "kept\n");
        String store = "setup-ignore-" + directory.getFileName();

        FolderSetup.perform(config, request(folder, store));

        Path ignoreFile = folder.resolve(io.fginc.syncr.filesystem.IgnoreRules.FILE_NAME);
        assertTrue(Files.isRegularFile(ignoreFile));
        assertTrue(Files.readString(ignoreFile).contains("node_modules/"));

        FolderSetup.Inventory inventory = FolderSetup.inventory(folder);
        assertEquals(1, inventory.files(), "only notes.md is inventoried");
        assertTrue(inventory.ignored() > 0, "the dependency tree is counted as ignored");
        assertTrue(inventory.complete());
        io.fginc.syncr.testkit.MemoryStores.forget(store);
    }

    /** An existing root's rules are its owner's; a later setup on the same folder leaves them. */
    @Test
    void anexistingIgnoreFileSurvivesSetup() throws IOException {
        Path folder = Files.createDirectory(directory.resolve("folder"));
        Path config = Files.createDirectory(directory.resolve("config"));
        Path ignoreFile = folder.resolve(io.fginc.syncr.filesystem.IgnoreRules.FILE_NAME);
        Files.writeString(ignoreFile, "*.log\n");
        String store = "setup-keep-ignore-" + directory.getFileName();

        FolderSetup.perform(config, request(folder, store));

        assertEquals("*.log\n", Files.readString(ignoreFile));
        io.fginc.syncr.testkit.MemoryStores.forget(store);
    }

    @Test
    void watchReusesLeftoverSecretFilesAndLeavesTheSyncrConfig() throws IOException {
        Path folder = Files.createDirectory(directory.resolve("folder"));
        Path config = Files.createDirectory(directory.resolve("config"));
        String store = "setup-watch-" + directory.getFileName();
        FolderSetup.Result created = FolderSetup.perform(config, request(folder, store));
        Path passphrase = created.entry().passphraseFile().orElseThrow();
        Roots.Entry again = FolderSetup.watch(config, folder, Optional.empty(), Map.of());
        assertEquals(passphrase, again.passphraseFile().orElseThrow());
        assertTrue(Files.isDirectory(folder.resolve(".syncr")));
        assertTrue(Files.isRegularFile(passphrase));
        io.fginc.syncr.testkit.MemoryStores.forget(store);
    }

    @Test
    void watchWritesAPassphraseWhenNoneIsStored() throws IOException {
        Path folder = Files.createDirectory(directory.resolve("folder"));
        Path config = Files.createDirectory(directory.resolve("config"));
        String store = "setup-watch-pass-" + directory.getFileName();
        Workspace.init(
                        folder,
                        "memory",
                        Map.of("store", store),
                        Corpus.PASSPHRASE.toCharArray(),
                        Corpus.SIZE,
                        io.fginc.syncr.storage.spi.Providers.discover())
                .close();
        assertTrue(FolderSetup.locate(config, folder).passphraseFile().isEmpty());
        EngineException missing = assertThrows(
                EngineException.class, () -> FolderSetup.watch(config, folder, Optional.empty(), Map.of()));
        assertTrue(missing.getMessage().contains("needs a passphrase"), missing.getMessage());
        Roots.Entry hosted = FolderSetup.watch(config, folder, Optional.of(Corpus.PASSPHRASE.toCharArray()), Map.of());
        assertTrue(Files.isRegularFile(hosted.passphraseFile().orElseThrow()));
        EngineException notARoot = assertThrows(
                EngineException.class,
                () -> FolderSetup.watch(
                        config, directory.resolve("plain"), Optional.of(Corpus.PASSPHRASE.toCharArray()), Map.of()));
        assertTrue(notARoot.getMessage().contains("is not a syncr root"), notARoot.getMessage());
        io.fginc.syncr.testkit.MemoryStores.forget(store);
    }
}
