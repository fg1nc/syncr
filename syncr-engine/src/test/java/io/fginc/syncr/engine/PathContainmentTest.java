package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.fginc.syncr.engine.PathContainment.Relation;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PathContainmentTest {

    @TempDir
    Path dir;

    private static void symlink(Path link, Path target) throws IOException {
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            assumeTrue(false, "symbolic links unavailable: " + e.getClass().getSimpleName());
        }
    }

    private static void assertRelation(Relation expected, Path location, Path root) throws IOException {
        assertEquals(expected, PathContainment.relation(location, root), location + " to " + root);
        Relation reverse = switch (expected) {
            case INSIDE -> Relation.ENCLOSING;
            case ENCLOSING -> Relation.INSIDE;
            default -> expected;
        };
        assertEquals(reverse, PathContainment.relation(root, location), root + " to " + location);
    }

    @Test
    void directNestingAndSiblings() throws IOException {
        Path root = Files.createDirectory(dir.resolve("root"));
        Files.createDirectory(dir.resolve("root-2"));
        Files.writeString(root.resolve("file"), "x");
        assertRelation(Relation.INSIDE, root.resolve("file"), root);
        assertRelation(Relation.EQUAL, dir.resolve("other/../root"), root);
        assertRelation(Relation.ENCLOSING, dir, root);
        assertRelation(Relation.OUTSIDE, dir.resolve("root-2"), root);
        assertRelation(Relation.OUTSIDE, dir.resolve("absent"), root);
    }

    @Test
    void locationsThatDoNotExistYetAreComparedWithoutCreatingThem() throws IOException {
        Path root = dir.resolve("new/root");
        assertRelation(Relation.INSIDE, root.resolve("a/b"), root);
        assertRelation(Relation.EQUAL, dir.resolve("new/x/../root"), root);
        assertRelation(Relation.ENCLOSING, dir.resolve("new"), root);
        assertRelation(Relation.OUTSIDE, dir.resolve("new/root-2"), root);
        assertRelation(Relation.OUTSIDE, dir.resolve("root"), root);
        try (var files = Files.list(dir)) {
            assertEquals(List.of(), files.toList());
        }
    }

    @Test
    void linksAboveALocationAreFollowed() throws IOException {
        Path root = Files.createDirectories(dir.resolve("real/root"));
        Path alias = dir.resolve("alias");
        symlink(alias, dir.resolve("real"));
        assertRelation(Relation.INSIDE, alias.resolve("root/not/there/yet"), root);
        assertRelation(Relation.EQUAL, alias.resolve("root"), root);
        assertRelation(Relation.INSIDE, alias.resolve("new/file"), dir.resolve("real/new"));

        // A link in the root that leads out of it is not in it, and the other way round.
        Path outside = Files.writeString(dir.resolve("outside"), "x");
        symlink(root.resolve("out"), outside);
        assertRelation(Relation.OUTSIDE, root.resolve("out"), root);
        Path inside = Files.writeString(root.resolve("inside"), "x");
        symlink(dir.resolve("in"), inside);
        assertRelation(Relation.INSIDE, dir.resolve("in"), root);
    }

    @Test
    void aLinkWithoutATargetLeadsWhereTheTargetWillBe() throws IOException {
        Path root = Files.createDirectory(dir.resolve("root"));
        symlink(dir.resolve("dangling"), Path.of("root", "later"));
        assertRelation(Relation.INSIDE, dir.resolve("dangling/file"), root);
        assertEquals(
                root.toRealPath().resolve("later").resolve("file"),
                PathContainment.physical(dir.resolve("dangling/file")));
    }

    @Test
    void aParentStepAfterALinkLeavesTheLinksTarget() throws IOException {
        Path root = Files.createDirectories(dir.resolve("root"));
        Files.createDirectory(root.resolve("deep"));
        symlink(dir.resolve("link"), root.resolve("deep"));
        assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "Windows removes .. before it follows a link");
        assertRelation(Relation.INSIDE, dir.resolve("link/../secret"), root);
        assertRelation(Relation.OUTSIDE, dir.resolve("link/../secret").normalize(), root);
    }

    @Test
    void aLoopOfLinksIsAnErrorRatherThanAnAnswer() throws IOException {
        symlink(dir.resolve("a"), dir.resolve("b"));
        symlink(dir.resolve("b"), dir.resolve("a"));
        assertThrows(IOException.class, () -> PathContainment.relation(dir.resolve("a/file"), dir));
    }

    @Test
    void namesCompareTheWayTheVolumeDoes() throws IOException {
        Path root = Files.createDirectory(dir.resolve("Notes"));
        boolean ignoresCase = Files.exists(dir.resolve("nOTES"));
        Relation within = ignoresCase ? Relation.INSIDE : Relation.OUTSIDE;
        assertRelation(within, dir.resolve("notes/file"), root);
        // Neither exists: the answer comes from the directory that will hold them.
        assertRelation(within, dir.resolve("photos/file"), dir.resolve("PHOTOS"));
        assertRelation(ignoresCase ? Relation.EQUAL : Relation.OUTSIDE, dir.resolve("photos"), dir.resolve("PHOTOS"));
        assertRelation(Relation.INSIDE, dir.resolve("Cafe\u0301/file"), dir.resolve("Caf\u00e9"));
        assertFalse(Files.exists(dir.resolve("photos")));
        assertTrue(Files.isDirectory(root));
    }

    @Test
    void theWayDownToALocationUsesTheNamesOnDisk() throws IOException {
        Path root = Files.createDirectories(dir.resolve("root"));
        Files.createDirectories(root.resolve("a/b"));
        assertEquals(Optional.of(Path.of("a/b")), PathContainment.beneath(root.resolve("a/x/../b"), root));
        assertEquals(Optional.of(Path.of("a/new/c")), PathContainment.beneath(root.resolve("a/new/c"), root));
        assertEquals(Optional.empty(), PathContainment.beneath(root, root));
        assertEquals(Optional.empty(), PathContainment.beneath(dir.resolve("root-2"), root));
        Path alias = dir.resolve("alias");
        symlink(alias, root);
        assertEquals(Optional.of(Path.of("a/b")), PathContainment.beneath(alias.resolve("a/b"), root));
        assertEquals(Optional.of(Path.of("a/b")), PathContainment.beneath(root.resolve("a/b"), alias));
        assumeTrue(Files.exists(root.resolve("A/B")), "names differ by case here");
        assertEquals(Optional.of(Path.of("a/b")), PathContainment.beneath(root.resolve("A/B"), root));
    }
}
