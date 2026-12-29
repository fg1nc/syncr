package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.Operations;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.state.h2.ConflictRepository;
import io.fginc.syncr.state.h2.StateException;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A path and its conflict copies edited together: one publication, one commit per operation on the path. */
class ConflictCopyEditsTest {

    private static final RepositoryPath HELLO = new RepositoryPath("hello.txt");
    private static final AtomicInteger CLOCK = new AtomicInteger();

    @TempDir
    Path dir;

    private Path a;
    /** The device whose user edits; it holds the path and every copy. */
    private Path b;

    private Identifier repoId;

    private static final class Killed extends RuntimeException {}

    /** Every write gets a time of its own, so that no edit depends on the clock's resolution to be seen. */
    private static void write(Path file, String text) throws IOException {
        Files.writeString(file, text);
        Files.setLastModifiedTime(
                file, FileTime.fromMillis(System.currentTimeMillis() + 10_000L + CLOCK.incrementAndGet() * 1_000L));
    }

    private Path connect(String name) throws IOException {
        Path root = Files.createDirectories(dir.resolve(name));
        Workspace.connect(
                        root,
                        "filesystem",
                        Map.of("root", dir.resolve("store").toString()),
                        repoId,
                        Corpus.PASSPHRASE.toCharArray(),
                        Providers.discover())
                .close();
        return root;
    }

    private static Publisher.Outcome publish(Path root) throws IOException {
        try (Workspace ws = Corpus.open(root)) {
            return new Publisher(ws).publish();
        }
    }

    /** What {@code syncr sync} does, laying the copies out once more at the end. */
    private static Publisher.Outcome sync(Path root) throws IOException {
        try (Workspace ws = Corpus.open(root)) {
            new Indexer(ws).poll();
            new Applier(ws).apply();
            Publisher.Outcome outcome = new Publisher(ws).publish();
            BackendDelivery.of(ws).ifPresent(BackendDelivery::deliverAll);
            new Applier(ws).apply();
            return outcome;
        }
    }

    /** {@code copies + 1} devices write hello.txt apart from each other; B ends up with all of the versions. */
    private void conflict(int copies) throws IOException {
        a = Files.createDirectories(dir.resolve("a"));
        write(a.resolve("hello.txt"), "v1");
        try (Workspace wa = Corpus.init(a, dir.resolve("store"))) {
            repoId = wa.config().repoId();
            assertTrue(new Publisher(wa).publish().published());
        }
        b = connect("b");
        sync(b);
        List<Path> others = new ArrayList<>(List.of(a));
        for (int i = 1; i < copies; i++) {
            Path other = connect("other-" + i);
            sync(other);
            others.add(other);
        }
        for (int i = 0; i < others.size(); i++) {
            write(others.get(i).resolve("hello.txt"), "from device " + i);
            assertTrue(publish(others.get(i)).published());
        }
        write(b.resolve("hello.txt"), "from B");
        sync(b);
        assertEquals(copies, copies(b).size());
        assertEquals("NOTHING_TO_PUBLISH", publish(b).state());
    }

    private static List<Path> copies(Path root) throws IOException {
        try (Stream<Path> files = Files.list(root)) {
            return files.filter(p -> p.getFileName().toString().contains(".syncr-conflict-"))
                    .sorted()
                    .toList();
        }
    }

    @Test
    void onlyMappedCopiesAreArtifactsAndRenamingOnePublishesTheBytes() throws IOException {
        conflict(1);
        Path copy = copies(b).getFirst();
        Path renamed = b.resolve("user.syncr-conflict-backup.txt");
        Files.move(copy, renamed);
        String collision = "user.syncr-collision-backup.txt";
        write(b.resolve(collision), "ordinary collision");
        String invalid = "file.syncr-conflict-" + "a".repeat(25) + "b";
        write(b.resolve(invalid), "invalid padding");
        String orphan = "unknown.syncr-conflict-" + sourceOf(copy).value();
        write(b.resolve(orphan), "no mapping");
        Publisher.Outcome outcome = publish(b);
        assertEquals(3, outcome.files(), outcome.toString());
        assertTrue(outcome.notes().stream().anyMatch(n -> n.contains(orphan) && n.contains("not captured")));
        sync(a);
        for (String name : List.of(renamed.getFileName().toString(), collision, invalid)) {
            assertEquals(Files.readString(b.resolve(name)), Files.readString(a.resolve(name)));
        }
        assertFalse(Files.exists(a.resolve(orphan)));
        assertEquals("no mapping", Files.readString(b.resolve(orphan)));
        assertEquals("NOTHING_TO_PUBLISH", publish(a).state());
    }

    @Test
    void restartWhileApplyingTheOtherClientsResolutionKeepsTheChosenCopy() throws IOException {
        conflict(1);
        sync(a);
        Path copy = copies(b).getFirst();
        String expected = Files.readString(copy);
        VersionId resolution;
        try (Workspace ws = Corpus.open(b)) {
            resolution = new Resolver(ws).resolve(HELLO, sourceOf(copy)).resolution();
        }
        try (Workspace ws = Corpus.open(a)) {
            new Indexer(ws).poll();
            Applier interrupted = new Applier(ws, point -> {
                if (point.equals("after-displace")) throw new Killed();
            });
            assertThrows(Killed.class, interrupted::apply);
        }
        sync(a);
        for (Path root : List.of(a, b)) {
            assertEquals(List.of(expected), onDisk(root));
            assertEquals(resolution, atPath(root));
            assertEquals(1, heads(root).size());
            assertEquals("NOTHING_TO_PUBLISH", publish(root).state());
        }
    }

    @Test
    void aLostConflictMappingCannotAuthorizeReplacingUnpublishedBytes() throws IOException {
        conflict(1);
        Path copy = copies(b).getFirst();
        write(copy, "unpublished bytes");
        try (Workspace ws = Corpus.open(b)) {
            ws.state().transaction(tx -> {
                tx.conflicts().record(HELLO, sourceOf(copy), null, ConflictRepository.State.RESOLVED);
                return null;
            });
            assertTrue(new Applier(ws)
                    .apply().notes().stream()
                            .anyMatch(n -> n.contains(copy.getFileName().toString())));
            Publisher.Outcome outcome = new Publisher(ws).publish();
            assertFalse(outcome.published());
            assertTrue(outcome.notes().stream().anyMatch(n -> n.contains("reserved conflict name")));
            assertEquals("unpublished bytes", Files.readString(copy));
        }
    }

    private static VersionId sourceOf(Path copy) {
        return new VersionId(copy.getFileName().toString().substring("hello.txt.syncr-conflict-".length()));
    }

    private static VersionId atPath(Path root) {
        try (Workspace ws = Corpus.open(root)) {
            return ws.state().reader().materialized().get(HELLO).appliedVersion();
        }
    }

    /** What the user finds: the bytes at the path and in the copies. */
    private static List<String> onDisk(Path root) throws IOException {
        List<String> out = new ArrayList<>();
        if (Files.exists(root.resolve("hello.txt"))) {
            out.add(Files.readString(root.resolve("hello.txt")));
        }
        for (Path copy : copies(root)) {
            out.add(Files.readString(copy));
        }
        return out.stream().sorted().toList();
    }

    private static Set<Version> heads(Path root) {
        try (Workspace ws = Corpus.open(root)) {
            return ws.state().reader().history(HELLO).heads();
        }
    }

    /** The heads as content, or "deleted", each with its parents. */
    private Map<String, Set<VersionId>> parentsByContent(Path root) throws IOException {
        Map<String, Set<VersionId>> out = new java.util.TreeMap<>();
        for (Version head : heads(root)) {
            out.put(head.kind() == Kind.TOMBSTONE ? "deleted" : bytes(root, head.id()), head.parents());
        }
        return out;
    }

    /** The version's bytes, rebuilt from the repository. */
    private String bytes(Path root, VersionId id) throws IOException {
        Path into = Files.createTempDirectory(dir, "restored-");
        try (Workspace ws = Corpus.open(root)) {
            return Files.readString(new History(ws).extract(HELLO, id, into).destination());
        }
    }

    private static void assertDistinctDots(Path root) {
        try (Workspace ws = Corpus.open(root)) {
            Collection<Version> versions = ws.state().reader().history(HELLO).versions();
            Set<Dot> dots = versions.stream().map(Version::dot).collect(Collectors.toSet());
            assertEquals(versions.size(), dots.size(), "one operation per path in a commit");
            assertTrue(new Verifier(ws).verify().ok());
        }
    }

    /** Both devices end with the same heads, show {@code contents}, and have nothing left to say. */
    private void assertConverged(String... contents) throws IOException {
        for (Path root : List.of(b, a, b)) {
            sync(root);
        }
        List<String> expected = Stream.of(contents).sorted().toList();
        for (Path root : List.of(a, b)) {
            assertEquals(expected, onDisk(root), root.toString());
            assertEquals("NOTHING_TO_PUBLISH", publish(root).state(), root.toString());
            assertDistinctDots(root);
        }
        assertEquals(heads(a), heads(b));
        assertEquals(Files.readString(a.resolve("hello.txt")), Files.readString(b.resolve("hello.txt")));
    }

    private static long lastSequence(Path root) {
        try (Workspace ws = Corpus.open(root)) {
            return ws.state().lastReserved();
        }
    }

    @Test
    void aFileAndItsCopyEditedTogetherAreBothPublished() throws IOException {
        conflict(1);
        Path copy = copies(b).getFirst();
        VersionId path = atPath(b);
        long before = lastSequence(b);
        write(copy, "copy edited");
        write(b.resolve("hello.txt"), "path edited");
        write(b.resolve("other.txt"), "unrelated");

        Publisher.Outcome outcome = publish(b);

        assertEquals("PUBLISHED", outcome.state());
        assertEquals(3, outcome.files());
        assertEquals(Optional.of(before + 2), outcome.seq(), "two commits, with the sequences that follow");
        assertEquals(3, outcome.changes().size(), outcome.changes().toString());
        assertEquals(
                Map.of("path edited", Set.of(path), "copy edited", Set.of(sourceOf(copy))),
                parentsByContent(b),
                "each edit supersedes the version its own file held");
        assertConverged("path edited", "copy edited");
        assertEquals("unrelated", Files.readString(a.resolve("other.txt")));
        for (Version head : heads(a)) {
            assertTrue(Set.of("path edited", "copy edited").contains(bytes(a, head.id())));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void severalCopiesOfOnePathAreEachPublished(boolean pathToo) throws IOException {
        conflict(3);
        VersionId path = atPath(b);
        Map<String, Set<VersionId>> expected = new java.util.TreeMap<>();
        for (Path copy : copies(b)) {
            String text = "edit " + expected.size();
            write(copy, text);
            expected.put(text, Set.of(sourceOf(copy)));
        }
        if (pathToo) {
            write(b.resolve("hello.txt"), "path edited");
            expected.put("path edited", Set.of(path));
        }
        long before = lastSequence(b);

        Publisher.Outcome outcome = publish(b);

        assertTrue(outcome.published(), outcome.toString());
        assertEquals(expected.size(), outcome.files());
        assertEquals(before + expected.size(), lastSequence(b));
        Map<String, Set<VersionId>> actual = parentsByContent(b);
        if (!pathToo) {
            assertEquals(4, actual.size());
            actual.keySet().retainAll(expected.keySet());
        }
        assertEquals(expected, actual);
        sync(b);
        assertConverged(onDisk(b).toArray(String[]::new));
        assertTrue(onDisk(a).containsAll(expected.keySet()));
    }

    @Test
    void theSameContentInBothSettlesTheConflict() throws IOException {
        conflict(1);
        VersionId path = atPath(b);
        VersionId source = sourceOf(copies(b).getFirst());
        write(copies(b).getFirst(), "agreed");
        write(b.resolve("hello.txt"), "agreed");
        assertTrue(publish(b).published());
        assertEquals(
                Set.of(Set.of(path), Set.of(source)),
                heads(b).stream().map(Version::parents).collect(Collectors.toSet()));
        assertConverged("agreed");
        try (Workspace ws = Corpus.open(a)) {
            assertTrue(new Conflicts(ws).list().isEmpty(), "equal content is one head");
        }
    }

    @Test
    void aFileAndItsCopyThatSwapContentsStayTwoVersions() throws IOException {
        conflict(1);
        Path copy = copies(b).getFirst();
        VersionId path = atPath(b);
        String atPath = Files.readString(b.resolve("hello.txt"));
        String inCopy = Files.readString(copy);
        write(copy, atPath);
        write(b.resolve("hello.txt"), inCopy);
        assertTrue(publish(b).published());
        assertEquals(Map.of(inCopy, Set.of(path), atPath, Set.of(sourceOf(copy))), parentsByContent(b));
        assertConverged(atPath, inCopy);
    }

    @Test
    void deletingTheFileAndEditingTheCopyKeepsBothOperations() throws IOException {
        conflict(1);
        Path copy = copies(b).getFirst();
        VersionId path = atPath(b);
        write(copy, "copy edited");
        Files.delete(b.resolve("hello.txt"));
        Publisher.Outcome outcome = publish(b);
        assertEquals(1, outcome.tombstones());
        assertEquals(1, outcome.files());
        assertEquals(Map.of("deleted", Set.of(path), "copy edited", Set.of(sourceOf(copy))), parentsByContent(b));
        assertConverged("copy edited");
    }

    @Test
    void deletingTheCopyAndEditingTheFileKeepsTheOtherVersion() throws IOException {
        conflict(1);
        Path copy = copies(b).getFirst();
        String other = Files.readString(copy);
        Files.delete(copy);
        write(b.resolve("hello.txt"), "path edited");
        assertTrue(publish(b).published());
        assertConverged("path edited", other);
    }

    @Test
    void anExcludedFileIsLeftOutAndItsEditedCopyIsPublished() throws IOException {
        conflict(1);
        Path copy = copies(b).getFirst();
        VersionId path = atPath(b);
        write(b.resolve(".syncrignore"), "hello.txt\n");
        write(copy, "copy edited");
        write(b.resolve("hello.txt"), "path edited");
        assertTrue(publish(b).published());
        assertTrue(heads(b).stream().anyMatch(v -> v.id().equals(path)), "the path's own version is untouched");
        assertTrue(parentsByContent(b).containsKey("copy edited"));

        write(b.resolve(".syncrignore"), "# nothing\n");
        assertTrue(publish(b).published());
        assertEquals(Set.of("copy edited", "path edited"), parentsByContent(b).keySet());
        assertConverged("copy edited", "path edited");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFileStillBeingWrittenWaitsWithoutHoldingBackTheOther(boolean pathMoves) throws IOException {
        conflict(1);
        Path copy = copies(b).getFirst();
        Path path = b.resolve("hello.txt");
        write(copy, "copy edited");
        write(path, "path edited");
        Path moving = pathMoves ? path : copy;
        try (Workspace ws = Corpus.open(b)) {
            Publisher.Outcome outcome = new Publisher(ws, point -> {
                        if (point.equals("after-scan")) {
                            append(moving);
                        }
                    })
                    .publish();
            assertTrue(outcome.published(), outcome.toString());
            assertEquals(List.of(moving.getFileName().toString()), outcome.unstable());
        }
        assertEquals(1, publish(b).files(), "the settled file follows");
        assertConverged(Files.readString(copy), Files.readString(path));
    }

    @Test
    void aCopyThatMovesBetweenTheTwoCommitsIsReportedAndFollows() throws IOException {
        conflict(1);
        Path copy = copies(b).getFirst();
        write(copy, "copy edited");
        write(b.resolve("hello.txt"), "path edited");
        try (Workspace ws = Corpus.open(b)) {
            Publisher.Outcome outcome = new Publisher(ws, point -> {
                        if (point.equals("before-next-commit")) {
                            append(copy);
                        }
                    })
                    .publish();
            assertTrue(outcome.published(), outcome.toString());
            assertEquals(1, outcome.files());
            assertEquals(List.of(copy.getFileName().toString()), outcome.unstable());
        }
        assertEquals(1, publish(b).files());
        assertConverged("copy edited, and more", "path edited");
    }

    private static void append(Path file) {
        try {
            Files.writeString(file, ", and more", StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** {@code sync}: the next command applies before it publishes, so the layout may change in between. */
    @ParameterizedTest
    @ValueSource(strings = {"publish", "sync"})
    void aCrashAnywhereBetweenTheCommitsPublishesTheRestOnce(String recovery) throws IOException {
        // Those that recover differently: nothing reserved, reservation dropped, frozen commit resumed, root already
        // up.
        List<String> points = recovery.equals("sync")
                ? List.of("before-next-commit", "after-reserve#1", "after-reserve#2")
                : List.of(
                        "before-next-commit", "after-spool#1", "after-root-put#1", "after-write#2", "after-root-put#2");
        Path base = dir;
        for (String point : points) {
            dir = Files.createDirectories(base.resolve(point.replace('#', '-')));
            conflict(1);
            Path copy = copies(b).getFirst();
            String inCopy = Files.readString(copy);
            VersionId path = atPath(b);
            // The path takes the copy's old content: the edit of the copy must not take that version with it.
            write(copy, "copy edited");
            write(b.resolve("hello.txt"), inCopy);
            String name = point.replaceAll("#.*", "");
            AtomicInteger left = new AtomicInteger(point.endsWith("#2") ? 2 : 1);
            try (Workspace ws = Corpus.open(b)) {
                Publisher publisher = new Publisher(ws, at -> {
                    if (at.equals(name) && left.decrementAndGet() == 0) {
                        throw new Killed();
                    }
                });
                assertThrows(Killed.class, publisher::publish, point);
            }
            Publisher.Outcome outcome = recovery.equals("sync") ? sync(b) : publish(b);
            assertTrue(outcome.published() || point.equals("after-root-put#2"), point + ": " + outcome);
            assertEquals("NOTHING_TO_PUBLISH", publish(b).state(), point + ": one command finishes the work");
            Map<String, Set<VersionId>> heads = parentsByContent(b);
            assertEquals(Set.of(inCopy, "copy edited"), heads.keySet(), point);
            assertEquals(Set.of(path), heads.get(inCopy), point);
            assertEquals(Set.of(sourceOf(copy)), heads.get("copy edited"), point);
            try (Workspace ws = Corpus.open(b)) {
                assertEquals(
                        5,
                        ws.state().reader().history(HELLO).versions().size(),
                        point + ": v1, one version per device, one per edit");
            }
            assertConverged(inCopy, "copy edited");
        }
        dir = base;
    }

    /** The reservation is dropped with its version; the edited copy goes back to standing for its source. */
    @Test
    void anAbandonedEditOfACopyAloneIsPublishedByTheNextRun() throws IOException {
        conflict(1);
        Path copy = copies(b).getFirst();
        String atPath = Files.readString(b.resolve("hello.txt"));
        write(copy, "copy edited");
        try (Workspace ws = Corpus.open(b)) {
            Publisher publisher = new Publisher(ws, at -> {
                if (at.equals("after-write")) {
                    throw new Killed();
                }
            });
            assertThrows(Killed.class, publisher::publish);
        }
        assertTrue(publish(b).published());
        assertEquals(Set.of(sourceOf(copy)), parentsByContent(b).get("copy edited"));
        assertConverged(atPath, "copy edited");
    }

    /** The choice is made on the history without the interrupted edit, and takes the sequence it held. */
    @Test
    void aConflictIsResolvedRightAfterAnInterruptedPublication() throws IOException {
        conflict(1);
        Path copy = copies(b).getFirst();
        VersionId keep = sourceOf(copy);
        String kept = Files.readString(copy);
        long before = lastSequence(b);
        write(b.resolve("other.txt"), "unrelated");
        try (Workspace ws = Corpus.open(b)) {
            Publisher publisher = new Publisher(ws, at -> {
                if (at.equals("after-reserve")) {
                    throw new Killed();
                }
            });
            assertThrows(Killed.class, publisher::publish);
        }
        try (Workspace ws = Corpus.open(b)) {
            new Resolver(ws).resolve(HELLO, keep);
        }
        assertEquals(before + 1, lastSequence(b));
        assertTrue(publish(b).published(), "the unrelated file follows");
        assertConverged(kept);
    }

    /** The refused reservation is one transaction, so a folder that met it carries nothing of it into the next run. */
    @Test
    void aFolderWhoseEarlierAttemptsWereRefusedPublishes() throws IOException {
        conflict(1);
        Path copy = copies(b).getFirst();
        write(copy, "copy edited");
        write(b.resolve("hello.txt"), "path edited");
        long before = lastSequence(b);
        for (int attempt = 0; attempt < 2; attempt++) {
            try (Workspace ws = Corpus.open(b)) {
                List<Version> heads =
                        List.copyOf(ws.state().reader().history(HELLO).heads());
                Dot shared = new Dot(ws.actorId(), before + 1);
                assertThrows(
                        StateException.class,
                        () -> ws.state().transaction(tx -> {
                            tx.outbox().createIntent("2 entries");
                            for (Version head : heads) {
                                tx.versions()
                                        .save(Operations.edit(
                                                new VersionId("same-operation-" + head.id()),
                                                head,
                                                shared,
                                                head.content(),
                                                head.attributes()));
                            }
                            return null;
                        }));
            }
        }
        assertEquals(before, lastSequence(b));
        assertTrue(publish(b).published());
        assertConverged("copy edited", "path edited");
    }

    /** A store that comes back finishes both edits with one more command. */
    @Test
    void anOutageDuringTheFirstCommitDelaysBothEditsAndLosesNeither() throws IOException {
        conflict(1);
        Path copy = copies(b).getFirst();
        write(copy, "copy edited");
        write(b.resolve("hello.txt"), "path edited");
        Path store = dir.resolve("store");
        Path away = dir.resolve("away");
        try (Workspace ws = Corpus.open(b)) {
            Publisher publisher = new Publisher(ws, at -> {
                if (at.equals("after-ready")) {
                    move(store, away);
                    occupy(store);
                }
            });
            try {
                assertFalse(publisher.publish().published());
            } catch (RuntimeException unavailable) {
                // how an outage is reported depends on the provider; what is recorded does not
            }
        }
        Files.delete(store);
        move(away, store);
        assertTrue(publish(b).published());
        assertEquals("NOTHING_TO_PUBLISH", publish(b).state());
        assertConverged("path edited", "copy edited");
    }

    private static void move(Path from, Path to) {
        try {
            Files.move(from, to);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void occupy(Path file) {
        try {
            Files.writeString(file, "not a directory");
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test
    void aFolderThatAlsoServesPeersPublishesBothToItsBackend() throws Exception {
        Assumptions.assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
        b = dir.resolve("b");
        try (Workspace ws = Workspace.initPeer(b, Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE)) {
            repoId = ws.config().repoId();
            write(b.resolve("hello.txt"), "v1");
            assertEquals("LOCAL_COMMITTED", new Publisher(ws).publish().state());
        }
        Files.createDirectories(dir.resolve("store"));
        Workspace.attachBackend(
                        b,
                        "filesystem",
                        Map.of("root", dir.resolve("store").toString()),
                        Corpus.PASSPHRASE.toCharArray(),
                        Providers.discover(),
                        Credentials.none())
                .close();
        sync(b);
        a = connect("a");
        sync(a);
        write(a.resolve("hello.txt"), "from A");
        assertTrue(publish(a).published());
        write(b.resolve("hello.txt"), "from B");
        sync(b);
        assertEquals(1, copies(b).size());
        VersionId path = atPath(b);
        VersionId source = sourceOf(copies(b).getFirst());
        write(copies(b).getFirst(), "copy edited");
        write(b.resolve("hello.txt"), "path edited");
        assertEquals("LOCAL_COMMITTED", publish(b).state());
        assertEquals(Map.of("path edited", Set.of(path), "copy edited", Set.of(source)), parentsByContent(b));
        assertConverged("path edited", "copy edited");
    }

    @Test
    void aSyncThroughTheDaemonPublishesBothEdits() throws Exception {
        conflict(1);
        Path copy = copies(b).getFirst();
        Path pass = Files.writeString(dir.resolve("pass"), Corpus.PASSPHRASE);
        Path config = dir.resolve("config");
        Roots roots = Roots.load(config);
        roots.put(new Roots.Entry(b, Optional.of(pass), Optional.empty()));
        roots.save();
        // Too slow to publish an edit by itself during the test: the request has to.
        LocalSync.Settings local = new LocalSync.Settings(
                Duration.ofHours(1),
                Duration.ofHours(1),
                Duration.ofHours(1),
                Duration.ofHours(1),
                Duration.ofHours(1));
        RemoteSync.Settings remote = new RemoteSync.Settings(Duration.ofHours(1), 0, Duration.ofHours(1));
        try (Daemon daemon =
                Daemon.start(config, roots, Daemon.PassphraseSource.NONE, local, remote, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(30)));
            write(copy, "copy edited");
            write(b.resolve("hello.txt"), "path edited");
            Daemon.Client client = Daemon.connect(config).orElseThrow();
            List<String> reply = client.call("sync " + b);
            assertTrue(reply.getFirst().startsWith("OK"), reply.toString());
            sync(a);
            assertEquals(List.of("copy edited", "path edited"), onDisk(a), "one request published both");
        }
        assertConverged("copy edited", "path edited");
    }

    @Test
    void theWatcherPublishesBothEdits() throws Exception {
        conflict(1);
        Path copy = copies(b).getFirst();
        List<Publisher.Outcome> published = new CopyOnWriteArrayList<>();
        List<String> notes = new CopyOnWriteArrayList<>();
        LocalSync.Listener listener = new LocalSync.Listener() {
            @Override
            public void published(Publisher.Outcome outcome) {
                published.add(outcome);
            }

            @Override
            public void note(String note) {
                notes.add(note);
            }
        };
        LocalSync.Settings settings = new LocalSync.Settings(
                Duration.ofMillis(200),
                Duration.ofSeconds(2),
                Duration.ofMinutes(5),
                Duration.ofMillis(500),
                Duration.ofHours(1));
        try (Workspace ws = Corpus.open(b);
                LocalSync local = LocalSync.start(ws, settings, listener)) {
            assertTrue(local.status().running());
            write(copy, "copy edited");
            write(b.resolve("hello.txt"), "path edited");
            long deadline = System.currentTimeMillis() + 30_000;
            while (published.stream().mapToInt(Publisher.Outcome::files).sum() < 2
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertTrue(published.stream().allMatch(Publisher.Outcome::published), published.toString());
        }
        assertEquals(
                new TreeSet<>(Set.of("copy edited", "path edited")),
                parentsByContent(b).keySet(),
                notes + "");
        assertFalse(notes.stream().anyMatch(n -> n.contains("capture failed")), notes.toString());
        assertConverged("copy edited", "path edited");
    }
}
