package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SYN-014: concurrent versions become conflict copies beside the path; resolution dominates all of them. */
class ConflictTest {

    private static final RepositoryPath HELLO = new RepositoryPath("hello.txt");

    @TempDir
    Path dir;

    private Path a;
    private Path b;

    private static Workspace init(Path root, String store) {
        return Workspace.init(
                root,
                "memory",
                Map.of("store", store),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover());
    }

    private static Applier.Report sync(Workspace ws) throws IOException {
        new Indexer(ws).poll();
        Applier.Report report = new Applier(ws).apply();
        if (new Publisher(ws).publish().published() && report.localChanges() > 0) {
            return new Applier(ws).apply(); // as `syncr sync` does: the kept local edit is a version now
        }
        return report;
    }

    private static void write(Path file, String text) throws IOException {
        Files.writeString(file, text, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 10_000));
    }

    /** Two folders on one repository, both holding hello.txt = v1, both synced and quiet. */
    private void twoClientsAgreeOnV1(String store) throws IOException {
        a = Files.createDirectories(dir.resolve("a"));
        b = Files.createDirectories(dir.resolve("b"));
        write(a.resolve("hello.txt"), "v1");
        Identifier repoId;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
            new Publisher(wa).publish();
        }
        try (Workspace wb = Workspace.connect(
                b, "memory", Map.of("store", store), repoId, Corpus.PASSPHRASE.toCharArray(), Providers.discover())) {
            sync(wb);
        }
        assertEquals("v1", Files.readString(b.resolve("hello.txt")));
    }

    private static List<Path> artifacts(Path root) throws IOException {
        try (Stream<Path> files = Files.list(root)) {
            return files.filter(p -> p.getFileName().toString().contains(".syncr-conflict-"))
                    .toList();
        }
    }

    private static Set<String> heads(Workspace ws) {
        return new Indexer(ws).snapshot().headsByPath().get(HELLO);
    }

    @Test
    void concurrentEditsKeepBothVersionsOnBothClients() throws IOException {
        twoClientsAgreeOnV1("conflict-edit-edit");
        write(a.resolve("hello.txt"), "edited on A");
        write(b.resolve("hello.txt"), "edited on B");
        try (Workspace wa = Corpus.open(a)) {
            new Publisher(wa).publish();
        }
        try (Workspace wb = Corpus.open(b)) {
            Applier.Report report = sync(wb);
            List<Path> copies = artifacts(b);
            assertEquals(1, copies.size(), report.toString());
            Set<String> contents =
                    Set.of(Files.readString(b.resolve("hello.txt")), Files.readString(copies.getFirst()));
            assertEquals(
                    Set.of("edited on A", "edited on B"), contents, "one version at the path, the other beside it");
            assertEquals(2, heads(wb).size());
            List<Conflicts.Conflict> listed = new Conflicts(wb).list();
            assertEquals(1, listed.size());
            assertEquals(2, listed.getFirst().sides().size());
            assertEquals(
                    1,
                    listed.getFirst().sides().stream()
                            .filter(Conflicts.Side::presentedAtPath)
                            .count());
            assertTrue(listed.getFirst().sides().stream()
                    .anyMatch(s -> s.artifactPath().isPresent()));
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(wb).publish().state(), "the copy is not a new path");
        }
        try (Workspace wa = Corpus.open(a)) {
            sync(wa);
            assertEquals(1, artifacts(a).size(), "A sees the same conflict");
            assertEquals(Files.readString(b.resolve("hello.txt")), Files.readString(a.resolve("hello.txt")));
            assertEquals(2, heads(wa).size());
        }
    }

    @Test
    void editingTheCopyDescendsFromItsSourceNotFromThePath() throws IOException {
        twoClientsAgreeOnV1("conflict-copy-edit");
        write(a.resolve("hello.txt"), "edited on A");
        write(b.resolve("hello.txt"), "edited on B");
        try (Workspace wa = Corpus.open(a)) {
            new Publisher(wa).publish();
        }
        String sourceId;
        String otherSide; // the content of the side that was not edited: at B's path when the copy was made
        try (Workspace wb = Corpus.open(b)) {
            sync(wb);
            Path copy = artifacts(b).getFirst();
            sourceId = copy.getFileName().toString().substring("hello.txt.syncr-conflict-".length());
            otherSide = Files.readString(b.resolve("hello.txt"));
            write(copy, "copy edited on B");
            Publisher.Outcome out = new Publisher(wb).publish();
            assertTrue(out.published(), out.toString());
            Set<String> heads = heads(wb);
            assertEquals(2, heads.size(), "still two sides: " + heads);
            assertFalse(heads.contains(sourceId), "the copy's source is superseded by the edit");
            assertEquals(2, new Conflicts(wb).list().getFirst().sides().size());
            Applier.Report again = new Applier(wb).apply();
            assertEquals(0, again.localChanges(), "the path's own version is still what is applied: " + again);
            List<Path> copies = artifacts(b);
            assertEquals(1, copies.size(), "one copy, whichever side sits at the path: " + copies);
            assertEquals(
                    Set.of(otherSide, "copy edited on B"),
                    Set.of(Files.readString(b.resolve("hello.txt")), Files.readString(copies.getFirst())));
        }
        try (Workspace wa = Corpus.open(a)) {
            Applier.Report report = sync(wa);
            List<Path> copies = artifacts(a);
            assertEquals(1, copies.size(), "two sides remain on A: " + report);
            Set<String> contents =
                    Set.of(Files.readString(a.resolve("hello.txt")), Files.readString(copies.getFirst()));
            assertEquals(Set.of(otherSide, "copy edited on B"), contents, "which side sits at the path is by id");
            assertEquals(2, heads(wa).size());
        }
    }

    @Test
    void resolveKeepsTheChosenVersionAndSupersedesEveryOther() throws IOException {
        twoClientsAgreeOnV1("conflict-resolve");
        write(a.resolve("hello.txt"), "edited on A");
        write(b.resolve("hello.txt"), "edited on B");
        try (Workspace wa = Corpus.open(a)) {
            new Publisher(wa).publish();
        }
        try (Workspace wb = Corpus.open(b)) {
            sync(wb);
            Conflicts.Conflict conflict = new Conflicts(wb).list().getFirst();
            Conflicts.Side copy = conflict.sides().stream()
                    .filter(s -> !s.presentedAtPath())
                    .findFirst()
                    .orElseThrow();
            String expected = Files.readString(b.resolve(copy.artifactPath().orElseThrow()));
            assertThrows(
                    EngineException.class,
                    () -> new Resolver(wb).resolve(HELLO, new VersionId("nope")),
                    "only a current version can be kept");
            Resolver.Outcome out =
                    new Resolver(wb).resolve(HELLO, copy.representative().id());
            assertEquals(2, out.parents());
            assertEquals(expected, Files.readString(b.resolve("hello.txt")), "the kept copy takes the path");
            assertTrue(artifacts(b).isEmpty(), "copies are gone");
            assertEquals(Set.of(out.resolution().value()), heads(wb), "the resolution is the only head");
            assertTrue(new Conflicts(wb).list().isEmpty());
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(wb).publish().state());
            assertTrue(
                    Files.exists(Config.stateDirectory(b).resolve("preimages")),
                    "the replaced content is kept as a preimage");
        }
        try (Workspace wa = Corpus.open(a)) {
            sync(wa);
            assertEquals(Files.readString(b.resolve("hello.txt")), Files.readString(a.resolve("hello.txt")));
            assertTrue(artifacts(a).isEmpty(), "A's copy is cleaned up once its version is superseded");
            assertEquals(1, heads(wa).size());
            assertTrue(new Conflicts(wa).list().isEmpty());
        }
    }

    @Test
    void discardKeepsWhatIsAtThePath() throws IOException {
        twoClientsAgreeOnV1("conflict-discard");
        write(a.resolve("hello.txt"), "edited on A");
        write(b.resolve("hello.txt"), "edited on B");
        try (Workspace wa = Corpus.open(a)) {
            new Publisher(wa).publish();
        }
        try (Workspace wb = Corpus.open(b)) {
            sync(wb);
            String atPath = Files.readString(b.resolve("hello.txt"));
            Resolver.Outcome out = new Resolver(wb).discard(HELLO);
            assertEquals(2, out.parents());
            assertEquals(atPath, Files.readString(b.resolve("hello.txt")));
            assertTrue(artifacts(b).isEmpty());
            assertEquals(1, heads(wb).size());
        }
        try (Workspace wa = Corpus.open(a)) {
            sync(wa);
            assertEquals(Files.readString(b.resolve("hello.txt")), Files.readString(a.resolve("hello.txt")));
            assertTrue(artifacts(a).isEmpty());
        }
    }

    @Test
    void editAgainstDeleteKeepsTheContentAndCanResolveToTheDeletion() throws IOException {
        twoClientsAgreeOnV1("conflict-edit-delete");
        Files.delete(a.resolve("hello.txt"));
        write(b.resolve("hello.txt"), "edited on B");
        try (Workspace wa = Corpus.open(a)) {
            new Publisher(wa).publish();
        }
        try (Workspace wb = Corpus.open(b)) {
            sync(wb);
            assertEquals("edited on B", Files.readString(b.resolve("hello.txt")), "content beats the tombstone");
            assertTrue(artifacts(b).isEmpty(), "a deletion needs no copy");
            Conflicts.Conflict conflict = new Conflicts(wb).list().getFirst();
            assertEquals(2, conflict.sides().size());
            Conflicts.Side deletion = conflict.sides().stream()
                    .filter(s -> !s.presentedAtPath())
                    .findFirst()
                    .orElseThrow();
            assertTrue(deletion.describe().contains("deleted"), deletion.describe());
            Resolver.Outcome out =
                    new Resolver(wb).resolve(HELLO, deletion.representative().id());
            assertEquals(2, out.parents());
            assertFalse(Files.exists(b.resolve("hello.txt")), "resolving to the deletion removes the file");
            assertTrue(new Conflicts(wb).list().isEmpty());
        }
        try (Workspace wa = Corpus.open(a)) {
            sync(wa);
            assertFalse(Files.exists(a.resolve("hello.txt")));
            assertTrue(new Conflicts(wa).list().isEmpty());
        }
    }

    @Test
    void concurrentCreationsOfOnePathAreAConflictToo() throws IOException {
        String store = "conflict-create-create";
        a = Files.createDirectories(dir.resolve("a"));
        b = Files.createDirectories(dir.resolve("b"));
        Identifier repoId;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
        }
        write(a.resolve("hello.txt"), "created on A");
        write(b.resolve("hello.txt"), "created on B");
        try (Workspace wa = Corpus.open(a)) {
            new Publisher(wa).publish();
        }
        try (Workspace wb = Workspace.connect(
                b, "memory", Map.of("store", store), repoId, Corpus.PASSPHRASE.toCharArray(), Providers.discover())) {
            sync(wb);
            assertEquals(1, artifacts(b).size());
            assertEquals(2, heads(wb).size());
            Set<String> contents = Set.of(
                    Files.readString(b.resolve("hello.txt")),
                    Files.readString(artifacts(b).getFirst()));
            assertEquals(Set.of("created on A", "created on B"), contents);
        }
    }

    @Test
    void aDirectoryArrivingWhereALocalFileIsLeavesBoth() throws IOException {
        String store = "conflict-file-dir";
        a = Files.createDirectories(dir.resolve("a"));
        b = Files.createDirectories(dir.resolve("b"));
        Identifier repoId;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
        }
        Files.createDirectories(a.resolve("thing"));
        write(a.resolve("thing/inner.txt"), "inside");
        write(b.resolve("thing"), "a file on B");
        try (Workspace wa = Corpus.open(a)) {
            new Publisher(wa).publish();
        }
        try (Workspace wb = Workspace.connect(
                b, "memory", Map.of("store", store), repoId, Corpus.PASSPHRASE.toCharArray(), Providers.discover())) {
            new Indexer(wb).poll();
            Applier.Report report = new Applier(wb).apply();
            assertEquals("a file on B", Files.readString(b.resolve("thing")), report.toString());
            assertTrue(report.notes().stream().anyMatch(n -> n.contains("NS-04")), report.toString());
        }
    }

    private void offlineEdits(String store, String first, String second) throws IOException {
        twoClientsAgreeOnV1(store);
        write(a.resolve("hello.txt"), first);
        write(b.resolve("hello.txt"), second);
        try (Workspace wa = Corpus.open(a)) {
            new Publisher(wa).publish();
        }
        try (Workspace wb = Corpus.open(b)) {
            sync(wb);
        }
    }

    @Test
    void keepingBothPublishesAnOrdinarySiblingOnBothDevices() throws IOException {
        offlineEdits("review-both", "line\nA", "line\nB");
        String copy;
        try (Workspace wb = Corpus.open(b)) {
            var resolver = new Resolver(wb);
            var review = resolver.preview(HELLO, "both", true);
            copy = review.copy().orElseThrow().value();
            assertTrue(Files.notExists(b.resolve(copy)));
            assertEquals(
                    Set.of("line\nA", "line\nB"),
                    Set.of(
                            review.sides().getFirst().text().orElseThrow(),
                            review.sides().getLast().text().orElseThrow()));
            assertTrue(resolver.preview(HELLO, "both", false).sides().stream()
                    .allMatch(s -> s.text().isEmpty()));
            assertThrows(EngineException.class, () -> resolver.confirm(HELLO, "current", review.revision()));
            Files.writeString(b.resolve(copy), "do not replace");
            assertThrows(EngineException.class, () -> resolver.confirm(HELLO, "both", review.revision()));
            assertEquals("do not replace", Files.readString(b.resolve(copy)));
            Files.delete(b.resolve(copy));
            var outcome = resolver.confirm(HELLO, "both", review.revision());
            assertEquals(2, outcome.parents());
            sync(wb);
            assertTrue(new Conflicts(wb).list().isEmpty());
        }
        try (Workspace wa = Corpus.open(a)) {
            sync(wa);
            assertTrue(new Conflicts(wa).list().isEmpty());
        }
        for (Path root : List.of(a, b)) {
            assertTrue(artifacts(root).isEmpty());
            assertEquals(
                    Set.of("line\nA", "line\nB"),
                    Set.of(Files.readString(root.resolve("hello.txt")), Files.readString(root.resolve(copy))));
        }
    }

    @Test
    void rejectChangedSiblingBeforeAndAfterIndexingEvenWhenKeptVersionSurvives() throws IOException {
        offlineEdits("review-stale", "alpha", "bravo");
        try (Workspace wb = Corpus.open(b)) {
            var resolver = new Resolver(wb);
            var review = resolver.preview(HELLO, "current", true);
            var artifact = artifacts(b).getFirst();
            var stamp = Files.getLastModifiedTime(artifact);
            Files.writeString(artifact, "other");
            Files.setLastModifiedTime(artifact, stamp);
            assertThrows(EngineException.class, () -> resolver.confirm(HELLO, "current", review.revision()));
            assertEquals("other", Files.readString(artifact));
            Files.writeString(artifact, "new edit");
            sync(wb);
            assertTrue(heads(wb).contains(review.keep().value()));
            assertThrows(EngineException.class, () -> resolver.confirm(HELLO, "current", review.revision()));
            assertEquals(2, heads(wb).size());
        }
    }

    @Test
    void metadataOnlyForBinaryAndOversizeFiles() throws IOException {
        offlineEdits("review-binary", "binary\0payload", "B".repeat(16385));
        try (Workspace wb = Corpus.open(b)) {
            var review = new Resolver(wb).preview(HELLO, "current", true);
            assertTrue(review.sides().stream().allMatch(s -> s.text().isEmpty()));
        }
    }
}
