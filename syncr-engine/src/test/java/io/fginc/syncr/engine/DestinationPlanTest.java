package io.fginc.syncr.engine;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.Attributes;
import io.fginc.syncr.model.Content;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.Operations;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** NS-03: the plan as a function of the presented versions and of the volume's naming rule. */
class DestinationPlanTest {

    private static final Dot DOT = new Dot(new ActorId("actor"), 1);

    @TempDir
    Path dir;

    private final Map<RepositoryPath, Version> presented = new TreeMap<>();

    private void file(String path, String id) {
        RepositoryPath p = new RepositoryPath(path);
        presented.put(p, Operations.create(new VersionId(id), p, DOT, new Content("00", 1), Attributes.none()));
    }

    private void directory(String path, String id) {
        RepositoryPath p = new RepositoryPath(path);
        presented.put(p, Operations.createDirectory(new VersionId(id), p, DOT, Attributes.none()));
    }

    private Map<String, String> plan(NamingRule rule) {
        DestinationPlan plan = DestinationPlan.of(presented, rule);
        assertTrue(plan.impossible().isEmpty(), plan.impossible().toString());
        Map<String, String> out = new TreeMap<>();
        presented.keySet().forEach(p -> out.put(p.value(), plan.local(p.value())));
        assertEquals(out.size(), new HashSet<>(out.values()).size(), "output paths are unique: " + out);
        return out;
    }

    /** The exact names are part of the contract: another device has to come to the same ones. */
    @Test
    void theFirstPathInByteOrderKeepsTheNameWhateverTheVersions() {
        for (List<String> ids : List.of(List.of("v1", "v2", "v3"), List.of("v3", "v1", "v2"))) {
            presented.clear();
            file("note.txt", ids.get(0));
            file("Note.txt", ids.get(1));
            file("NOTE.txt", ids.get(2));
            file("other.txt", "v0");
            assertEquals(
                    Map.of(
                            "NOTE.txt", "NOTE.txt",
                            "Note.txt", "Note.txt.syncr-collision-8ea57f38f37ecfc5",
                            "note.txt", "note.txt.syncr-collision-59700155e034d16d",
                            "other.txt", "other.txt"),
                    plan(NamingRule.CASE_INSENSITIVE));
        }
        assertTrue(DestinationPlan.of(presented, NamingRule.CASE_SENSITIVE)
                .collisions()
                .isEmpty());
    }

    /** UTF-8 order is code point order; comparing Java strings would give the opposite here. */
    @Test
    void pathsAreOrderedByTheirUtf8Bytes() {
        String two = Character.toString(0x2f805); // both stand for U+4FAE
        file("\ufa30", "v2");
        file(two, "v1");
        assertEquals("\ufa30", plan(NamingRule.CASE_INSENSITIVE).get("\ufa30"));
        assertEquals(
                DestinationPlan.generated(two),
                plan(NamingRule.CASE_INSENSITIVE).get(two));
    }

    @Test
    void addingAndRemovingASiblingChangesOnlyWhoHoldsTheShortName() {
        file("Note.txt", "v1");
        file("note.txt", "v2");
        Map<String, String> two = plan(NamingRule.CASE_INSENSITIVE);
        file("NOTE.txt", "v3");
        Map<String, String> three = plan(NamingRule.CASE_INSENSITIVE);
        assertEquals("Note.txt", two.get("Note.txt"));
        assertEquals(DestinationPlan.generated("Note.txt"), three.get("Note.txt"));
        assertEquals(two.get("note.txt"), three.get("note.txt"), "the suffix belongs to the path");
        presented.remove(new RepositoryPath("NOTE.txt"));
        assertEquals(two, plan(NamingRule.CASE_INSENSITIVE));
    }

    @Test
    void onlyANameWithTheSuffixOfItsPathIsGenerated() {
        String generated = DestinationPlan.generated("docs/note.txt");
        assertEquals(java.util.Optional.of("docs/note.txt"), DestinationPlan.generatedFor("docs/" + generated));
        for (String own : List.of(
                generated,
                "other/" + generated,
                "docs/" + generated + "0",
                "docs/" + generated + ".bak",
                "docs/" + generated.toUpperCase(java.util.Locale.ROOT),
                "docs/" + generated + "/inside",
                "note.txt.syncr-collision-mine",
                ".syncr-collision-0123456789abcdef",
                "note.txt")) {
            assertTrue(DestinationPlan.generatedFor(own).isEmpty(), own);
        }
    }

    @Test
    void aCollidingParentTakesItsWholeSubtreeAlong() {
        directory("Docs", "v5");
        file("Docs/a.txt", "v1");
        directory("docs", "v4");
        file("docs/a.txt", "v3");
        file("docs/A.txt", "v2");
        assertEquals(
                Map.of(
                        "Docs", "Docs",
                        "Docs/a.txt", "Docs/a.txt",
                        "docs", "docs.syncr-collision-46b42b4229cd7a39",
                        "docs/A.txt", "docs.syncr-collision-46b42b4229cd7a39/A.txt",
                        "docs/a.txt", "docs.syncr-collision-46b42b4229cd7a39/a.txt.syncr-collision-6b7bef3809ab21b4"),
                plan(NamingRule.CASE_INSENSITIVE));
    }

    @Test
    void parentsWithoutAVersionAreOrderedLikeAnyOther() {
        file("X/deep/a", "v3");
        file("X/b", "v2");
        file("x/c", "v1");
        file("x/d", "v9");
        assertEquals(
                Map.of(
                        "X/b", "X/b",
                        "X/deep/a", "X/deep/a",
                        "x/c", "x.syncr-collision-2d711642b726b044/c",
                        "x/d", "x.syncr-collision-2d711642b726b044/d"),
                plan(NamingRule.CASE_INSENSITIVE));
    }

    @Test
    void aFileAndADirectoryOfOneNameAreBothKept() {
        file("Data", "v1");
        directory("data", "v2");
        file("data/x", "v0");
        assertEquals(
                Map.of(
                        "Data",
                        "Data",
                        "data",
                        "data.syncr-collision-3a6eb0790f39ac87",
                        "data/x",
                        "data.syncr-collision-3a6eb0790f39ac87/x"),
                plan(NamingRule.CASE_INSENSITIVE));
    }

    /** The second name of each pair is spelled the way NFC leaves it, except where the pair is about normalization itself. */
    @ParameterizedTest
    @CsvSource({
        "caf\u00e9, CAF\u00c9",
        "caf\u00e9, cafe\u0301", // composed and decomposed
        "\u01f0, J\u030c", // no composed capital exists: they meet only once folded and normalized again
        "stra\u00dfe, STRASSE",
        "\u1e9e, ss",
        "\u039f\u03a3, \u03bf\u03c2", // final sigma
        "\u017f, S"
    })
    void namesThatMeetAfterFoldingAndNormalizationAreBothKept(String a, String b) {
        file(a, "v1");
        file(b, "v2");
        Map<String, String> plan = plan(NamingRule.CASE_INSENSITIVE);
        String first =
                new String(a.getBytes(UTF_8), ISO_8859_1).compareTo(new String(b.getBytes(UTF_8), ISO_8859_1)) < 0
                        ? a
                        : b;
        String second = first.equals(a) ? b : a;
        assertEquals(Map.of(first, first, second, DestinationPlan.generated(second)), plan);
    }

    @Test
    void onlyTheNormalizationFormMattersOnACaseSensitiveVolume() {
        file("caf\u00e9", "v1");
        file("cafe\u0301", "v2");
        file("Caf\u00e9", "v3");
        Map<String, String> plan = plan(NamingRule.CASE_SENSITIVE);
        assertEquals("cafe\u0301", plan.get("cafe\u0301"));
        assertEquals(DestinationPlan.generated("caf\u00e9"), plan.get("caf\u00e9"));
        assertEquals("Caf\u00e9", plan.get("Caf\u00e9"));
    }

    @Test
    void aNameTooLongForItsSuffixIsReportedNotShortened() {
        String name = "n".repeat(250);
        file(name, "v1");
        file(name.toUpperCase(java.util.Locale.ROOT), "v2");
        DestinationPlan plan = DestinationPlan.of(presented, NamingRule.CASE_INSENSITIVE);
        assertEquals(Set.of(name), plan.impossible().keySet());
    }

    @Test
    void aTakenGeneratedNameIsReportedNotOverwritten() {
        file("a", "v1");
        file("A", "v2");
        file(DestinationPlan.generated("a"), "v3");
        DestinationPlan plan = DestinationPlan.of(presented, NamingRule.CASE_INSENSITIVE);
        assertEquals(Set.of("a"), plan.impossible().keySet());
    }

    /** The probe must see what the volume does, and leave nothing. */
    @Test
    void theVolumeIsAskedAndNothingStaysBehind() throws IOException {
        NamingRule rule = NamingRule.of(dir);
        for (List<String> pair : List.of(
                List.of("note", "NOTE"), List.of("stra\u00dfe", "strasse"), List.of("caf\u00e9", "cafe\u0301"))) {
            boolean answer = rule.same(pair.get(0), pair.get(1));
            Path scratch = Files.createDirectory(dir.resolve("truth"));
            Path first = Files.createFile(scratch.resolve(pair.get(0)));
            assertEquals(Files.exists(scratch.resolve(pair.get(1))), answer, pair.toString());
            Files.delete(first);
            Files.delete(scratch);
        }
        try (Stream<Path> left = Files.list(dir)) {
            assertEquals(0, left.count());
        }
        assertTrue(NamingRule.of(dir.resolve("absent")).same("a", "A"), "unknown volumes are taken to collide");
    }

    /** Whatever this volume joins must share a folding key, or a collision would never be looked at. */
    @Test
    void foldingKeysCoverEveryNameThisVolumeJoins() throws IOException {
        Path letters = Files.createDirectory(dir.resolve("letters"));
        int joined = 0;
        for (int cp = 0xa1; cp < 0x3000; cp++) {
            if (!Character.isLetter(cp)) {
                continue;
            }
            String name = java.text.Normalizer.normalize(Character.toString(cp), java.text.Normalizer.Form.NFC);
            Path file = letters.resolve(name);
            if (Files.exists(file)) {
                String owner = Files.readString(file);
                joined += owner.equals(name) ? 0 : 1;
                assertEquals(NamingRule.fold(owner), NamingRule.fold(name), owner + " and " + name);
            } else {
                Files.writeString(file, name);
            }
        }
        assertEquals(NamingRule.of(dir).same("a", "A"), joined > 0);
    }
}
