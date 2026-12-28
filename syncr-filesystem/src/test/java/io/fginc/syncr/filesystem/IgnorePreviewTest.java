package io.fginc.syncr.filesystem;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Editing rules blind is guesswork: a rule drops more than its author meant, or nothing at all,
 * and both look the same until the next sync. The preview is what makes the difference visible
 * before anything is saved, so what it counts and what it names are worth pinning down.
 */
class IgnorePreviewTest {

    @TempDir
    Path dir;

    private void tree() throws IOException {
        Files.createDirectories(dir.resolve("node_modules/react"));
        Files.createDirectories(dir.resolve("src"));
        Files.writeString(dir.resolve("node_modules/react/index.js"), "x".repeat(100));
        Files.writeString(dir.resolve("node_modules/react/LICENSE"), "y".repeat(100));
        Files.writeString(dir.resolve("src/app.js"), "z".repeat(10));
        Files.writeString(dir.resolve("notes.md"), "hello");
    }

    @Test
    void previewAttributesBothDirectionsWithoutCountingChildrenOfAnExcludedTree() throws IOException {
        tree();
        var original = IgnoreRules.parse("node_modules/\n*.md\n");
        var proposed = IgnoreRules.parse("*.md\n!notes.md\n*.js\nsrc/\n");
        var delta = IgnorePreview.compare(dir, original, proposed);
        assertEquals(2, delta.added().count());
        assertEquals(1, delta.removed().count());
        assertTrue(delta.added().examples().contains("node_modules/ · previously excluded by node_modules/"));
        assertTrue(delta.added().examples().contains("notes.md · previously excluded by *.md · included by !notes.md"));
        assertTrue(delta.removed().examples().contains("src/ · excluded by src/"));
        assertEquals(2, delta.preview().files());
        assertEquals(0, delta.unreadable());
        assertFalse(Files.exists(dir.resolve(IgnoreRules.FILE_NAME)));
    }

    @Test
    void anExcludedDirectoryCountsOnceAndIsNotDescendedInto() throws IOException {
        tree();
        IgnorePreview.Preview preview = IgnorePreview.of(dir, IgnoreRules.parse("node_modules/\n"));

        assertEquals(2, preview.files(), "src/app.js and notes.md");
        assertEquals(15, preview.bytes());
        // One path, not three: the walk stops at the directory, which is the whole point of the
        // rule and the reason previewing a dependency tree is cheap.
        assertEquals(1, preview.excluded());
        assertEquals(java.util.List.of("node_modules/"), preview.named());
        assertFalse(preview.truncated());
    }

    @Test
    void withoutRulesNothingIsLeftOut() throws IOException {
        tree();
        IgnorePreview.Preview preview = IgnorePreview.of(dir, IgnoreRules.none());

        assertEquals(4, preview.files());
        assertEquals(0, preview.excluded());
        assertEquals(java.util.List.of(), preview.named());
    }

    @Test
    void theNamedListIsCutButTheCountStaysExact() throws IOException {
        for (int i = 0; i < IgnorePreview.NAMED + 5; i++) {
            Files.writeString(dir.resolve("file-" + i + ".log"), "x");
        }
        IgnorePreview.Preview preview = IgnorePreview.of(dir, IgnoreRules.parse("*.log\n"));

        assertEquals(IgnorePreview.NAMED + 5, preview.excluded());
        assertEquals(IgnorePreview.NAMED, preview.named().size());
        assertTrue(preview.truncated());
        assertEquals(0, preview.files());
    }

    @Test
    void savingWritesTheRulesAndAnEmptyBoxRemovesTheFile() throws IOException {
        IgnoreRules.save(dir, "*.log");
        Path file = dir.resolve(IgnoreRules.FILE_NAME);
        assertEquals("*.log\n", Files.readString(file), "a trailing newline, as a text file has");
        assertTrue(IgnoreRules.load(dir).ignores("x.log", false));

        // "delete the file to sync everything" is what the defaults promise; an emptied box has
        // to mean the same thing rather than leaving rules nobody can see in the interface.
        IgnoreRules.save(dir, "   \n");
        assertFalse(Files.exists(file));
        IgnoreRules.save(dir, "");
        assertFalse(Files.exists(file), "removing what is not there is not an error");
    }

    @Test
    void afileOfNothingButCommentsIsKeptBecauseThatIsADifferentDecision() throws IOException {
        IgnoreRules.save(dir, "# everything, on purpose\n");
        assertTrue(Files.exists(dir.resolve(IgnoreRules.FILE_NAME)));
        assertEquals(0, IgnorePreview.of(dir, IgnoreRules.load(dir)).excluded());
    }

    @Test
    void anUnreadablePatternIsRefusedWithItsLineAndNothingIsWritten() throws IOException {
        // An unclosed bracket is escaped rather than refused, by design; a character class the
        // regex engine cannot read is what reaches the error path.
        IgnoreRules.save(dir, "*.log\n");
        IllegalArgumentException refused =
                assertThrows(IllegalArgumentException.class, () -> IgnoreRules.save(dir, "*.log\ngood/\n[z-a]\n"));

        assertTrue(refused.getMessage().contains("line 3"), refused.getMessage());
        assertTrue(refused.getMessage().contains("[z-a]"), refused.getMessage());
        assertEquals("*.log\n", Files.readString(dir.resolve(IgnoreRules.FILE_NAME)), "the old rules stand");
    }
}
