package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.format.Changeset;
import io.fginc.syncr.format.ChangesetRecord;
import io.fginc.syncr.format.Checkpoint;
import io.fginc.syncr.format.ObjectRef;
import io.fginc.syncr.format.ObjectSealer;
import io.fginc.syncr.format.RepositoryWriter;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.Attributes;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.Operations;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.state.h2.CommitLog;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.testkit.MemoryStores;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * SYN-026: a device's checkpoint stands in for the commits it covers, on a new device and on one that
 * comes back after they left the storage. One that cannot be trusted changes nothing.
 */
class CheckpointsTest {

    private static final RepositoryPath NOTES = new RepositoryPath("notes.txt");

    @TempDir
    Path dir;

    private long clock = System.currentTimeMillis() + 60_000;

    @AfterEach
    void forget() {
        MemoryStores.forget("checkpoints");
        MemoryStores.forget("rebuild");
    }

    private void write(Path root, String name, String text) throws IOException {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(clock += 2_000));
    }

    private static Workspace init(Path root, String store) {
        return Workspace.init(
                root,
                "memory",
                Map.of("store", store),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover());
    }

    private Workspace init(String name) throws IOException {
        return init(Files.createDirectories(dir.resolve(name)), "checkpoints");
    }

    private Workspace connect(String name, Workspace other) throws IOException {
        return Workspace.connect(
                Files.createDirectories(dir.resolve(name)),
                "memory",
                Map.of("store", "checkpoints"),
                other.config().repoId(),
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover());
    }

    private void publish(Workspace ws, String name, String text) throws IOException {
        write(ws.root(), name, text);
        Publisher.Outcome outcome = new Publisher(ws).publish();
        assertTrue(outcome.published(), outcome.toString());
    }

    private static Indexer.PollReport receive(Workspace ws) throws IOException {
        Indexer.PollReport poll = new Indexer(ws).poll();
        new Applier(ws).apply();
        return poll;
    }

    private static String read(Workspace ws, String name) throws IOException {
        return Files.readString(ws.root().resolve(name));
    }

    private static int commits(Workspace ws, CommitLog.State state) {
        return (int) ws.state().transaction(tx -> tx.commitLog().all()).stream()
                .filter(e -> e.state() == state)
                .count();
    }

    private static void dropCommit(Workspace ws, Identifier actor, long seq) {
        Forged.drop(ws, new ObjectKey(ObjectSealer.commitNamespace(actor, seq), ObjectSealer.commitName(seq)));
    }

    private static boolean noted(Indexer.PollReport poll, String text) {
        return poll.notes().stream().anyMatch(n -> n.contains(text));
    }

    @Test
    void aFreshClientAdoptsTheCheckpointAndIndexesOnlyTheTail() throws IOException {
        try (Workspace a = init("a")) {
            for (int i = 1; i <= 5; i++) {
                write(a.root(), "docs/f" + i + ".txt", "file " + i);
                publish(a, "notes.txt", "v" + i);
            }
            Files.delete(a.root().resolve("docs/f1.txt"));
            new Publisher(a).publish();
            Checkpoints checkpoints = new Checkpoints(a);
            assertFalse(checkpoints.due(), "6 commits are below the threshold");
            Checkpoints.Written written = checkpoints.write().orElseThrow();
            assertEquals(1, written.number());
            assertEquals(6, written.lastSeq());
            assertTrue(written.versions() >= 11, "every retained version, not only heads: " + written);
            assertEquals(6, checkpoints.available().getFirst().checkpoint().lastSeq());
            assertEquals(0, checkpoints.write().orElseThrow().objects(), "nothing new to cover");
            publish(a, "notes.txt", "v6");
            publish(a, "after.txt", "late");
            try (Workspace b = connect("b", a)) {
                Indexer.PollReport poll = receive(b);
                assertTrue(noted(poll, "restored checkpoint"), poll.toString());
                assertEquals(2, poll.indexed(), "only the commits above the checkpoint are read: " + poll);
                assertEquals(8, commits(b, CommitLog.State.INDEXED));
                assertEquals("v6", read(b, "notes.txt"));
                assertEquals("late", read(b, "after.txt"));
                assertFalse(Files.exists(b.root().resolve("docs/f1.txt")), "the deletion before the checkpoint holds");
                assertEquals(6, new History(b).list(NOTES).size(), "history survived the checkpoint");
                assertEquals(0, new Indexer(b).poll().indexed(), "idempotent");
                assertTrue(new Verifier(b).verify().ok());
            }
        }
    }

    @Test
    void aDeviceWritesACheckpointEveryFiftyCommits() throws IOException {
        try (Workspace a = init("a")) {
            Checkpoints checkpoints = new Checkpoints(a);
            for (int i = 1; i <= Checkpoints.COMMITS_BETWEEN_CHECKPOINTS; i++) {
                assertEquals(Optional.empty(), checkpoints.writeIfDue());
                publish(a, "notes.txt", "v" + i);
            }
            assertEquals(50, checkpoints.writeIfDue().orElseThrow().lastSeq());
            publish(a, "notes.txt", "one more");
            assertEquals(Optional.empty(), checkpoints.writeIfDue(), "the count starts again");
        }
    }

    /** Two devices edit the same file in turn, so each checkpoint names versions that only the other one holds. */
    @Test
    void checkpointsStandInForCommitsThatLeftTheStorage() throws IOException {
        try (Workspace a = init("a");
                Workspace b = connect("b", a);
                Workspace late = connect("late", a)) {
            publish(a, "notes.txt", "1 from a");
            receive(late);
            assertEquals("1 from a", read(late, "notes.txt"));
            for (int i = 2; i <= 4; i++) {
                receive(b);
                publish(b, "notes.txt", i + " from b");
                receive(a);
                publish(a, "notes.txt", i + " from a");
            }
            assertEquals(4, new Checkpoints(a).write().orElseThrow().lastSeq());
            assertEquals(3, new Checkpoints(b).write().orElseThrow().lastSeq());
            publish(a, "notes.txt", "last from a");
            for (long seq = 1; seq < 4; seq++) dropCommit(a, a.actor(), seq);
            for (long seq = 1; seq < 3; seq++) dropCommit(a, b.actor(), seq);

            Indexer.PollReport poll = receive(late);
            assertEquals("last from a", read(late, "notes.txt"), poll.toString());
            assertEquals(0, poll.pending(), poll.toString());
            assertEquals(0, poll.invalid(), poll.toString());
            assertTrue(noted(poll, "restored checkpoint"), poll.toString());
            assertEquals(8, commits(late, CommitLog.State.INDEXED));
            publish(late, "notes.txt", "from the late one");

            try (Workspace fresh = connect("fresh", a)) {
                receive(fresh);
                assertEquals("from the late one", read(fresh, "notes.txt"));
                assertEquals(9, new History(fresh).list(NOTES).size());
                assertTrue(new Conflicts(fresh).list().isEmpty());
            }
            receive(a);
            assertEquals("from the late one", read(a, "notes.txt"));
        }
    }

    /** The number after {@code seq} is there and {@code seq} is not: something is missing, and nothing hides it. */
    @Test
    void withoutACheckpointAMissingCommitKeepsTheNextOnesWaiting() throws IOException {
        try (Workspace a = init("a");
                Workspace b = connect("b", a)) {
            publish(a, "notes.txt", "v1");
            publish(a, "notes.txt", "v2");
            dropCommit(a, a.actor(), 1);
            Indexer.PollReport poll = receive(b);
            assertEquals(1, poll.pending());
            assertFalse(Files.exists(b.root().resolve("notes.txt")));
        }
    }

    @Test
    void aVersionWithoutContentStaysInTheHistoryAndDeletesNothing() throws IOException {
        try (Workspace a = init("a")) {
            publish(a, "notes.txt", "first");
            publish(a, "notes.txt", "second");
            publish(a, "other.txt", "content that was given up");
            try (Workspace holder = connect("holder", a)) {
                receive(holder);
                Forged.put(
                        a,
                        checkpoint(
                                a,
                                1,
                                Optional.empty(),
                                records(a).stream()
                                        .map(r -> r.version().dot().sequence() == 2
                                                ? r
                                                : ChangesetRecord.withoutContent(r.version()))
                                        .toList()));
                dropCommit(a, a.actor(), 1);
                dropCommit(a, a.actor(), 2);
                dropCommit(a, a.actor(), 3);
                try (Workspace fresh = connect("fresh", a)) {
                    assertTrue(noted(receive(fresh), "restored checkpoint"));
                    assertEquals("second", read(fresh, "notes.txt"));
                    assertFalse(Files.exists(fresh.root().resolve("other.txt")), "nobody can send it");
                    assertEquals(2, new History(fresh).list(NOTES).size());
                    Version first = new Indexer(fresh)
                            .snapshot().histories().get(NOTES).versions().stream()
                                    .filter(v -> v.dot().sequence() == 1)
                                    .findFirst()
                                    .orElseThrow();
                    EngineException gone = assertThrows(
                            EngineException.class,
                            () -> new History(fresh).extract(NOTES, first.id(), dir.resolve("old.txt")));
                    assertTrue(gone.getMessage().contains("is no longer kept"), gone.getMessage());
                    publish(fresh, "mine.txt", "a new device works as usual");
                }
                receive(holder);
                assertEquals("content that was given up", read(holder, "other.txt"), "never taken for a deletion");
                assertEquals("a new device works as usual", read(holder, "mine.txt"));
                receive(a);
                assertEquals("content that was given up", read(a, "other.txt"));
            }
        }
    }

    private static List<ChangesetRecord> records(Workspace ws) {
        List<ChangesetRecord> out = new ArrayList<>();
        for (long seq = 1; seq <= ws.state().lastReserved(); seq++) {
            out.addAll(ws.reader()
                    .readChangeset(
                            ws.fetcher(),
                            ws.reader()
                                    .readCommit(ws.fetcher(), ws.actor(), seq)
                                    .commit()));
        }
        return out;
    }

    private static RepositoryWriter.CheckpointSet checkpoint(
            Workspace ws, long number, Optional<byte[]> previous, List<ChangesetRecord> records) {
        long last = ws.state().lastReserved();
        return ws.writer()
                .writeCheckpoint(
                        ws.config().repoId(),
                        ws.epoch(),
                        number,
                        previous,
                        last,
                        ws.reader().commitHash(ws.fetcher(), ws.actor(), last).orElseThrow(),
                        records,
                        0);
    }

    /** Writes a bad checkpoint of {@code a} with the keys of {@code a} and of {@code b}, another member. */
    private interface Attack {
        void on(Workspace a, Workspace b) throws IOException;
    }

    @TestFactory
    Stream<DynamicTest> aCheckpointThatCannotBeTrustedChangesNothing() {
        Map<String, Attack> attacks = new java.util.LinkedHashMap<>();
        attacks.put("was signed by", (a, b) -> {
            Checkpoint honest = checkpoint(a, 1, Optional.empty(), records(a)).checkpoint();
            Forged.put(b, Forged.checkpoint(b, honest));
        });
        attacks.put("was written by another device", (a, b) -> {
            Checkpoint honest = checkpoint(a, 1, Optional.empty(), records(a)).checkpoint();
            Forged.put(
                    b,
                    Forged.checkpoint(
                            b, edited(honest, honest.repoId(), b.actor(), honest.epoch(), honest.lastHash())));
        });
        attacks.put("authentication", (a, b) -> {
            RepositoryWriter.CheckpointSet honest = checkpoint(a, 1, Optional.empty(), records(a));
            honest.pages().forEach(page -> Forged.put(a, page));
            a.provider()
                    .put(
                            new ObjectKey(Checkpoint.namespace(a.actor()), Checkpoint.name(2)),
                            honest.root().bytes()); // replayed under the next number
        });
        attacks.put(
                "the one before it cannot be read",
                (a, b) -> // numbers 1 and 2 never existed
                Forged.put(a, checkpoint(a, 3, Optional.of(Sha256.of(new byte[] {7})), records(a))));
        attacks.put("does not continue the one before it", (a, b) -> {
            RepositoryWriter.CheckpointSet first = checkpoint(a, 1, Optional.empty(), records(a));
            Forged.put(a, first);
            deletePage(a, first);
            Forged.put(a, checkpoint(a, 2, Optional.of(Sha256.of(new byte[] {7})), records(a)));
        });
        attacks.put("missing object", (a, b) -> { // truncated: a page of it is gone
            RepositoryWriter.CheckpointSet honest = checkpoint(a, 1, Optional.empty(), records(a));
            Forged.put(a, honest);
            deletePage(a, honest);
        });
        attacks.put("instead of", (a, b) -> { // truncated: it says how many versions there should be
            Checkpoint honest = checkpoint(a, 1, Optional.empty(), records(a)).checkpoint();
            Changeset.Written fewer =
                    Changeset.write(records(a).subList(0, 1), a.sealer().forAuthor(a.actor()));
            fewer.pages().forEach(page -> Forged.put(a, page));
            Forged.put(a, Forged.checkpoint(a, withRoot(honest, fewer.root())));
        });
        attacks.put("another repository", (a, b) -> {
            Checkpoint honest = checkpoint(a, 1, Optional.empty(), records(a)).checkpoint();
            Identifier elsewhere = Identifier.random(RandomSource.secure());
            Forged.put(
                    a, Forged.checkpoint(a, edited(honest, elsewhere, a.actor(), honest.epoch(), honest.lastHash())));
        });
        attacks.put("after a passphrase change", (a, b) -> {
            Checkpoint honest = checkpoint(a, 1, Optional.empty(), records(a)).checkpoint();
            Forged.put(
                    a,
                    Forged.checkpoint(
                            a, edited(honest, honest.repoId(), a.actor(), honest.epoch() + 1, honest.lastHash())));
        });
        attacks.put("the storage holds another commit", (a, b) -> {
            RepositoryWriter.CheckpointSet honest = checkpoint(a, 1, Optional.empty(), records(a));
            Forged.put(a, honest);
            ObjectKey root =
                    new ObjectKey(honest.root().namespace(), honest.root().name());
            Forged.drop(a, root);
            Forged.put(
                    a,
                    Forged.checkpoint(
                            a,
                            edited(
                                    honest.checkpoint(),
                                    a.config().repoId(),
                                    a.actor(),
                                    a.epoch(),
                                    Sha256.of(new byte[] {9}))));
        });
        attacks.put("outside the history it covers", (a, b) -> {
            List<ChangesetRecord> more = new ArrayList<>(records(a));
            more.add(outside(a, 9, "never published"));
            Forged.put(a, checkpoint(a, 1, Optional.empty(), more));
        });
        attacks.put("uses data that another device uploaded", (a, b) -> {
            publish(b, "theirs.txt", "uploaded by b");
            ChangesetRecord theirs = records(b).getFirst();
            Version borrower = new Version(
                    new VersionId(Identifier.random(RandomSource.secure()).encoded()),
                    new RepositoryPath("borrowed.txt"),
                    theirs.version().kind(),
                    new Dot(a.actorId(), 1),
                    io.fginc.syncr.model.VersionVector.empty().with(a.actorId(), 1),
                    java.util.Set.of(),
                    theirs.version().content(),
                    theirs.version().attributes());
            Changeset.Written written = Changeset.write(
                    List.of(ChangesetRecord.of(borrower, theirs.manifest().orElseThrow())),
                    a.sealer().forAuthor(a.actor()));
            written.pages().forEach(page -> Forged.put(a, page));
            Checkpoint honest = checkpoint(a, 1, Optional.empty(), records(a)).checkpoint();
            Forged.put(
                    a,
                    Forged.checkpoint(
                            a,
                            new Checkpoint(
                                    honest.repoId(),
                                    honest.epoch(),
                                    honest.writer(),
                                    honest.subject(),
                                    1,
                                    honest.lastSeq(),
                                    honest.lastHash(),
                                    Optional.empty(),
                                    1,
                                    written.root(),
                                    1,
                                    0)));
        });
        return attacks.entrySet().stream()
                .map(attack -> DynamicTest.dynamicTest(attack.getKey(), () -> {
                    MemoryStores.forget("checkpoints");
                    Path here = Files.createTempDirectory(dir, "attack");
                    try (Workspace a = init(here.getFileName() + "/a");
                            Workspace b = connect(here.getFileName() + "/b", a);
                            Workspace fresh = connect(here.getFileName() + "/fresh", a)) {
                        publish(a, "notes.txt", "v1");
                        publish(a, "notes.txt", "v2");
                        attack.getValue().on(a, b);
                        List<String> notes = new ArrayList<>();
                        assertFalse(new Checkpoints(fresh).adoptIfFresh(notes), notes.toString());
                        assertTrue(
                                notes.stream().anyMatch(n -> n.contains(attack.getKey())),
                                "refused for its own reason: " + notes);
                        assertEquals(0, commits(fresh, CommitLog.State.INDEXED));
                        assertTrue(new Indexer(fresh).snapshot().histories().isEmpty());
                        // The commits are still there, so the folder is complete all the same.
                        receive(fresh);
                        assertEquals("v2", read(fresh, "notes.txt"));
                        assertEquals(2, new History(fresh).list(NOTES).size());
                        assertFalse(Files.exists(fresh.root().resolve("borrowed.txt")));
                    }
                }));
    }

    private static Checkpoint edited(Checkpoint c, Identifier repoId, Identifier writer, int epoch, byte[] lastHash) {
        return new Checkpoint(
                repoId,
                epoch,
                writer,
                c.subject(),
                c.number(),
                c.lastSeq(),
                lastHash,
                c.previousHash(),
                c.ownObjectsFrom(),
                c.changesetRoot(),
                c.versionCount(),
                c.displayTimestamp());
    }

    private static Checkpoint withRoot(Checkpoint c, ObjectRef root) {
        return new Checkpoint(
                c.repoId(),
                c.epoch(),
                c.writer(),
                c.subject(),
                c.number(),
                c.lastSeq(),
                c.lastHash(),
                c.previousHash(),
                c.ownObjectsFrom(),
                root,
                c.versionCount(),
                c.displayTimestamp());
    }

    private static ChangesetRecord outside(Workspace ws, long seq, String path) {
        return ChangesetRecord.of(Operations.createDirectory(
                new VersionId(Identifier.random(RandomSource.secure()).encoded()),
                new RepositoryPath(path),
                new Dot(ws.actorId(), seq),
                Attributes.none()));
    }

    private static void deletePage(Workspace ws, RepositoryWriter.CheckpointSet set) {
        ObjectRef page = set.checkpoint().changesetRoot();
        Forged.drop(ws, new ObjectKey(page.namespace(), page.name().encoded()));
    }

    @Test
    void aCheckpointThatLeavesOutAVersionThisDeviceHasIsRefused() throws IOException {
        try (Workspace a = init("a");
                Workspace b = connect("b", a)) {
            publish(a, "notes.txt", "v1");
            receive(b);
            publish(a, "notes.txt", "v2");
            publish(a, "notes.txt", "v3");
            List<ChangesetRecord> all = records(a);
            Forged.put(a, checkpoint(a, 1, Optional.empty(), all.subList(1, 3)));
            dropCommit(a, a.actor(), 2);
            Indexer.PollReport poll = receive(b);
            assertTrue(noted(poll, "leaves out or changes a version"), poll.toString());
            assertEquals(1, poll.pending());
            assertEquals("v1", read(b, "notes.txt"));

            Forged.put(
                    a,
                    checkpoint(
                            a,
                            2,
                            Optional.of(new Checkpoints(a)
                                    .available().stream()
                                            .map(c -> Sha256.fromHex(c.wireHash()))
                                            .findFirst()
                                            .orElseThrow()),
                            all));
            receive(b);
            assertEquals("v3", read(b, "notes.txt"), "a complete one is taken");
        }
    }

    /** The storage first showed number 2, then another history of the same author. */
    @Test
    void aCheckpointThatDoesNotFollowTheOneAlreadyReadIsRefused() throws IOException {
        try (Workspace a = init("a");
                Workspace b = connect("b", a)) {
            publish(a, "notes.txt", "v1");
            Checkpoints checkpoints = new Checkpoints(a);
            checkpoints.write().orElseThrow();
            publish(a, "notes.txt", "v2");
            assertEquals(2, checkpoints.write().orElseThrow().number());
            receive(b);
            ObjectKey second = new ObjectKey(Checkpoint.namespace(a.actor()), Checkpoint.name(2));
            byte[] genuine = a.provider().getBytes(second, Corpus.SIZE.b());
            publish(a, "notes.txt", "v3");
            publish(a, "notes.txt", "v4");
            dropCommit(a, a.actor(), 3);
            Forged.drop(a, second);
            RepositoryWriter.CheckpointSet replaced = checkpoint(a, 2, Optional.empty(), records(a, 1, 2, 4));
            Forged.put(a, replaced);
            Forged.put(a, checkpoint(a, 3, Optional.of(replaced.root().hash()), records(a, 1, 2, 4)));
            Indexer.PollReport poll = receive(b);
            assertTrue(noted(poll, "does not continue the checkpoint this device already read"), poll.toString());
            assertEquals("v2", read(b, "notes.txt"));

            Forged.drop(a, second);
            a.provider().put(second, genuine);
            Forged.drop(a, new ObjectKey(Checkpoint.namespace(a.actor()), Checkpoint.name(3)));
            assertEquals(3, checkpoints.write().orElseThrow().number());
            receive(b);
            assertEquals("v4", read(b, "notes.txt"), "the real one is taken");
        }
    }

    private static List<ChangesetRecord> records(Workspace ws, long... seqs) {
        List<ChangesetRecord> out = new ArrayList<>();
        for (long seq : seqs) {
            out.addAll(ws.reader()
                    .readChangeset(
                            ws.fetcher(),
                            ws.reader()
                                    .readCommit(ws.fetcher(), ws.actor(), seq)
                                    .commit()));
        }
        return out;
    }

    @Test
    void aCheckpointCannotBringBackACommitThisDeviceRefused() throws IOException {
        try (Workspace a = init("a");
                Workspace b = connect("b", a)) {
            publish(a, "notes.txt", "v1");
            receive(b);
            RepositoryWriter.PublishSet unsafe = a.writer()
                    .write(
                            a.config().repoId(),
                            a.epoch(),
                            a.actor(),
                            2,
                            a.reader().commitHash(a.fetcher(), a.actor(), 1),
                            List.of(RepositoryWriter.Entry.of(
                                    outside(a, 2, ".syncr/injected").version())),
                            0);
            Forged.put(a, unsafe);
            assertEquals(1, new Indexer(b).poll().invalid());
            RepositoryWriter.PublishSet after = a.writer()
                    .write(
                            a.config().repoId(),
                            a.epoch(),
                            a.actor(),
                            3,
                            Optional.of(unsafe.commit().hash()),
                            List.of(RepositoryWriter.Entry.of(
                                    outside(a, 3, "harmless").version())),
                            0);
            Forged.put(a, after);
            List<ChangesetRecord> clean = new ArrayList<>(records(a, 1));
            clean.add(outside(a, 3, "harmless"));
            Forged.put(
                    a,
                    a.writer()
                            .writeCheckpoint(
                                    a.config().repoId(),
                                    a.epoch(),
                                    1,
                                    Optional.empty(),
                                    3,
                                    after.commit().hash(),
                                    clean,
                                    0));
            Indexer.PollReport poll = receive(b);
            assertTrue(noted(poll, "it covers commit 2, which was refused"), poll.toString());
            assertFalse(Files.exists(b.root().resolve("harmless")));
        }
    }

    @Test
    void aCheckpointOfARetiredDeviceStopsWhereItsHistoryDoes() throws IOException {
        try (Workspace a = init("a");
                Workspace b = connect("b", a)) {
            publish(a, "notes.txt", "v1");
            receive(b);
            new Members(b).retire(List.of(a.actor()), "changed passphrase".toCharArray());
            publishAfterRetirement(a);
        }
        try (Workspace b = Workspace.open(dir.resolve("b"), "changed passphrase".toCharArray(), Providers.discover());
                Workspace fresh = Workspace.connect(
                        Files.createDirectories(dir.resolve("fresh")),
                        "memory",
                        Map.of("store", "checkpoints"),
                        b.config().repoId(),
                        "changed passphrase".toCharArray(),
                        Providers.discover())) {
            Indexer.PollReport poll = receive(fresh);
            assertTrue(noted(poll, "after its author was retired"), poll.toString());
            assertEquals("v1", read(fresh, "notes.txt"));
            assertFalse(Files.exists(fresh.root().resolve("too late")));
        }
    }

    /** What the retired device can still upload with the keys it kept. */
    private static void publishAfterRetirement(Workspace a) throws IOException {
        ChangesetRecord late = outside(a, 2, "too late");
        RepositoryWriter.PublishSet commit = a.writer()
                .write(
                        a.config().repoId(),
                        1,
                        a.actor(),
                        2,
                        a.reader().commitHash(a.fetcher(), a.actor(), 1),
                        List.of(RepositoryWriter.Entry.of(late.version())),
                        0);
        Forged.put(a, commit);
        List<ChangesetRecord> records = new ArrayList<>(records(a, 1));
        records.add(late);
        Forged.put(
                a,
                a.writer()
                        .writeCheckpoint(
                                a.config().repoId(),
                                1,
                                1,
                                Optional.empty(),
                                2,
                                commit.commit().hash(),
                                records,
                                0));
    }

    /** A state directory restored from a backup does not know the last things this device published. */
    @Test
    void aDeviceWhoseStateWentBackInTimeWritesNoCheckpoint() throws IOException {
        try (Workspace a = init("a")) {
            publish(a, "notes.txt", "v1");
            RepositoryWriter.CheckpointSet forgotten = checkpoint(a, 1, Optional.empty(), records(a));
            Forged.put(a, forgotten);
            EngineException known = assertThrows(EngineException.class, () -> new Checkpoints(a).write());
            assertTrue(known.getMessage().contains("syncr repo rebuild"), known.getMessage());
            Forged.drop(
                    a,
                    new ObjectKey(forgotten.root().namespace(), forgotten.root().name()));
            ObjectKey next = Forged.put(
                    a,
                    a.writer()
                            .write(
                                    a.config().repoId(),
                                    a.epoch(),
                                    a.actor(),
                                    2,
                                    a.reader().commitHash(a.fetcher(), a.actor(), 1),
                                    List.of(RepositoryWriter.Entry.of(
                                            outside(a, 2, "forgotten").version())),
                                    0)
                            .commit());
            known = assertThrows(EngineException.class, () -> new Checkpoints(a).write());
            assertTrue(known.getMessage().contains("does not remember it"), known.getMessage());
            assertTrue(new Checkpoints(a).available().isEmpty(), "nothing was written");
            Forged.drop(a, next);
            assertEquals(1, new Checkpoints(a).write().orElseThrow().number());
        }
    }

    /** Interrupted before the checkpoint itself is on the storage, or right after. */
    @TestFactory
    Stream<DynamicTest> anInterruptedCheckpointIsFinishedWithTheSameBytes() {
        return Stream.of(MemoryStores.Request.values())
                .map(point -> DynamicTest.dynamicTest("at " + point, () -> {
                    MemoryStores.forget("checkpoints");
                    Path root = dir.resolve("interrupted-" + point);
                    ObjectKey[] seen = new ObjectKey[2];
                    try (Workspace a = init(root.getFileName().toString())) {
                        publish(a, "notes.txt", "v1");
                        String checkpoints = Checkpoint.namespace(a.actor());
                        MemoryStores.intercept("checkpoints", (request, key) -> {
                            if (request == MemoryStores.Request.PUT)
                                seen[key.namespace().equals(checkpoints) ? 1 : 0] = key;
                            if (request == point && seen[1] != null) {
                                throw new StorageException(FailureKind.QUOTA_EXCEEDED, "no more room");
                            }
                        });
                        assertThrows(RuntimeException.class, () -> new Checkpoints(a).write());
                    }
                    MemoryStores.intercept("checkpoints", MemoryStores.Interceptor.NONE);
                    try (Workspace a = Workspace.open(root, Corpus.PASSPHRASE.toCharArray(), Providers.discover())) {
                        byte[] page = a.provider().getBytes(seen[0], Corpus.SIZE.b());
                        publish(a, "notes.txt", "v2");
                        Checkpoints.Written finished =
                                new Checkpoints(a).write().orElseThrow();
                        assertEquals(1, finished.number());
                        assertEquals(1, finished.lastSeq(), "what was prepared before the interruption");
                        assertArrayEquals(page, a.provider().getBytes(seen[0], Corpus.SIZE.b()));
                        assertEquals(2, new Checkpoints(a).write().orElseThrow().lastSeq());
                        try (Workspace b = connect("reader-" + point, a)) {
                            assertEquals(0, receive(b).indexed());
                            assertEquals("v2", read(b, "notes.txt"));
                        }
                    }
                }));
    }

    @Test
    void aRebuiltFolderAdoptsMatchingFilesInstallsMissingOnesAndKeepsEdits() throws IOException {
        String store = "rebuild";
        Path a = Files.createDirectories(dir.resolve("a"));
        Identifier repoId;
        Config kit;
        String oldActor;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
            oldActor = wa.actor().toString();
            write(a, "same.txt", "unchanged");
            write(a, "gone.txt", "will be missing locally");
            write(a, "edited.txt", "original");
            write(a, "docs/plan.md", "plan");
            new Publisher(wa).publish();
            kit = wa.config();
        }
        // Disaster: the state directory is lost, one file too, one was edited meanwhile.
        try (var walk = Files.walk(Config.stateDirectory(a))) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
        }
        Files.delete(a.resolve("gone.txt"));
        write(a, "edited.txt", "edited after the loss");
        try (Workspace again = Workspace.rejoin(
                a,
                kit,
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover(),
                io.fginc.syncr.storage.spi.Credentials.none())) {
            assertFalse(again.actor().toString().equals(oldActor), "a fresh actor, never the old incarnation");
            new Indexer(again).poll();
            Rebuilder.Report report = new Rebuilder(again).rebuild();
            assertEquals(3, report.adopted(), "same.txt, docs/plan.md and docs: " + report);
            assertEquals(1, report.installed(), "gone.txt comes back: " + report);
            assertEquals("will be missing locally", Files.readString(a.resolve("gone.txt")));
            assertEquals("edited after the loss", Files.readString(a.resolve("edited.txt")), "the edit is kept");
            Publisher.Outcome published = new Publisher(again).publish();
            assertTrue(published.published(), published.toString());
            assertEquals(
                    1,
                    published.files(),
                    "only the edited file is published, nothing else is re-uploaded: " + published);
            new Applier(again).apply();
            assertEquals(
                    2,
                    new Indexer(again)
                            .snapshot()
                            .histories()
                            .get(new RepositoryPath("edited.txt"))
                            .heads()
                            .size(),
                    "the edit sits beside the version it could not prove descent from");
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(again).publish().state());
        }
    }
}
