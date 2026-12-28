package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SYN-040: a directory listing joins disk and repository and labels each entry's state; nothing is written. */
class BrowserTest {

    @TempDir
    Path dir;

    private long clock = System.currentTimeMillis() + 60_000;

    private void write(Path root, String name, String text) throws IOException {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(clock += 2_000));
    }

    private static Browser.Entry entry(Browser.Listing listing, String name) {
        return listing.entries().stream()
                .filter(e -> e.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError(name + " not listed in " + listing.entries()));
    }

    @Test
    void entriesCarryTheirStateFromDiskAndRepository() throws IOException {
        String store = "browser";
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Identifier repoId;
        try (Workspace wa = Workspace.init(
                a,
                "memory",
                Map.of("store", store),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover())) {
            repoId = wa.config().repoId();
            write(a, "notes.txt", "v1");
            write(a, "docs/guide.md", "guide");
            Files.writeString(a.resolve(".syncrignore"), "*.tmp\n");
            write(a, "scratch.tmp", "ignored");
            Browser.Listing before = new Browser(wa).list(Optional.empty());
            assertEquals(
                    List.of("docs", "notes.txt"),
                    before.entries().stream().map(Browser.Entry::name).toList(),
                    "directories first, then by name; the state directory, the ignore file and ignored files hidden");
            assertEquals(Browser.State.LOCAL_ONLY, entry(before, "notes.txt").state());
            assertEquals(Browser.State.DIRECTORY, entry(before, "docs").state());
            assertTrue(new Publisher(wa).publish().published());
            Browser.Listing after = new Browser(wa).list(Optional.empty());
            Browser.Entry notes = entry(after, "notes.txt");
            assertEquals(Browser.State.SYNCED, notes.state());
            assertEquals(2, notes.size());
            assertTrue(notes.mtime().isPresent());
            assertEquals(1, notes.versions());
            Browser.Listing docs = new Browser(wa).list(Optional.of(new RepositoryPath("docs")));
            assertEquals(Browser.State.SYNCED, entry(docs, "guide.md").state());
            assertEquals(Kind.FILE, entry(docs, "guide.md").kind());

            // A fresh edit: modified once the capture loop observed it (a scan that finds it unstable still records
            // it).
            write(a, "notes.txt", "v2 edited");
            Publisher.Outcome edit = new Publisher(wa).publish();
            assertTrue(edit.published(), edit.state());
            assertEquals(
                    Browser.State.SYNCED,
                    entry(new Browser(wa).list(Optional.empty()), "notes.txt").state());
            assertEquals(
                    2,
                    entry(new Browser(wa).list(Optional.empty()), "notes.txt").versions());
        }
        // A second client sees what is presented but not yet on its disk as pending, then synced once applied.
        try (Workspace wb = Workspace.connect(
                b, "memory", Map.of("store", store), repoId, Corpus.PASSPHRASE.toCharArray(), Providers.discover())) {
            new Indexer(wb).poll();
            Browser.Listing pending = new Browser(wb).list(Optional.empty());
            Browser.Entry notes = entry(pending, "notes.txt");
            assertEquals(Browser.State.PENDING, notes.state());
            assertFalse(notes.local());
            assertEquals(
                    "v2 edited".length(), notes.size(), "the presented version's size when the file is not on disk");
            Browser.Listing docs = new Browser(wb).list(Optional.of(new RepositoryPath("docs")));
            assertFalse(docs.localDirectory());
            assertEquals(Browser.State.PENDING, entry(docs, "guide.md").state());
            new Applier(wb).apply();
            assertEquals(
                    Browser.State.SYNCED,
                    entry(new Browser(wb).list(Optional.empty()), "notes.txt").state());
            assertEquals("v2 edited", Files.readString(b.resolve("notes.txt")), "browsing applied nothing on its own");
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new Browser(wb).list(Optional.of(new RepositoryPath("../x"))));
            assertTrue(new Browser(wb)
                    .list(Optional.of(new RepositoryPath("nowhere")))
                    .entries()
                    .isEmpty());
        }
    }
}
