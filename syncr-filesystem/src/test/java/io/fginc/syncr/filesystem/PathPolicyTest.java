package io.fginc.syncr.filesystem;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** NS-01, NS-02, NS-05, NS-06, NS-11. */
class PathPolicyTest {

    @Test
    void normalizesToNfcAndKeepsTheLocalSpelling() {
        String nfd = "café.txt";
        PathPolicy.Result r = PathPolicy.canonicalize("docs/" + nfd);
        assertTrue(r.isValid());
        assertEquals("docs/café.txt", r.canonical().orElseThrow().path().value());
        assertEquals("docs/" + nfd, r.canonical().orElseThrow().displaySpelling());
        assertTrue(r.canonical().orElseThrow().spellingDiffers());
        assertFalse(
                PathPolicy.canonicalize("plain.txt").canonical().orElseThrow().spellingDiffers());
    }

    @TestFactory
    Stream<DynamicTest> rejectsWhatNoPlatformCanCarryPortably() {
        Map<String, PathPolicy.Problem> cases = Map.ofEntries(
                Map.entry("", PathPolicy.Problem.EMPTY),
                Map.entry("a//b", PathPolicy.Problem.EMPTY),
                Map.entry("/abs", PathPolicy.Problem.TRAVERSAL),
                Map.entry("../x", PathPolicy.Problem.TRAVERSAL),
                Map.entry("a/./b", PathPolicy.Problem.TRAVERSAL),
                Map.entry("a\\b", PathPolicy.Problem.INVALID_CHARACTER),
                Map.entry("a:b", PathPolicy.Problem.INVALID_CHARACTER),
                Map.entry("tab\there", PathPolicy.Problem.INVALID_CHARACTER),
                Map.entry("CON", PathPolicy.Problem.RESERVED_NAME),
                Map.entry("docs/lpt1.txt", PathPolicy.Problem.RESERVED_NAME),
                Map.entry("nul.txt.bak", PathPolicy.Problem.RESERVED_NAME),
                Map.entry("trailing.", PathPolicy.Problem.TRAILING_DOT_OR_SPACE),
                Map.entry("trailing ", PathPolicy.Problem.TRAILING_DOT_OR_SPACE),
                Map.entry("x".repeat(256), PathPolicy.Problem.SEGMENT_TOO_LONG),
                Map.entry(("y".repeat(200) + "/").repeat(21), PathPolicy.Problem.PATH_TOO_LONG));
        return cases.entrySet().stream()
                .map(e -> DynamicTest.dynamicTest(
                        e.getKey().length() > 20 ? e.getKey().substring(0, 20) + "…" : "'" + e.getKey() + "'",
                        () -> assertEquals(
                                e.getValue(),
                                PathPolicy.canonicalize(e.getKey()).problem().orElseThrow())));
    }

    @Test
    void acceptsOrdinaryNamesIncludingDotfilesAndSpaces() {
        for (String ok : List.of(
                "a", ".gitignore", "with space.txt", "deep/er/file.tar.gz", "console.log", "null.txt", "conx")) {
            assertTrue(PathPolicy.canonicalize(ok).isValid(), ok);
        }
    }

    @Test
    void namesThatCollapseToOneCanonicalFormAreAllRejected() {
        String nfc = "café";
        String nfd = "café";
        Map<String, PathPolicy.Result> results = PathPolicy.canonicalizeAll(List.of(nfc, nfd, "other"));
        assertEquals(
                PathPolicy.Problem.CANONICAL_COLLISION,
                results.get(nfc).problem().orElseThrow());
        assertEquals(
                PathPolicy.Problem.CANONICAL_COLLISION,
                results.get(nfd).problem().orElseThrow());
        assertTrue(results.get("other").isValid());
        assertTrue(
                PathPolicy.canonicalizeAll(List.of("Readme", "README")).values().stream()
                        .allMatch(PathPolicy.Result::isValid),
                "case differences are distinct repository paths; case-insensitive filesystems are handled on apply (NS-03)");
    }
}
