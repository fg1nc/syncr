package io.fginc.syncr.filesystem;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SYN-007 acceptance over real directories. */
class ScannerTest {

    @TempDir
    Path dir;

    private Path root;

    private static boolean posix() {
        return java.nio.file.FileSystems.getDefault()
                .supportedFileAttributeViews()
                .contains("posix");
    }

    private Path root() throws IOException {
        if (root == null) {
            root = Files.createDirectories(dir.resolve("root"));
        }
        return root;
    }

    private Path write(String relative, String text) throws IOException {
        Path p = root().resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
        return p;
    }

    private static Map<RepositoryPath, String> fingerprints(ScanResult r) {
        return r.entries().stream()
                .collect(Collectors.toMap(
                        ScanResult.Entry::path, e -> e.fingerprint().orElse("")));
    }

    private static Map<RepositoryPath, Scanner.Previous> previous(ScanResult r) {
        Map<RepositoryPath, Scanner.Previous> m = new HashMap<>();
        r.entries()
                .forEach(e -> m.put(
                        e.path(),
                        new Scanner.Previous(e.metadataKey(), e.fingerprint().orElse(""))));
        return m;
    }

    @Test
    void inventoriesFilesAndEmptyDirectoriesDeterministically() throws IOException {
        write("b.txt", "bee");
        write("a/one.txt", "1");
        Files.createDirectories(root().resolve("empty"));
        write("a/.hidden", "h");
        ScanResult r = Scanner.fresh(root(), IgnoreRules.none()).scan();
        assertTrue(r.complete());
        assertEquals(
                List.of("a", "a/.hidden", "a/one.txt", "b.txt", "empty"),
                r.entries().stream().map(e -> e.path().value()).toList(),
                "sorted, empty directory tracked");
        ScanResult.Entry b = r.byPath().get(new RepositoryPath("b.txt"));
        assertEquals(Kind.FILE, b.kind());
        assertEquals(3, b.size());
        assertEquals("sha256:".length() + 64 - 7, b.fingerprint().orElseThrow().length(), "64 hex characters");
        assertEquals(3, r.hashed());
        assertEquals(Kind.DIRECTORY, r.byPath().get(new RepositoryPath("empty")).kind());
    }

    @Test
    void unchangedFilesAreNotRehashedAndMetadataChangesAre() throws IOException {
        Path f = write("f.txt", "same size");
        write("g.txt", "other");
        ScanResult first = Scanner.fresh(root(), IgnoreRules.none()).scan();
        Map<RepositoryPath, Scanner.Previous> prev = previous(first);
        ScanResult second = new Scanner(
                        root(), IgnoreRules.none(), Scanner.HashPolicy.CHANGED, p -> Optional.ofNullable(prev.get(p)))
                .scan();
        assertEquals(0, second.hashed(), "nothing changed, nothing hashed");
        assertEquals(fingerprints(first), fingerprints(second));

        Files.writeString(f, "SAME SIZE");
        Files.setLastModifiedTime(
                f, FileTime.fromMillis(Files.getLastModifiedTime(f).toMillis() + 5000));
        ScanResult third = new Scanner(
                        root(), IgnoreRules.none(), Scanner.HashPolicy.CHANGED, p -> Optional.ofNullable(prev.get(p)))
                .scan();
        assertEquals(1, third.hashed());
        Reconciler.Changes changes = Reconciler.reconcile(third, fingerprints(first));
        assertEquals(
                List.of(new RepositoryPath("f.txt")),
                changes.modified().stream().map(ScanResult.Entry::path).toList());
        assertTrue(changes.deleted().isEmpty());
    }

    @Test
    void aSameSizeSameMtimeEditIsOnlyCaughtByAFullScrub() throws IOException {
        Path f = write("f.txt", "same size");
        ScanResult first = Scanner.fresh(root(), IgnoreRules.none()).scan();
        Map<RepositoryPath, Scanner.Previous> prev = previous(first);
        FileTime mtime = Files.getLastModifiedTime(f);
        Files.writeString(f, "SAME SIZE");
        Files.setLastModifiedTime(f, mtime);

        ScanResult metadataPass = new Scanner(
                        root(), IgnoreRules.none(), Scanner.HashPolicy.CHANGED, p -> Optional.ofNullable(prev.get(p)))
                .scan();
        assertTrue(
                Reconciler.reconcile(metadataPass, fingerprints(first))
                        .modified()
                        .isEmpty(),
                "metadata cannot see it");
        ScanResult scrub = new Scanner(
                        root(), IgnoreRules.none(), Scanner.HashPolicy.ALL, p -> Optional.ofNullable(prev.get(p)))
                .scan();
        assertEquals(
                1, Reconciler.reconcile(scrub, fingerprints(first)).modified().size(), "the scrub does");
    }

    @Test
    void ignoreRulesAndTheStateDirectoryAreNeverInventoried() throws IOException {
        write(".syncrignore", "*.log\nbuild/\n");
        write("keep.txt", "k");
        write("noise.log", "n");
        write("build/out.o", "o");
        write(".syncr/state.mv.db", "db");
        ScanResult r = Scanner.fresh(root(), IgnoreRules.load(root())).scan();
        assertEquals(
                List.of("keep.txt"),
                r.entries().stream().map(e -> e.path().value()).toList());
        assertTrue(r.ignored() >= 3, "log, build and .syncr: " + r.ignored());
        Reconciler.Changes changes = Reconciler.reconcile(r, Map.of(new RepositoryPath("noise.log"), "x"));
        assertEquals(List.of(new RepositoryPath("noise.log")), changes.excluded(), "a tracked path now ignored");
        assertEquals(List.of(), changes.deleted(), "NS-12: an excluded path is never a deletion");
    }

    @Test
    void anExcludedPathIsNeverReportedDeletedWhetherOrNotItIsOnDisk() throws IOException {
        write(".syncrignore", "*.log\n!kept.log\nbuild/\n!build/result.txt\n");
        write("kept.log", "k");
        write("noise.log", "n");
        write("build/result.txt", "r");
        write("held", "h");
        ScanResult r = Scanner.fresh(root(), IgnoreRules.load(root())).scan();
        assertEquals(
                List.of("held", "kept.log"),
                r.entries().stream().map(e -> e.path().value()).toList());
        assertEquals(Set.of(new RepositoryPath("noise.log"), new RepositoryPath("build")), r.excluded());
        Map<RepositoryPath, String> previous = new java.util.TreeMap<>();
        for (String file : List.of(
                "noise.log", "gone.log", "deep/gone.log", "build/result.txt", "build/a/b.o", ".syncr/x", "gone.txt")) {
            previous.put(new RepositoryPath(file), "x");
        }
        previous.put(new RepositoryPath("build"), "");
        previous.put(new RepositoryPath("deep/build"), "");
        previous.put(new RepositoryPath("tools/build"), "x");
        Reconciler.Changes changes = Reconciler.reconcile(r, previous);
        assertEquals(
                List.of("gone.txt", "tools/build"),
                changes.deleted().stream().map(RepositoryPath::value).toList(),
                "no rule covers the first, and a directory rule does not cover a file of that name");
        assertEquals(8, changes.excluded().size(), changes::toString);
        assertEquals(List.of(), changes.undetermined());
    }

    @Test
    void symlinksAreReportedNotFollowed() throws IOException {
        assumeTrue(posix());
        write("real/file.txt", "x");
        Files.createSymbolicLink(root().resolve("link"), Path.of("/etc"));
        Files.createSymbolicLink(root().resolve("real/self"), Path.of(".."));
        ScanResult r = Scanner.fresh(root(), IgnoreRules.none()).scan();
        assertEquals(
                List.of("real", "real/file.txt"),
                r.entries().stream().map(e -> e.path().value()).toList());
        assertEquals(
                2,
                r.problems().stream()
                        .filter(p -> p.reason() == ScanResult.Problem.Reason.SYMLINK)
                        .count());
        assertTrue(r.complete(), "a symlink is a report, not an inaccessible scope");
    }

    @Test
    void anInaccessibleSubtreeIsUndeterminedNeverDeleted() throws IOException {
        assumeTrue(posix() && !"root".equals(System.getProperty("user.name")));
        write("ok.txt", "1");
        Path locked = write("locked/secret.txt", "s").getParent();
        ScanResult before = Scanner.fresh(root(), IgnoreRules.none()).scan();
        Files.setPosixFilePermissions(locked, Set.of(PosixFilePermission.OWNER_WRITE));
        try {
            ScanResult r = Scanner.fresh(root(), IgnoreRules.none()).scan();
            assertFalse(r.complete());
            assertTrue(r.inaccessible().contains(new RepositoryPath("locked")));
            Reconciler.Changes changes = Reconciler.reconcile(r, fingerprints(before));
            assertTrue(changes.deleted().isEmpty(), "nothing under locked/ may be deleted");
            assertEquals(
                    List.of(new RepositoryPath("locked"), new RepositoryPath("locked/secret.txt")),
                    changes.undetermined(),
                    "the directory and everything below it");
        } finally {
            Files.setPosixFilePermissions(
                    locked,
                    Set.of(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE));
        }
    }

    @Test
    void aMissingRootDeletesNothing() {
        ScanResult r =
                Scanner.fresh(dir.resolve("never-created"), IgnoreRules.none()).scan();
        assertFalse(r.rootAccessible());
        assertFalse(r.complete());
        Reconciler.Changes changes =
                Reconciler.reconcile(r, Map.of(new RepositoryPath("a.txt"), "x", new RepositoryPath("b/c.txt"), "y"));
        assertTrue(changes.deleted().isEmpty());
        assertEquals(2, changes.undetermined().size());
    }

    @Test
    void unsupportedNamesAreReportedWithTheirRule() throws IOException {
        assumeTrue(posix());
        write("fine.txt", "1");
        write("trailing. ", "2");
        write("con", "3");
        ScanResult r = Scanner.fresh(root(), IgnoreRules.none()).scan();
        assertEquals(
                List.of("fine.txt"),
                r.entries().stream().map(e -> e.path().value()).toList());
        Set<String> details =
                r.problems().stream().map(ScanResult.Problem::detail).collect(Collectors.toSet());
        assertTrue(details.contains("TRAILING_DOT_OR_SPACE"), details.toString());
        assertTrue(details.contains("RESERVED_NAME"), details.toString());
    }

    @Test
    void metadataPassKeepsSizesWithoutContentFingerprints() throws IOException {
        write("dir/file", "test");
        write("empty", "");
        var scan = Scanner.metadataOnly(root(), IgnoreRules.none()).scan();
        assertEquals(3, scan.entries().size());
        assertEquals(
                4, scan.entries().stream().mapToLong(ScanResult.Entry::size).sum());
        assertEquals(0, scan.hashed());
        assertTrue(scan.entries().stream().allMatch(e -> e.fingerprint().isEmpty()));
        assertEquals(2, Scanner.fresh(root(), IgnoreRules.none()).scan().hashed());
    }

    @Test
    void aTrackedIgnoredChildKeepsItsMissingParentUntilRecreation() throws IOException {
        write(".syncrignore", "*.log\n");
        var folder = new RepositoryPath("folder");
        var child = new RepositoryPath("folder/missing.log");
        var other = new RepositoryPath("other");
        var scan = Scanner.fresh(root(), IgnoreRules.load(root())).scan();
        var changes = Reconciler.reconcile(scan, Map.of(folder, "", child, "old", other, "gone"));
        assertEquals(List.of(folder, child), changes.excluded());
        assertEquals(List.of(other), changes.deleted());
        Files.createDirectory(root().resolve("folder"));
        var next = Scanner.fresh(root(), IgnoreRules.load(root())).scan();
        assertEquals(ScanResult.Observation.PRESENT, next.inventory().observe(folder, Kind.DIRECTORY));
    }

    @Test
    void executableBitAndArtifactsAreObserved() throws IOException {
        assumeTrue(posix());
        Path script = write("run.sh", "#!/bin/sh\n");
        Files.setPosixFilePermissions(
                script, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE));
        String copy = "notes.txt.syncr-conflict-" + "a".repeat(26);
        write(copy, "sibling");
        write(copy + ".txt", "user");
        write("notes.txt.syncr-conflict-abc", "user");
        ScanResult r = Scanner.fresh(root(), IgnoreRules.none()).scan();
        assertTrue(r.byPath().get(new RepositoryPath("run.sh")).executable());
        assertTrue(r.byPath().get(new RepositoryPath(copy)).artifact());
        assertFalse(r.byPath().get(new RepositoryPath(copy + ".txt")).artifact());
        assertFalse(r.byPath()
                .get(new RepositoryPath("notes.txt.syncr-conflict-abc"))
                .artifact());
    }

    @Test
    void additionsAndDeletionsFromACompleteScan() throws IOException {
        write("a.txt", "a");
        write("b.txt", "b");
        ScanResult first = Scanner.fresh(root(), IgnoreRules.none()).scan();
        Files.delete(root().resolve("b.txt"));
        write("c.txt", "c");
        Reconciler.Changes changes =
                Reconciler.reconcile(Scanner.fresh(root(), IgnoreRules.none()).scan(), fingerprints(first));
        assertEquals(
                List.of(new RepositoryPath("c.txt")),
                changes.added().stream().map(ScanResult.Entry::path).toList());
        assertEquals(List.of(new RepositoryPath("b.txt")), changes.deleted());
        assertTrue(changes.undetermined().isEmpty());
    }

    private static void assertNothingDeleted(ScanResult r, ScanResult before) {
        assertFalse(r.complete());
        Reconciler.Changes changes = Reconciler.reconcile(r, fingerprints(before));
        assertTrue(changes.deleted().isEmpty(), changes.deleted()::toString);
        assertTrue(
                r.problems().stream().anyMatch(p -> p.reason() == ScanResult.Problem.Reason.INACCESSIBLE),
                "the failure is reported");
    }

    private ScanResult scan(Scanner.Walk walk) throws IOException {
        return new Scanner(root(), IgnoreRules.none(), Scanner.HashPolicy.ALL, p -> Optional.empty(), walk).scan();
    }

    /** Walks the real tree, then reports what {@code after} adds to it. */
    private static Scanner.Walk walkThen(Scanner.Walk after) {
        return (start, visitor) -> {
            Files.walkFileTree(start, visitor);
            after.over(start, visitor);
        };
    }

    @Test
    void aRootThatCannotBeListedIsBlocked() throws IOException {
        assumeTrue(posix() && !"root".equals(System.getProperty("user.name")));
        write("a.txt", "a");
        write("b/c.txt", "c");
        ScanResult before = Scanner.fresh(root(), IgnoreRules.none()).scan();
        Files.setPosixFilePermissions(
                root(), Set.of(PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
        ScanResult r;
        try {
            r = Scanner.fresh(root(), IgnoreRules.none()).scan();
        } finally {
            Files.setPosixFilePermissions(
                    root(),
                    Set.of(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE));
        }
        assertFalse(r.rootAccessible());
        assertNothingDeleted(r, before);
        ScanResult after = Scanner.fresh(root(), IgnoreRules.none()).scan();
        assertTrue(after.complete());
        assertEquals(fingerprints(before), fingerprints(after));
    }

    /** Listed children followed by an error on the directory, as a failing disk or network mount gives. */
    @Test
    void anEnumerationThatStopsEarlyLeavesTheRestUndetermined() throws IOException {
        write("ok.txt", "1");
        write("sub/first.txt", "2");
        write("sub/second.txt", "3");
        ScanResult before = Scanner.fresh(root(), IgnoreRules.none()).scan();

        ScanResult subtree = scan((start, visitor) -> Files.walkFileTree(start, new ForwardingVisitor(visitor) {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                return file.endsWith("second.txt") ? FileVisitResult.CONTINUE : super.visitFile(file, attrs);
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException e) throws IOException {
                return super.postVisitDirectory(dir, dir.endsWith("sub") ? new IOException("I/O error") : e);
            }
        }));
        assertTrue(subtree.rootAccessible());
        assertEquals(Set.of(new RepositoryPath("sub")), subtree.inaccessible());
        assertTrue(subtree.byPath().containsKey(new RepositoryPath("ok.txt")), "the rest of the root was read");
        assertNothingDeleted(subtree, before);
        assertEquals(
                List.of(new RepositoryPath("sub/second.txt")),
                Reconciler.reconcile(subtree, fingerprints(before)).undetermined());

        ScanResult root = scan((start, visitor) -> {
            visitor.preVisitDirectory(start, Files.readAttributes(start, BasicFileAttributes.class));
            Path ok = start.resolve("ok.txt");
            visitor.visitFile(ok, Files.readAttributes(ok, BasicFileAttributes.class));
            visitor.postVisitDirectory(start, new IOException("I/O error"));
        });
        assertFalse(root.rootAccessible());
        assertNothingDeleted(root, before);
    }

    @Test
    void aRootThatDisappearsOrIsReplacedDuringTheScanIsBlocked() throws IOException {
        write("a.txt", "a");
        write("sub/b.txt", "b");
        ScanResult before = Scanner.fresh(root(), IgnoreRules.none()).scan();
        Path moved = dir.resolve("moved");

        ScanResult gone = scan((start, visitor) -> Files.move(start, moved));
        assertFalse(gone.rootAccessible());
        assertNothingDeleted(gone, before);
        Files.move(moved, root());

        assumeTrue(Files.readAttributes(root(), BasicFileAttributes.class).fileKey() != null);
        ScanResult replaced = scan((start, visitor) -> {
            Files.move(start, moved);
            Files.createDirectory(start);
            Files.walkFileTree(start, visitor);
        });
        assertFalse(replaced.rootAccessible());
        assertNothingDeleted(replaced, before);
    }

    @Test
    void aFailureUnderANameThatIsNoRepositoryPathDisablesDeletion() throws IOException {
        write("a.txt", "a");
        write("b.txt", "b");
        ScanResult before = Scanner.fresh(root(), IgnoreRules.none()).scan();
        Files.delete(root().resolve("b.txt"));
        ScanResult r = scan(walkThen(
                (start, visitor) -> visitor.visitFileFailed(start.resolve("con"), new IOException("I/O error"))));
        assertTrue(r.rootAccessible());
        assertTrue(r.unattributedFailure());
        assertNothingDeleted(r, before);
        assertEquals(
                List.of(new RepositoryPath("b.txt")),
                Reconciler.reconcile(r, fingerprints(before)).undetermined());
    }

    @Test
    void aPathHeldByASymlinkIsNotDeleted() throws IOException {
        assumeTrue(posix());
        write("dir/a.txt", "a");
        write("gone.txt", "g");
        ScanResult before = Scanner.fresh(root(), IgnoreRules.none()).scan();
        Path outside = Files.move(root().resolve("dir"), dir.resolve("outside"));
        Files.createSymbolicLink(root().resolve("dir"), outside);
        Files.delete(root().resolve("gone.txt"));
        ScanResult r = Scanner.fresh(root(), IgnoreRules.none()).scan();
        assertTrue(r.complete());
        Reconciler.Changes changes = Reconciler.reconcile(r, fingerprints(before));
        assertEquals(List.of(new RepositoryPath("gone.txt")), changes.deleted());
        assertEquals(List.of(new RepositoryPath("dir"), new RepositoryPath("dir/a.txt")), changes.undetermined());
    }

    @Test
    void aTrackedNameThatNowCollidesIsNotDeleted() throws IOException {
        String composed = "caf\u00e9.txt";
        String decomposed = "cafe\u0301.txt";
        write(composed, "one");
        ScanResult before = Scanner.fresh(root(), IgnoreRules.none()).scan();
        write(decomposed, "two");
        // Both spellings are visited by hand: some filesystems hold only one of them.
        ScanResult r = scan((start, visitor) -> {
            for (String name : List.of(composed, decomposed)) {
                Path file = start.resolve(name);
                visitor.visitFile(file, Files.readAttributes(file, BasicFileAttributes.class));
            }
        });
        assertTrue(r.entries().isEmpty(), "neither spelling is inventoried");
        Reconciler.Changes changes = Reconciler.reconcile(r, fingerprints(before));
        assertTrue(changes.deleted().isEmpty(), changes.deleted()::toString);
        assertEquals(List.of(new RepositoryPath(composed)), changes.undetermined());
    }

    private static class ForwardingVisitor implements FileVisitor<Path> {
        private final FileVisitor<Path> target;

        ForwardingVisitor(FileVisitor<Path> target) {
            this.target = target;
        }

        @Override
        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
            return target.preVisitDirectory(dir, attrs);
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
            return target.visitFile(file, attrs);
        }

        @Override
        public FileVisitResult visitFileFailed(Path file, IOException e) throws IOException {
            return target.visitFileFailed(file, e);
        }

        @Override
        public FileVisitResult postVisitDirectory(Path dir, IOException e) throws IOException {
            return target.postVisitDirectory(dir, e);
        }
    }
}
