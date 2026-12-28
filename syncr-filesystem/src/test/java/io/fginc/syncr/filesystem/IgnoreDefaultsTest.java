package io.fginc.syncr.filesystem;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The defaults decide what a folder does not sync before its owner has read a word of
 * documentation, so what they cover and what they leave alone are both asserted here: a rule that
 * quietly swallows real content costs more than the build output it was meant to keep out.
 */
class IgnoreDefaultsTest {

    private static final IgnoreRules RULES = IgnoreDefaults.rules();

    @TempDir
    Path dir;

    @Test
    void versionControlEditorAndOperatingSystemStateAreLeftOut() {
        assertTrue(RULES.ignores(".git", true));
        assertTrue(RULES.ignores(".git/objects/pack/pack-1.pack", false));
        assertTrue(RULES.ignores("project/.git/index", false), "a repository below the root counts too");
        assertTrue(RULES.ignores(".hg", true));
        assertTrue(RULES.ignores(".svn", true));
        assertTrue(RULES.ignores(".DS_Store", false));
        assertTrue(RULES.ignores("photos/.DS_Store", false));
        assertTrue(RULES.ignores("Thumbs.db", false));
        assertTrue(RULES.ignores("desktop.ini", false));
        assertTrue(RULES.ignores(".idea", true));
        assertTrue(RULES.ignores(".vscode/settings.json", false));
    }

    @Test
    void buildAndDependencyOutputIsLeftOutAtAnyDepth() {
        assertTrue(RULES.ignores("node_modules/react/index.js", false));
        assertTrue(RULES.ignores("web/node_modules", true));
        assertTrue(RULES.ignores("build/classes/Main.class", false));
        assertTrue(RULES.ignores("module/target/app.jar", false));
        assertTrue(RULES.ignores("dist/bundle.js", false));
        assertTrue(RULES.ignores(".gradle/caches/x", false));
        assertTrue(RULES.ignores(".venv/lib/libtorch_cpu.dylib", false));
        assertTrue(RULES.ignores("venv/bin/python", false));
        assertTrue(RULES.ignores("src/__pycache__/mod.cpython-313.pyc", false));
    }

    /**
     * The rules are directory-only and name-exact for a reason. These are the paths a user would
     * never forgive being dropped, and each one is a near-miss of a rule above it.
     */
    @Test
    void filesThatMerelyLookLikeOutputAreKept() {
        assertFalse(RULES.ignores("build.gradle.kts", false));
        assertFalse(RULES.ignores("BUILDING.md", false));
        assertFalse(RULES.ignores(".gitignore", false));
        assertFalse(RULES.ignores(".gitlab-ci.yml", false));
        assertFalse(RULES.ignores("distribution/plan.md", false));
        assertFalse(RULES.ignores("targets.csv", false));
        assertFalse(RULES.ignores("notes/venv-setup.md", false));
        assertFalse(RULES.ignores("src/main/java/App.java", false));
        assertFalse(RULES.ignores("holiday photos/beach.jpg", false));
    }

    /**
     * A folder that already has rules keeps them. The defaults are a starting point for a new
     * root, never an edit to a decision the owner has already made.
     */
    @Test
    void anExistingIgnoreFileIsNeverOverwritten() throws IOException {
        Path file = dir.resolve(IgnoreRules.FILE_NAME);
        Files.writeString(file, "*.log\n");

        assertFalse(IgnoreDefaults.writeIfAbsent(dir));
        assertEquals("*.log\n", Files.readString(file));
    }

    @Test
    void afreshFolderGetsTheDefaultsVerbatimAndOnlyOnce() throws IOException {
        assertTrue(IgnoreDefaults.writeIfAbsent(dir));
        Path file = dir.resolve(IgnoreRules.FILE_NAME);
        assertEquals(IgnoreDefaults.TEXT, Files.readString(file));
        // Every rule carries its reason, so the file can be edited by someone who has read
        // nothing else.
        assertTrue(Files.readString(file).contains("# "), "the defaults explain themselves");

        assertFalse(IgnoreDefaults.writeIfAbsent(dir), "the second call leaves the first file alone");
    }
}
