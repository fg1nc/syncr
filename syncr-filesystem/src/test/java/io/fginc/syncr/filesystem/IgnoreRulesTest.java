package io.fginc.syncr.filesystem;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class IgnoreRulesTest {

    private static final IgnoreRules RULES = IgnoreRules.parse("""
            # build output
            *.log
            build/
            /root-only.txt
            **/node_modules/**
            docs/*.tmp
            !keep.log
            temp?
            [Tt]humbs.db
            """);

    @Test
    void nameRulesMatchAtAnyDepthAndAnchoredRulesOnlyAtTheRoot() {
        assertTrue(RULES.ignores("x.log", false));
        assertTrue(RULES.ignores("a/b/c.log", false));
        assertTrue(RULES.ignores("root-only.txt", false));
        assertFalse(RULES.ignores("sub/root-only.txt", false));
        assertTrue(RULES.ignores("docs/x.tmp", false));
        assertFalse(RULES.ignores("other/x.tmp", false));
        assertTrue(RULES.ignores("temp1", false));
        assertFalse(RULES.ignores("temp12", false));
        assertTrue(RULES.ignores("Thumbs.db", false));
        assertTrue(RULES.ignores("pics/thumbs.db", false));
    }

    @Test
    void directoryOnlyRulesCoverTheDirectoryAndEverythingBelow() {
        assertTrue(RULES.ignores("build", true));
        assertTrue(RULES.ignores("build/out.o", false));
        assertTrue(RULES.ignores("sub/build", true));
        assertFalse(RULES.ignores("build", false), "a file named build is not a directory");
        assertTrue(RULES.ignores("a/node_modules/x/y.js", false));
    }

    @Test
    void negationReincludesAndTheLastRuleWins() {
        assertFalse(RULES.ignores("keep.log", false));
        assertFalse(RULES.ignores("deep/keep.log", false));
        assertTrue(IgnoreRules.parse("!a.txt\na.txt").ignores("a.txt", false));
    }

    @Test
    void theStateDirectoryIsAlwaysExcluded() {
        assertTrue(IgnoreRules.none().ignores(".syncr", true));
        assertTrue(IgnoreRules.none().ignores(".syncr/state.mv.db", false));
        assertTrue(IgnoreRules.none().ignores(".syncrignore", false), "the ignore file itself is syncr's");
        assertTrue(
                IgnoreRules.none().ignores(".syncr.broken-123/state.mv.db", false),
                "a state copy moved aside by a rebuild");
        assertFalse(IgnoreRules.none().ignores("docs/.syncr-notes.txt", false), "only top-level entries are syncr's");
        assertFalse(IgnoreRules.none().ignores("anything", false));
    }

    @Test
    void aPathIsExcludedWithEveryDirectoryAboveIt() {
        IgnoreRules rules = IgnoreRules.parse("build/\n!build/keep.txt\n*.log\n!audit.log\nlogs/*\n!logs/keep.txt");
        assertFalse(rules.ignores("build/keep.txt", false), "the last rule matching the path itself re-includes it");
        assertTrue(rules.excludes("build/keep.txt", false), "but its directory is never entered");
        assertTrue(rules.excludes("a/build/deep/er.txt", false));
        assertTrue(rules.excludes("build", true));
        assertFalse(rules.excludes("build", false), "a directory rule does not cover a file");
        assertTrue(rules.excludes("x/debug.log", false));
        assertFalse(rules.excludes("x/audit.log", false));
        assertFalse(rules.excludes("logs", true));
        assertTrue(rules.excludes("logs/other.txt", false));
        assertFalse(rules.excludes("logs/keep.txt", false));
        assertTrue(IgnoreRules.none().excludes(".syncr/state.mv.db", false), "built-in, with no rule written");
        assertTrue(IgnoreRules.none().excludes(".syncrignore", false));
        assertFalse(IgnoreRules.none().excludes("a/b", false));
    }

    @Test
    void aDirectoryLeftOutIsNotReincludedByAnyRule() {
        IgnoreRules rules = IgnoreRules.parse("*.log\n!disk/store/**\n!store")
                .leavingOut(new io.fginc.syncr.model.RepositoryPath("disk/store"));
        assertTrue(rules.ignores("disk/store", true));
        assertTrue(rules.excludes("disk/store/commits/x", false));
        assertFalse(rules.excludes("disk", true));
        assertFalse(rules.excludes("disk/store-2/x", false));
        assertFalse(rules.excludes("other/disk/store", true), "one place, not a name at any depth");
        assertTrue(rules.excludes("a.log", false), "the written rules still apply");
    }
}
