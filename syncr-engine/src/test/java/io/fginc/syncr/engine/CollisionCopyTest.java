package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * NS-03 and NS-10 on a live root of a case-insensitive volume. The naming rule
 * is given, so every host runs the same scenarios; a client never holds two
 * joined names under their own spelling, which keeps them valid on hosts that
 * really join them.
 */
class CollisionCopyTest {

    private static final NamingRule JOINS = NamingRule.CASE_INSENSITIVE;
    private static final String MARKER = DestinationPlan.MARKER;

    @TempDir
    Path dir;

    private String store;
    private Identifier repository;
    private long clock = 1_800_000_000_000L;

    @BeforeEach
    void newStore() {
        store = "collision-copy-" + System.nanoTime();
    }

    private Workspace client(String name) throws IOException {
        Path root = dir.resolve(name);
        if (Files.isDirectory(root)) {
            return Corpus.open(root);
        }
        Files.createDirectories(root);
        if (repository == null) {
            Workspace ws = Workspace.init(
                    root,
                    "memory",
                    Map.of("store", store),
                    Corpus.PASSPHRASE.toCharArray(),
                    Corpus.SIZE,
                    Providers.discover());
            repository = ws.config().repoId();
            return ws;
        }
        return Workspace.connect(
                root,
                "memory",
                Map.of("store", store),
                repository,
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover());
    }

    private void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(clock += 2000));
    }

    private void publishAlone(String client, String path, String text) throws IOException {
        try (Workspace ws = client(client)) {
            write(ws.root().resolve(path), text);
            assertTrue(new Publisher(ws).publish().published());
        }
    }

    private static Applier.Report apply(Workspace ws) throws IOException {
        return new Applier(ws, Applier.Hooks.NONE, JOINS).apply();
    }

    /** One pass of the background loop: poll, apply, publish; true when something moved. */
    private boolean pass(String client) throws IOException {
        try (Workspace ws = client(client)) {
            Set<String> before = everything(ws.root());
            int indexed = new Indexer(ws).poll().indexed();
            apply(ws);
            boolean published = new Publisher(ws).publish().published();
            return indexed > 0 || published || !before.equals(everything(ws.root()));
        }
    }

    private void settle(String... clients) throws IOException {
        for (int round = 0; round < 12; round++) {
            boolean moved = false;
            for (String client : clients) {
                moved |= pass(client);
            }
            if (!moved) {
                return;
            }
        }
        throw new AssertionError("still moving after 12 rounds");
    }

    /** Directories too: a renamed one is emptied, removed and created in passes of their own. */
    private static Set<String> everything(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.map(p -> root.relativize(p).toString())
                    .filter(p -> !p.startsWith(".syncr"))
                    .collect(java.util.stream.Collectors.toSet());
        }
    }

    private static Map<String, String> tree(Path root) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                String relative = root.relativize(file).toString().replace('\\', '/');
                if (!relative.startsWith(".syncr")) {
                    out.put(relative, Files.readString(file));
                }
            }
        }
        return out;
    }

    /** Presented files by repository path, with their content. */
    private Map<String, String> repositoryFiles(String client) throws IOException {
        try (Workspace ws = client(client)) {
            Map<String, String> out = new TreeMap<>();
            LocalNames names = LocalNames.load(ws);
            for (Map.Entry<RepositoryPath, Version> e :
                    new Indexer(ws).snapshot().presented().entrySet()) {
                if (e.getValue().kind() == Kind.FILE) {
                    String path = e.getKey().value();
                    String text = Files.readString(names.resolve(path));
                    assertEquals(
                            e.getValue().content().digest(),
                            io.fginc.syncr.format.Sha256.hex(
                                    io.fginc.syncr.format.Sha256.of(text.getBytes(StandardCharsets.UTF_8))),
                            path + " holds its own version");
                    out.put(path, text);
                }
            }
            return out;
        }
    }

    private static String copyIn(Map<String, String> tree) {
        List<String> copies =
                tree.keySet().stream().filter(p -> p.contains(MARKER)).toList();
        assertEquals(1, copies.size(), tree.toString());
        return copies.getFirst();
    }

    private static String original(String copy) {
        return copy.replaceAll("\\.syncr-collision-[^/]*", "");
    }

    @Test
    void applyPreviewAndRestoreAgreeOnEveryName() throws IOException {
        publishAlone("a", "Docs/Note.txt", "1");
        publishAlone("b", "docs/note.txt", "2");
        publishAlone("c", "docs/NOTE.txt", "3");
        publishAlone("d", "DOCS", "a file");
        publishAlone("e", "\u01f0.txt", "4");
        publishAlone("f", "J\u030c.txt", "5");
        settle("a", "b", "c", "d", "e", "f", "g");
        Map<String, String> applied = tree(dir.resolve("g"));
        assertEquals(6, applied.size(), applied.toString());
        for (String client : List.of("a", "b", "c", "d", "e", "f")) {
            assertEquals(applied, tree(dir.resolve(client)), client);
        }
        try (Workspace ws = client("g")) {
            Path into = dir.resolve("restored");
            Restorer restorer = new Restorer(ws, at -> JOINS);
            Restorer.Report preview = restorer.restore(into, true);
            assertFalse(Files.exists(into));
            Restorer.Report report = restorer.restore(into);
            assertEquals(preview, report);
            assertEquals(applied, tree(into));
            assertEquals(6, report.files());
            for (DestinationPlan.Collision collision : report.collisions()) {
                assertTrue(Files.exists(into.resolve(collision.local())), collision.toString());
            }
            assertFalse(report.collisions().isEmpty());
        }
    }

    @Test
    void editingACopyIsAnEditOfItsPath() throws IOException {
        publishAlone("a", "Note.txt", "1");
        publishAlone("b", "note.txt", "2");
        settle("a", "b");
        String copy = copyIn(tree(dir.resolve("a")));
        write(dir.resolve("a").resolve(copy), "edited");
        settle("a", "b");
        Map<String, String> files = repositoryFiles("b");
        assertEquals("edited", files.get(original(copy)));
        assertEquals(2, files.size(), "no path was created or deleted: " + files);
        assertEquals(tree(dir.resolve("a")), tree(dir.resolve("b")));
        try (Workspace ws = client("b")) {
            assertTrue(new Conflicts(ws).list().isEmpty(), "the edit descends from the version it replaced");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Note.txt,note.txt", "Docs/a.txt,docs/b.txt"})
    void removingAGeneratedNameDeletesNothing(String paths) throws IOException {
        publishAlone("a", paths.split(",")[0], "1");
        publishAlone("b", paths.split(",")[1], "2");
        settle("a", "b");
        Map<String, String> before = tree(dir.resolve("a"));
        Path generated = dir.resolve("a").resolve(copyIn(before).replaceAll("(\\.syncr-collision-[^/]*).*", "$1"));
        try (Workspace ws = client("a")) {
            try (Stream<Path> walk = Files.walk(generated)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(p);
                }
            }
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
            apply(ws);
            assertEquals(before, tree(ws.root()), "it is installed again");
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
        }
    }

    @Test
    void anExcludedPathIsLeftAloneUnderItsGeneratedName() throws IOException {
        publishAlone("a", "Note.txt", "1");
        publishAlone("b", "note.txt", "2");
        settle("a", "b");
        String copy = copyIn(tree(dir.resolve("a")));
        write(dir.resolve("a/.syncrignore"), "/" + original(copy) + "\n.syncrignore\n");
        write(dir.resolve("a").resolve(copy), "edited where it is excluded");
        write(dir.resolve("b").resolve(copy), "edited on the other device");
        settle("a", "b");
        assertEquals("edited where it is excluded", tree(dir.resolve("a")).get(copy));
        assertEquals("edited on the other device", repositoryFiles("b").get(original(copy)));
        Files.delete(dir.resolve("a/.syncrignore"));
        settle("a", "b");
        assertEquals(tree(dir.resolve("a")), tree(dir.resolve("b")));
        assertTrue(tree(dir.resolve("b"))
                .values()
                .containsAll(List.of("edited where it is excluded", "edited on the other device")));
    }

    @Test
    void anExcludedFileKeepsItsNameWhenASiblingArrives() throws IOException {
        Map<String, String> before = new TreeMap<>();
        for (int i = 0; i < 8; i++) {
            publishAlone("a", "note" + i + ".txt", "excluded " + i);
            before.put("note" + i + ".txt", "excluded " + i);
        }
        write(dir.resolve("a/.syncrignore"), "note*\n.syncrignore\n");
        for (int i = 0; i < 8; i++) {
            publishAlone("b", "NOTE" + i + ".txt", "arrives " + i);
        }
        settle("a", "b");
        Map<String, String> after = tree(dir.resolve("a"));
        before.forEach((path, text) -> assertEquals(text, after.get(path), path));
        assertEquals(16, repositoryFiles("b").size(), "nothing was published as deleted");
        Files.delete(dir.resolve("a/.syncrignore"));
        settle("a", "b");
        assertEquals(16, repositoryFiles("a").size());
        assertEquals(tree(dir.resolve("a")), tree(dir.resolve("b")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Note.txt,note.txt,NOTE.txt", "Docs/a.txt,docs/b.txt,DOCS/c.txt"})
    void editsNeverRenameAnything(String paths) throws IOException {
        String[] clients = {"a", "b", "c"};
        for (int i = 0; i < 3; i++) {
            publishAlone(clients[i], paths.split(",")[i], "first " + i);
        }
        settle(clients);
        List<String> names = List.copyOf(tree(dir.resolve("a")).keySet());
        assertEquals(2, names.stream().filter(n -> n.contains(MARKER)).count(), names.toString());
        for (int round = 0; round < 3; round++) {
            for (String client : List.of("a", "b")) {
                for (String name : names) {
                    String text = client + " edits " + name + " in round " + round;
                    write(dir.resolve(client).resolve(name), text);
                    settle(client, "c", client.equals("a") ? "b" : "a");
                    for (String device : clients) {
                        Map<String, String> tree = tree(dir.resolve(device));
                        assertEquals(names, List.copyOf(tree.keySet()), device + ", " + text);
                        assertEquals(text, tree.get(name), device);
                    }
                }
            }
        }
        try (Workspace ws = client("c")) {
            Path into = dir.resolve("restored");
            Restorer restorer = new Restorer(ws, at -> JOINS);
            assertEquals(restorer.restore(into, true), restorer.restore(into));
            assertEquals(tree(ws.root()), tree(into));
        }
    }

    @Test
    void aSiblingThatSortsFirstTakesTheNameUntilItGoes() throws IOException {
        publishAlone("a", "Note.txt", "1");
        publishAlone("b", "note.txt", "2");
        settle("a", "b");
        Map<String, String> two = Map.of("Note.txt", "1", DestinationPlan.generated("note.txt"), "2");
        assertEquals(two, tree(dir.resolve("a")));
        publishAlone("c", "NOTE.txt", "3");
        settle("a", "b", "c");
        for (String client : List.of("a", "b", "c")) {
            assertEquals(
                    Map.of(
                            "NOTE.txt",
                            "3",
                            DestinationPlan.generated("Note.txt"),
                            "1",
                            DestinationPlan.generated("note.txt"),
                            "2"),
                    tree(dir.resolve(client)),
                    client);
        }
        Files.delete(dir.resolve("b/NOTE.txt"));
        settle("b", "a", "c");
        for (String client : List.of("a", "b", "c")) {
            assertEquals(two, tree(dir.resolve(client)), client);
        }
    }

    /** A name this version would not generate, but has a record of, is renamed and keeps its content and history. */
    @Test
    void aRecordedNameOfAnOlderFormIsBroughtToTheCurrentOne() throws IOException {
        publishAlone("a", "Note.txt", "1");
        publishAlone("b", "note.txt", "2");
        settle("a", "b");
        Path root = dir.resolve("a");
        Map<String, String> before = tree(root);
        String older = "note.txt" + MARKER + "akmpodkxrp2w7chsb7xu4yvowm";
        Files.move(root.resolve(DestinationPlan.generated("note.txt")), root.resolve(older));
        try (Workspace ws = client("a")) {
            ws.state().transaction(tx -> {
                tx.collisions().place(new RepositoryPath("note.txt"), older);
                return null;
            });
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
        }
        settle("a", "b");
        assertEquals(before, tree(root));
        assertEquals(before, tree(dir.resolve("b")));
    }

    /** Only the exact name syncr gives a path is syncr's; anything else with the marker in it is the user's. */
    @Test
    void aUsersOwnNameThatContainsTheMarkerIsSynchronized() throws IOException {
        publishAlone("a", "Note.txt", "1");
        publishAlone("b", "note.txt", "2");
        settle("a", "b");
        String copy = DestinationPlan.generated("note.txt");
        Map<String, String> own = new TreeMap<>(Map.of(
                "mine.syncr-collision-notes.txt",
                "3",
                copy + ".bak",
                "4",
                "elsewhere/" + copy,
                "5",
                "dir.syncr-collision-x/file.txt",
                "6"));
        for (Map.Entry<String, String> e : own.entrySet()) {
            write(dir.resolve("a").resolve(e.getKey()), e.getValue());
        }
        settle("a", "b");
        Map<String, String> expected = new TreeMap<>(own);
        expected.putAll(Map.of("Note.txt", "1", copy, "2"));
        assertEquals(expected, tree(dir.resolve("b")));
        for (String path : own.keySet()) {
            write(dir.resolve("b").resolve(path), "edited");
        }
        settle("b", "a");
        for (String path : own.keySet()) {
            assertEquals("edited", tree(dir.resolve("a")).get(path), path);
            Files.delete(dir.resolve("a").resolve(path));
        }
        settle("a", "b");
        assertEquals(Map.of("Note.txt", "1", copy, "2"), tree(dir.resolve("b")));
    }

    @Test
    void aGeneratedNameThatIsNotInUseIsReportedAndAnAppliedPathOfThatNameIsNot() throws IOException {
        String name = DestinationPlan.generated("note.txt");
        try (Workspace ws = client("a")) {
            write(ws.root().resolve(name), "left over");
            Publisher.Outcome outcome = new Publisher(ws).publish();
            assertFalse(outcome.published());
            assertTrue(outcome.notes().stream().anyMatch(n -> n.contains(name)), outcome.toString());
            assertEquals("left over", Files.readString(ws.root().resolve(name)));
            // A client that knows nothing of the marker published such a path: it stays an ordinary one.
            RepositoryPath path = new RepositoryPath(name);
            Version applied = io.fginc.syncr.model.Operations.create(
                    new io.fginc.syncr.model.VersionId("v1"),
                    path,
                    new io.fginc.syncr.model.Dot(new io.fginc.syncr.model.ActorId("other"), 1),
                    new io.fginc.syncr.model.Content("00", 1),
                    io.fginc.syncr.model.Attributes.none());
            var ignore = io.fginc.syncr.filesystem.IgnoreRules.load(ws.root());
            var scan =
                    io.fginc.syncr.filesystem.Scanner.fresh(ws.root(), ignore).scan();
            var entry = LocalNames.load(ws)
                    .translate(scan, ignore, Map.of(path, applied))
                    .byPath()
                    .get(path);
            assertFalse(entry.artifact());
        }
    }

    @Test
    void aFolderCopiedFromAnotherDeviceIsRecognised() throws IOException {
        publishAlone("a", "Note.txt", "1");
        publishAlone("b", "note.txt", "2");
        settle("a", "b");
        Map<String, String> before = tree(dir.resolve("a"));
        try (Workspace ws = client("c")) {
            for (Map.Entry<String, String> e : before.entrySet()) {
                Files.copy(
                        dir.resolve("a").resolve(e.getKey()),
                        ws.root().resolve(e.getKey()),
                        java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
        settle("c", "a", "b");
        assertEquals(before, tree(dir.resolve("c")));
        assertEquals(before, tree(dir.resolve("a")));
        assertEquals(Map.of("Note.txt", "1", "note.txt", "2"), repositoryFiles("c"));
    }

    @Test
    void deletingAFileInsideARenamedDirectoryIsAnOrdinaryDeletion() throws IOException {
        publishAlone("a", "Docs/a.txt", "1");
        publishAlone("b", "docs/b.txt", "2");
        settle("a", "b");
        String copy = copyIn(tree(dir.resolve("a")));
        Files.delete(dir.resolve("a").resolve(copy));
        settle("a", "b");
        assertFalse(repositoryFiles("b").containsKey(original(copy)));
        assertEquals(1, repositoryFiles("b").size());
        write(dir.resolve("a").resolve(copy).resolveSibling("new.txt"), "3");
        settle("a", "b");
        assertEquals("3", repositoryFiles("b").get(DestinationPlan.parent(original(copy)) + "/new.txt"));
    }

    @Test
    void theCopyGetsItsOwnNameBackWhenTheOtherFileIsDeleted() throws IOException {
        publishAlone("a", "Note.txt", "1");
        publishAlone("b", "note.txt", "2");
        settle("a", "b");
        Map<String, String> before = tree(dir.resolve("a"));
        String copy = copyIn(before);
        String holder = before.keySet().stream()
                .filter(p -> !p.contains(MARKER))
                .findFirst()
                .orElseThrow();
        Files.delete(dir.resolve("a").resolve(holder));
        settle("a", "b");
        Map<String, String> expected = Map.of(original(copy), before.get(copy));
        assertEquals(expected, tree(dir.resolve("a")));
        assertEquals(expected, tree(dir.resolve("b")));
        assertEquals(expected, repositoryFiles("a"));
        try (Workspace ws = client("a")) {
            assertTrue(ws.state().reader().collisions().isEmpty());
        }
    }

    @Test
    void aNewFileUnderTheNameOfARenamedPathIsReportedNotCaptured() throws IOException {
        publishAlone("a", "Note.txt", "1");
        publishAlone("b", "note.txt", "2");
        settle("a", "b");
        Map<String, String> before = tree(dir.resolve("a"));
        String copy = copyIn(before);
        Path root = dir.resolve("a");
        for (String path : before.keySet()) {
            if (!path.equals(copy)) {
                Files.delete(root.resolve(path));
            }
        }
        try (Workspace ws = client("a")) {
            assertEquals(1, new Publisher(ws).publish().tombstones());
            write(root.resolve(original(copy)), "new");
            Publisher.Outcome outcome = new Publisher(ws).publish();
            assertEquals("NOTHING_TO_PUBLISH", outcome.state());
            assertTrue(outcome.notes().stream().anyMatch(n -> n.contains(copy)), outcome.toString());
            apply(ws);
            assertEquals(Map.of(original(copy), "new", copy, before.get(copy)), tree(root), "both stay");
        }
        Files.move(root.resolve(original(copy)), root.resolve("elsewhere.txt"));
        settle("a", "b");
        assertEquals(Map.of(original(copy), before.get(copy), "elsewhere.txt", "new"), tree(root));
    }

    /** A user's own spelling of a directory never swallows a remote sibling of it, nor deletes it. */
    @Test
    void aRemoteDirectoryIsNotMergedIntoALocalOneOfAnotherSpelling() throws IOException {
        publishAlone("a", "docs/a.txt", "1");
        try (Workspace ws = client("b")) {
            write(ws.root().resolve("Docs/b.txt"), "2");
        }
        settle("b", "a");
        assertEquals(Map.of("docs/a.txt", "1", "Docs/b.txt", "2"), repositoryFiles("a"));
        assertEquals(tree(dir.resolve("a")), tree(dir.resolve("b")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Docs/a.txt,docs/a.txt", "docs/a.txt,Docs/a.txt", "n.txt,N.txt", "N.txt,n.txt"})
    void aRenameThatOnlyChangesCaseReachesOtherDevices(String paths) throws IOException {
        String from = paths.split(",")[0];
        String to = paths.split(",")[1];
        publishAlone("a", from, "1");
        settle("a", "b");
        Path root = dir.resolve("a");
        String first = from.split("/")[0];
        Files.move(root.resolve(first), dir.resolve("moving"));
        Files.move(dir.resolve("moving"), root.resolve(to.split("/")[0]));
        settle("a", "b");
        assertEquals(Map.of(to, "1"), tree(root));
        assertEquals(Map.of(to, "1"), tree(dir.resolve("b")));
        assertEquals(Map.of(to, "1"), repositoryFiles("b"));
    }

    @Test
    void anUnpublishedLocalFileOfTheSameNameIsKeptThenSettled() throws IOException {
        publishAlone("a", "Note.txt", "1");
        try (Workspace ws = client("b")) {
            write(ws.root().resolve("note.txt"), "never published");
        }
        settle("b", "a");
        assertEquals(Map.of("Note.txt", "1", "note.txt", "never published"), repositoryFiles("a"));
        assertEquals(tree(dir.resolve("a")), tree(dir.resolve("b")));
    }

    @Test
    void aConcurrentEditOfARenamedPathKeepsItsConflictCopyBesideIt() throws IOException {
        publishAlone("a", "Docs/a.txt", "1");
        publishAlone("b", "docs/b.txt", "2");
        settle("a", "b");
        String copy = copyIn(tree(dir.resolve("a")));
        write(dir.resolve("a").resolve(copy), "from a");
        write(dir.resolve("b").resolve(copy), "from b");
        try (Workspace ws = client("a")) {
            new Publisher(ws).publish();
        }
        settle("b", "a");
        Map<String, String> tree = tree(dir.resolve("a"));
        assertEquals(tree, tree(dir.resolve("b")));
        assertEquals(3, tree.size(), tree.toString());
        String conflict = tree.keySet().stream()
                .filter(p -> p.contains(".syncr-conflict-"))
                .findFirst()
                .orElseThrow();
        assertEquals(DestinationPlan.parent(copy), DestinationPlan.parent(conflict));
        assertTrue(tree.values().containsAll(List.of("from a", "from b")), tree.toString());
        try (Workspace ws = client("a")) {
            RepositoryPath path = new RepositoryPath(original(copy));
            new Resolver(ws)
                    .resolve(
                            path,
                            new Conflicts(ws)
                                    .list()
                                    .getFirst()
                                    .sides()
                                    .getLast()
                                    .representative()
                                    .id());
        }
        settle("a", "b");
        assertEquals(2, tree(dir.resolve("a")).size());
        assertEquals(tree(dir.resolve("a")), tree(dir.resolve("b")));
    }

    static Stream<Arguments> interruptedChanges() {
        List<Arguments> all = new ArrayList<>();
        for (String paths : List.of("Note.txt,note.txt", "Docs/a.txt,docs/b.txt")) {
            for (boolean deletion : new boolean[] {true, false}) {
                for (boolean edited : new boolean[] {true, false}) {
                    for (String point : List.of("before-displace", "after-displace")) {
                        all.add(Arguments.of(paths, deletion, edited, point));
                    }
                }
                all.add(Arguments.of(paths, deletion, false, deletion ? "after-settle" : "after-replace"));
            }
        }
        return all.stream();
    }

    /** The file that waits aside comes back under the generated name, never under the name of the sibling. */
    @ParameterizedTest
    @MethodSource("interruptedChanges")
    void aCrashWhileARenamedPathIsReplacedOrRemoved(String paths, boolean deletion, boolean edited, String point)
            throws IOException {
        String[] both = paths.split(",");
        publishAlone("a", both[0], "1");
        publishAlone("c", both[1], "2");
        settle("b");
        Map<String, String> before = tree(dir.resolve("b"));
        String copy = copyIn(before);
        String path = original(copy);
        String sibling = path.equals(both[0]) ? both[1] : both[0];
        // Neither author has seen the other's file, so the path has its own name there.
        String author = path.equals(both[0]) ? "a" : "c";
        try (Workspace ws = client(author)) {
            if (deletion) {
                Files.delete(ws.root().resolve(path));
            } else {
                write(ws.root().resolve(path), "changed remotely");
            }
            assertTrue(new Publisher(ws).publish().published());
        }
        Path file = dir.resolve("b").resolve(copy);
        try (Workspace ws = client("b")) {
            new Indexer(ws).poll();
            Applier applier = new Applier(
                    ws,
                    at -> {
                        try {
                            if (edited && at.equals("before-displace")) {
                                write(file, "edited late");
                            }
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                        if (at.equals(point)) {
                            throw new Crash();
                        }
                    },
                    JOINS);
            assertThrows(Crash.class, applier::apply);
            assertEquals(1, ws.state().reader().unfinishedApplies().size());
        }
        try (Workspace ws = client("b")) {
            // The daemon scans before it applies. Finished work has no file aside, only bookkeeping to come.
            if (edited || !point.equals(deletion ? "after-settle" : "after-replace")) {
                assertEquals(edited, new Publisher(ws).publish().published());
            }
            assertEquals(
                    before.get(sibling), Files.readString(LocalNames.load(ws).resolve(sibling)));
            if (edited) {
                assertEquals("edited late", Files.readString(file));
            } else if (point.equals("after-displace")) {
                assertEquals(before.get(copy), Files.readString(file));
            }
            apply(ws);
            assertTrue(ws.state().reader().unfinishedApplies().isEmpty());
        }
        settle("b");
        List<String> expected = new ArrayList<>(List.of(before.get(sibling)));
        if (edited) {
            expected.add("edited late");
        }
        if (!deletion) {
            expected.add("changed remotely");
        }
        Map<String, String> after = tree(dir.resolve("b"));
        assertEquals(
                expected.stream().sorted().toList(),
                after.values().stream().sorted().toList(),
                after.toString());
        assertEquals(deletion && !edited ? 1 : 2, repositoryFiles("b").size());
    }

    private static final class Crash extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    /** The device whose file has to move is the one interrupted, on both sides of the rename. */
    @ParameterizedTest
    @ValueSource(strings = {"before-collision-rename", "after-collision-rename"})
    void anInterruptedRenameIsNeverADeletion(String point) throws IOException {
        publishAlone("a", "Note.txt", "1");
        publishAlone("b", "note.txt", "2");
        String loser;
        try (Workspace ws = client("probe")) {
            new Indexer(ws).poll();
            String path = DestinationPlan.of(new Indexer(ws).snapshot().presented(), JOINS)
                    .collisions()
                    .getFirst()
                    .path()
                    .value();
            loser = path.equals("Note.txt") ? "a" : "b";
        }
        try (Workspace ws = client(loser)) {
            new Indexer(ws).poll();
            assertThrows(
                    Crash.class,
                    () -> new Applier(
                                    ws,
                                    at -> {
                                        if (at.equals(point)) throw new Crash();
                                    },
                                    JOINS)
                            .apply());
        }
        try (Workspace ws = client(loser)) {
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
        }
        settle("a", "b");
        assertEquals(Map.of("Note.txt", "1", "note.txt", "2"), repositoryFiles("a"));
        assertEquals(tree(dir.resolve("a")), tree(dir.resolve("b")));
    }

    @Test
    void aNameTooLongForItsSuffixStopsARestoreBeforeItWrites() throws IOException {
        String longName = "n".repeat(240);
        publishAlone("a", longName, "1");
        publishAlone("b", "N".repeat(240), "2");
        publishAlone("b", "z.txt", "3");
        try (Workspace ws = client("c")) {
            new Indexer(ws).poll();
            Path into = dir.resolve("restored");
            for (boolean preview : new boolean[] {true, false}) {
                EngineException refused =
                        assertThrows(EngineException.class, () -> new Restorer(ws, at -> JOINS).restore(into, preview));
                assertTrue(refused.getMessage().contains("too long"), refused.getMessage());
                assertFalse(Files.exists(into));
            }
            Applier.Report report = apply(ws);
            assertTrue(
                    report.notes().stream().anyMatch(n -> n.contains("too long")),
                    report.notes().toString());
            assertEquals(2, tree(ws.root()).size(), "one of the two, and the file nothing collides with");
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
        }
    }

    @Test
    void aRebuiltRootRecognisesItsGeneratedNames() throws IOException {
        publishAlone("a", "Note.txt", "same bytes");
        publishAlone("b", "note.txt", "same bytes");
        settle("a", "b");
        Path root = dir.resolve("a");
        Map<String, String> before = tree(root);
        Config kit = Config.load(root);
        Files.move(Config.stateDirectory(root), root.resolve(".syncr.broken-test"));
        try (Workspace ws = Workspace.rejoin(
                root, kit, Corpus.PASSPHRASE.toCharArray(), Providers.discover(), Credentials.none())) {
            new Indexer(ws).poll();
            Rebuilder.Report report = new Rebuilder(ws, JOINS).rebuild();
            assertEquals(2, report.adopted(), report.toString());
            assertEquals(0, report.installed(), report.toString());
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
            assertTrue(new Verifier(ws).verify().ok());
        }
        assertEquals(before, tree(root));
    }

    @Test
    void theFolderListingShowsRepositoryNames() throws IOException {
        publishAlone("a", "Note.txt", "1");
        publishAlone("b", "note.txt", "2");
        settle("a", "b");
        try (Workspace ws = client("a")) {
            List<Browser.Entry> entries =
                    new Browser(ws).list(java.util.Optional.empty()).entries();
            assertEquals(
                    List.of("Note.txt", "note.txt"),
                    entries.stream().map(Browser.Entry::name).toList());
            assertTrue(entries.stream().allMatch(e -> e.state() == Browser.State.SYNCED), entries.toString());
        }
    }

    /** A retained peer root counts a path under its generated name as applied. */
    @Test
    void aPeerRootReportsItselfApplied() throws IOException {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
        try (Workspace ws = Workspace.initPeer(dir.resolve("peer"), Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE)) {
            // One author can only hold both names in turn on a volume that joins them.
            write(ws.root().resolve("Note.txt"), "1");
            new Publisher(ws).publish();
            Files.move(ws.root().resolve("Note.txt"), dir.resolve("away"));
            write(ws.root().resolve("other.txt"), "2");
            ws.state().transaction(tx -> {
                tx.collisions().place(new RepositoryPath("Note.txt"), "Note.txt" + MARKER + "x");
                return null;
            });
            Files.move(dir.resolve("away"), ws.root().resolve("Note.txt" + MARKER + "x"));
            assertEquals(1, new Publisher(ws).publish().files(), "only the new file");
            new PeerProgress(ws).reconcile();
            assertEquals("APPLIED", new PeerProgress(ws).application().state());
        }
    }

    /** Random work on names that join, three devices: everything ends equal and nothing is lost. */
    @ParameterizedTest
    @ValueSource(longs = {2, 5, 20, 212})
    void randomWorkConverges(long seed) throws IOException {
        Random random = new Random(seed);
        String[] clients = {"a", "b", "c"};
        String[] paths = {"n.txt", "N.txt", "d/x", "D/x", "D/X", "d/y"};
        List<String> log = new ArrayList<>();
        Set<RepositoryPath> deleted = new HashSet<>();
        for (int step = 0; step < 40; step++) {
            String client = clients[random.nextInt(clients.length)];
            Path root = dir.resolve(client);
            if (!Files.isDirectory(root)) {
                client(client).close();
            }
            List<String> present = List.copyOf(tree(root).keySet());
            int action = random.nextInt(4);
            if (action == 0 && !present.isEmpty()) {
                String path = present.get(random.nextInt(present.size()));
                if (path.contains(".syncr-conflict-")) {
                    continue; // one author cannot publish two sides of a path in one commit
                }
                write(root.resolve(path), "edit " + step);
                log.add(client + " edits " + path);
            } else if (action == 1 && !present.isEmpty()) {
                String path = present.get(random.nextInt(present.size()));
                try (Workspace ws = client(client)) {
                    deleted.add(LocalNames.load(ws).repository().apply(new RepositoryPath(path)));
                }
                Files.delete(root.resolve(path));
                log.add(client + " deletes " + path);
            } else if (action == 2) {
                String path = paths[random.nextInt(paths.length)];
                String key = NamingRule.fold(path);
                boolean taken;
                try (Stream<Path> walk = Files.walk(root)) {
                    taken = walk.map(p -> root.relativize(p).toString().replace('\\', '/'))
                            .anyMatch(p -> !p.isEmpty()
                                    && (NamingRule.fold(p).equals(key)
                                            || (path.contains("/")
                                                    && NamingRule.fold(p).equals("d")
                                                    && !p.equals(path.substring(0, 1)))));
                }
                try (Workspace ws = client(client)) {
                    // Covered by aNewFileUnderTheNameOfARenamedPathIsReportedNotCaptured.
                    taken |= !LocalNames.load(ws).local(path).equals(path);
                }
                if (!taken) {
                    write(root.resolve(path), "new " + step);
                    log.add(client + " creates " + path);
                }
            } else {
                pass(client);
                log.add(client + " syncs " + tree(root));
            }
        }
        try {
            settle(clients);
            Map<String, String> expected = repositoryFiles("a");
            for (String client : clients) {
                assertEquals(expected, repositoryFiles(client), client);
                assertEquals(tree(dir.resolve("a")), tree(dir.resolve(client)), client);
            }
            try (Workspace ws = client("a")) {
                var index = new Indexer(ws).snapshot();
                index.histories().forEach((path, history) -> {
                    if (history.versions().stream().anyMatch(v -> v.kind() == Kind.TOMBSTONE)) {
                        assertTrue(deleted.contains(path), path + " was published as deleted, and nobody deleted it");
                    }
                });
            }
        } catch (AssertionError | IOException | RuntimeException e) {
            throw new AssertionError("seed " + seed + "\n" + String.join("\n", log), e);
        }
    }
}
