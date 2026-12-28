package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.filesystem.IgnoreRules;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** NS-12 on two devices: an ignore rule stops a path here and changes nothing anywhere else. */
class ExclusionTest {

    private static final RepositoryPath TRACKED = new RepositoryPath("tracked.txt");

    @TempDir
    Path dir;

    private Path a;
    private Path b;
    private Workspace wa;
    private Workspace wb;

    @BeforeEach
    void twoDevicesHoldingTheSameTree() throws IOException {
        a = Files.createDirectories(dir.resolve("a"));
        b = Files.createDirectories(dir.resolve("b"));
        Files.createDirectories(a.resolve("sub/deep"));
        Files.writeString(a.resolve("tracked.txt"), "tracked");
        Files.writeString(a.resolve("other.txt"), "other");
        Files.writeString(a.resolve("sub/one.txt"), "one");
        Files.writeString(a.resolve("sub/keep.txt"), "keep");
        Files.writeString(a.resolve("sub/deep/two.bin"), "two");
        Map<String, String> location = Map.of("root", dir.resolve("provider").toString());
        wa = Corpus.init(a, dir.resolve("provider"));
        publish(wa);
        wb = Workspace.connect(
                b, "filesystem", location, wa.config().repoId(), Corpus.PASSPHRASE.toCharArray(), Providers.discover());
        sync(wb);
        assertEquals(tree(a), tree(b));
    }

    @AfterEach
    void close() {
        if (wb != null) wb.close();
        if (wa != null) wa.close();
    }

    private static void rules(Path root, String text) throws IOException {
        IgnoreRules.save(root, text);
    }

    private static Publisher.Outcome publish(Workspace ws) throws IOException {
        return new Publisher(ws).publish(Scanner.HashPolicy.ALL);
    }

    private static Applier.Report pull(Workspace ws) throws IOException {
        new Indexer(ws).poll();
        return new Applier(ws).apply();
    }

    private static void sync(Workspace ws) throws IOException {
        pull(ws);
        publish(ws);
        new Applier(ws).apply();
    }

    private void settle() throws IOException {
        for (int i = 0; i < 3; i++) {
            sync(wa);
            sync(wb);
        }
        assertEquals("NOTHING_TO_PUBLISH", publish(wa).state());
        assertEquals("NOTHING_TO_PUBLISH", publish(wb).state());
    }

    private static Map<String, String> tree(Path root) throws IOException {
        return Corpus.snapshot(root, true);
    }

    private static Set<Version> heads(Workspace ws, RepositoryPath path) {
        return ws.state().reader().history(path).heads();
    }

    private static Set<String> contents(Path root, String prefix) throws IOException {
        try (Stream<Path> files = Files.list(root)) {
            return files.filter(p -> p.getFileName().toString().startsWith(prefix))
                    .map(p -> {
                        try {
                            return Files.readString(p);
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    })
                    .collect(Collectors.toSet());
        }
    }

    @Test
    void diagnosesMetadataAndIndependentDestinationsWithoutProviderDetails() throws IOException {
        var before = tree(a);
        var routes = List.of(
                new Destination(
                        "backend", Destination.State.FAILED, 3, null, "quota exceeded in private-name token=secret"),
                new Destination("peer", Destination.State.OFFLINE, 1, null, "hidden-host"));
        var result = FileDiagnosis.inspect(wa, "tracked.txt", routes, null);
        assertEquals(FileDiagnosis.Cause.NO_LOCAL_BLOCKER, result.cause());
        assertEquals(FileDiagnosis.Blocker.QUOTA, result.routes().getFirst().blocker());
        assertEquals(FileDiagnosis.Blocker.OFFLINE, result.routes().getLast().blocker());
        assertFalse(result.toString().contains("secret"));
        assertFalse(result.toString().contains("hidden-host"));
        assertEquals(
                FileDiagnosis.Cause.PERMISSION,
                FileDiagnosis.inspect(wa, "tracked.txt/child", routes, null).cause());
        assertEquals(FileDiagnosis.Blocker.ACCESS, FileDiagnosis.classify("permission denied"));
        assertEquals(
                FileDiagnosis.Cause.UNSUPPORTED_NAME,
                FileDiagnosis.inspect(wa, "CON.txt", routes, null).cause());
        assertEquals(
                FileDiagnosis.Cause.UNSUPPORTED_NAME,
                FileDiagnosis.inspect(wa, "../escape", routes, null).cause());
        assertEquals(
                FileDiagnosis.Cause.UNSAFE_PATH,
                FileDiagnosis.inspect(wa, ".syncr/state", routes, null).cause());
        assertEquals(
                FileDiagnosis.Cause.ABSENT,
                FileDiagnosis.inspect(wa, "missing.txt", routes, null).cause());
        rules(a, "sub/\n!sub/one.txt");
        assertEquals(
                "sub/", FileDiagnosis.inspect(wa, "sub/one.txt", routes, null).pattern());
        rules(a, "");
        assertEquals(before, tree(a));
        assertEquals("NOTHING_TO_PUBLISH", publish(wa).state());
    }

    @Test
    void addingARulePublishesNothingAndLeavesTheOtherDeviceIntact() throws IOException {
        Map<String, String> original = tree(a);
        for (String rule : List.of(
                "tracked.txt",
                "/tracked.txt",
                "sub/",
                "/sub/deep/",
                "*.txt\n!keep.txt",
                "sub/\n!sub/keep.txt",
                "**/two.bin",
                "*")) {
            rules(a, rule);
            Publisher.Outcome outcome = publish(wa);
            assertEquals("NOTHING_TO_PUBLISH", outcome.state(), rule);
            pull(wb);
            assertEquals(original, tree(b), rule);
            assertEquals(original, tree(a), rule);
        }
        rules(a, "");
        settle();
        assertEquals(original, tree(a));
        assertEquals(original, tree(b));
    }

    @Test
    void anExcludedPathDeletedHereIsNotPublishedWhileTheRuleIsActive() throws IOException {
        Map<String, String> original = tree(b);
        rules(a, "tracked.txt\nsub/");
        Files.delete(a.resolve("tracked.txt"));
        Files.delete(a.resolve("sub/deep/two.bin"));
        Files.delete(a.resolve("sub/deep"));
        Files.delete(a.resolve("sub/one.txt"));
        Files.delete(a.resolve("sub/keep.txt"));
        Files.delete(a.resolve("sub"));
        assertEquals("NOTHING_TO_PUBLISH", publish(wa).state());
        sync(wa);
        assertFalse(Files.exists(a.resolve("sub")), "nothing is put back either");

        Files.delete(a.resolve("other.txt"));
        Publisher.Outcome outcome = publish(wa);
        assertEquals(1, outcome.tombstones(), "a path no rule covers is still deleted");
        assertEquals(List.of(new EventLog.Change(EventLog.Type.FILE_DELETED, "other.txt")), outcome.changes());
        pull(wb);
        original.remove("other.txt");
        assertEquals(original, tree(b));

        rules(a, "");
        settle();
        assertEquals(Map.of(), tree(a), "without the rule the absences are the user's deletions");
        assertEquals(Map.of(), tree(b));
    }

    @Test
    void aFolderDeletedAroundAnExcludedFileKeepsThatFileAndItsFolderElsewhere() throws IOException {
        rules(a, "*.bin");
        for (String gone : List.of("sub/deep/two.bin", "sub/deep", "sub/one.txt", "sub/keep.txt", "sub")) {
            Files.delete(a.resolve(gone));
        }
        Publisher.Outcome outcome = publish(wa);
        assertEquals(2, outcome.tombstones(), "the two text files");
        assertEquals(0, pull(wb).localChanges(), "no folder is asked to go while it holds the excluded file");
        assertEquals("two", Files.readString(b.resolve("sub/deep/two.bin")));
        assertFalse(Files.exists(b.resolve("sub/one.txt")));

        rules(a, "");
        settle();
        assertFalse(Files.exists(b.resolve("sub")));
        assertEquals(tree(a), tree(b));
    }

    @Test
    void aDirectoryRuleDoesNotHideTheDeletionOfAFileOfThatName() throws IOException {
        rules(a, "tracked.txt/");
        Files.delete(a.resolve("tracked.txt"));
        assertEquals(1, publish(wa).tombstones());
    }

    @Test
    void remoteChangesToAnExcludedPathWaitAndArriveOnceTheRuleIsRemoved() throws IOException {
        rules(a, "tracked.txt\nsub/\nfresh/");
        publish(wa);
        Map<String, String> before = tree(a);
        Files.writeString(b.resolve("tracked.txt"), "changed on b");
        Files.delete(b.resolve("sub/one.txt"));
        Files.delete(b.resolve("sub/deep/two.bin"));
        Files.delete(b.resolve("sub/deep"));
        Files.createDirectories(b.resolve("fresh/inner"));
        Files.writeString(b.resolve("fresh/inner/new.txt"), "new on b");
        Files.writeString(b.resolve("visible.txt"), "not excluded");
        publish(wb);

        for (int pass = 0; pass < 3; pass++) {
            Applier.Report report = pull(wa);
            assertEquals(pass == 0 ? 1 : 0, report.applied(), "only visible.txt");
            assertEquals(0, report.deleted() + report.directories() + report.localChanges());
            assertTrue(
                    report.notes().stream().anyMatch(n -> n.contains("7 excluded paths")),
                    () -> report.notes().toString());
            assertEquals("NOTHING_TO_PUBLISH", publish(wa).state());
        }
        Files.delete(a.resolve("visible.txt"));
        assertEquals(before, tree(a));
        Files.writeString(a.resolve("visible.txt"), "not excluded");
        pull(wb);
        assertEquals("changed on b", Files.readString(b.resolve("tracked.txt")));

        rules(a, "");
        settle();
        assertEquals("changed on b", Files.readString(a.resolve("tracked.txt")));
        assertEquals("new on b", Files.readString(a.resolve("fresh/inner/new.txt")));
        assertFalse(Files.exists(a.resolve("sub/one.txt")));
        assertFalse(Files.exists(a.resolve("sub/deep")));
        assertEquals(tree(b), tree(a));
        assertEquals(1, heads(wa, TRACKED).size());
    }

    @Test
    void aLocalEditMadeUnderTheRuleConflictsWithARemoteOneWhenThePathReturns() throws IOException {
        for (boolean applyFirst : List.of(true, false)) {
            rules(a, "tracked.txt");
            Files.writeString(a.resolve("tracked.txt"), "a's side " + applyFirst);
            Files.writeString(b.resolve("tracked.txt"), "b's side " + applyFirst);
            publish(wa);
            publish(wb);
            pull(wa);
            assertEquals("a's side " + applyFirst, Files.readString(a.resolve("tracked.txt")));
            assertEquals(1, contents(a, "tracked.txt").size(), "no copy is put beside an excluded path");

            rules(a, "");
            if (applyFirst) {
                assertEquals(1, new Applier(wa).apply().localChanges());
            }
            assertEquals(1, publish(wa).files());
            settle();
            Set<String> both = Set.of("a's side " + applyFirst, "b's side " + applyFirst);
            assertEquals(both, contents(a, "tracked.txt"));
            assertEquals(both, contents(b, "tracked.txt"));
            assertEquals(2, heads(wa, TRACKED).size());

            assertEquals(
                    FileDiagnosis.Cause.CONFLICT,
                    FileDiagnosis.inspect(wa, TRACKED.value(), List.of(), null).cause());
            new Resolver(wa)
                    .resolve(TRACKED, heads(wa, TRACKED).iterator().next().id());
            settle();
            assertEquals(1, heads(wb, TRACKED).size());
        }
    }

    @Test
    void aConflictOnAnExcludedPathMakesNoCopyUntilTheRuleGoes() throws IOException {
        Path c = Files.createDirectories(dir.resolve("c"));
        rules(c, "tracked.txt");
        try (Workspace wc = Workspace.connect(
                c,
                "filesystem",
                Map.of("root", dir.resolve("provider").toString()),
                wa.config().repoId(),
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover())) {
            Files.writeString(a.resolve("tracked.txt"), "from a");
            Files.writeString(b.resolve("tracked.txt"), "from b");
            publish(wa);
            publish(wb);
            sync(wc);
            assertEquals(Set.of(), contents(c, "tracked.txt"));
            rules(c, "");
            sync(wc);
            assertEquals(Set.of("from a", "from b"), contents(c, "tracked.txt"));
        }
    }

    @Test
    void anAbsenceUnderTheRuleDoesNotEraseARemoteEdit() throws IOException {
        rules(a, "tracked.txt");
        Files.delete(a.resolve("tracked.txt"));
        Files.writeString(b.resolve("tracked.txt"), "edited on b");
        publish(wb);
        sync(wa);
        assertFalse(Files.exists(a.resolve("tracked.txt")));
        rules(a, "");
        assertEquals(1, publish(wa).tombstones());
        settle();
        assertEquals("edited on b", Files.readString(b.resolve("tracked.txt")));
        assertEquals("edited on b", Files.readString(a.resolve("tracked.txt")));
        assertTrue(heads(wb, TRACKED).stream().anyMatch(v -> v.kind() == Kind.TOMBSTONE));
    }

    @Test
    void anInterruptedApplyDoesNotFinishOnAPathExcludedSince() throws IOException {
        Files.delete(b.resolve("other.txt"));
        interruptThenExclude("other.txt", "other");
        assertFalse(Files.exists(a.resolve("other.txt")));
        Files.writeString(b.resolve("tracked.txt"), "edited on b");
        interruptThenExclude("tracked.txt", "tracked");
        assertEquals("edited on b", Files.readString(a.resolve("tracked.txt")));
    }

    /** Publishes b's one change, stops a's apply of it at each step, and expects the rule to keep a's bytes. */
    private void interruptThenExclude(String path, String bytes) throws IOException {
        publish(wb);
        new Indexer(wa).poll();
        for (String point : List.of("after-plan", "before-replace")) {
            assertThrows(
                    PublisherRecoveryTest.Killed.class,
                    () -> new Applier(wa, at -> {
                                if (at.equals(point)) throw new PublisherRecoveryTest.Killed(at);
                            })
                            .apply());
            rules(a, path);
            new Applier(wa).apply();
            assertEquals(bytes, Files.readString(a.resolve(path)), point);
            assertTrue(wa.state().reader().unfinishedApplies().isEmpty(), point);
            rules(a, "");
        }
        settle();
    }

    @Test
    void anExcludedFolderStandingWhereATrackedFileWasIsNotADeletion() throws IOException {
        rules(a, "tracked.txt/");
        Files.delete(a.resolve("tracked.txt"));
        Files.createDirectories(a.resolve("tracked.txt"));
        assertEquals("NOTHING_TO_PUBLISH", publish(wa).state());
        Files.delete(b.resolve("tracked.txt"));
        publish(wb);
        pull(wa);
        assertTrue(Files.isDirectory(a.resolve("tracked.txt")));
    }
}
