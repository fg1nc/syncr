package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.format.MembershipRecord;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.state.h2.CommitLog;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * SYN-027: retiring a device moves the repository to a new epoch under a new
 * passphrase; the retired actor's later publications are rejected, the old
 * passphrase and keys read nothing new, members keep reading history, and
 * the retired folder rejoins under a fresh actor without losing local files.
 */
class MembershipTest {

    private static final String ROTATED = "rotated passphrase";

    @TempDir
    Path dir;

    private long clock = System.currentTimeMillis() + 60_000;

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

    private static Workspace connect(Path root, String store, Identifier repoId, String passphrase) {
        return Workspace.connect(
                root, "memory", Map.of("store", store), repoId, passphrase.toCharArray(), Providers.discover());
    }

    private static Workspace open(Path root, String passphrase) {
        return Workspace.open(root, passphrase.toCharArray(), Providers.discover());
    }

    private static Set<String> heads(Workspace ws, String path) {
        return new Indexer(ws).snapshot().headsByPath().getOrDefault(new RepositoryPath(path), Set.of());
    }

    private static Optional<CommitLog.Entry> logEntry(Workspace ws, Identifier actor, long seq) {
        return ws.state().transaction(tx -> tx.commitLog().get(new io.fginc.syncr.model.ActorId(actor.encoded()), seq));
    }

    @Test
    void aRetiredActorsLaterCommitsAreRejectedAndItCannotReadTheNewEpoch() throws IOException {
        String store = "membership-retire";
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Path c = Files.createDirectories(dir.resolve("c"));
        Identifier repoId;
        Identifier actorB;
        Workspace wa = init(a, store);
        Workspace wb;
        try {
            repoId = wa.config().repoId();
            wb = connect(b, store, repoId, Corpus.PASSPHRASE);
            actorB = wb.actor();
            write(b, "b.txt", "b1");
            assertTrue(new Publisher(wb).publish().published());
            new Indexer(wa).poll();
            new Applier(wa).apply();
            assertEquals("b1", Files.readString(a.resolve("b.txt")));

            Members.Rotated rotated = new Members(wa).retire(List.of(actorB), ROTATED.toCharArray());
            assertEquals(2, rotated.epoch());
            assertEquals(List.of(actorB), rotated.retired());
            assertTrue(rotated.retained().contains(wa.actor()));
            assertTrue(wa.fenced().isPresent(), "the rotating workspace holds old keys and must be reopened");
            assertEquals("FENCED", new Publisher(wa).publish().state());
        } finally {
            wa.close();
        }

        // B has not heard: a client without the fence check publishes under the old keys (an old version, or one
        // that lost the race); a current client refuses on its own.
        write(b, "b.txt", "b2");
        assertTrue(new Publisher(wb).ignoringFence().publish().published());
        write(b, "b.txt", "b3");
        Publisher.Outcome fenced = new Publisher(wb).publish();
        assertEquals("FENCED", fenced.state());
        assertTrue(fenced.notes().getFirst().contains("epoch 2"), fenced.notes().toString());
        Indexer.PollReport bPoll = new Indexer(wb).poll();
        assertTrue(
                bPoll.notes().getFirst().contains("moved to epoch 2"),
                bPoll.notes().toString());

        // A under the new passphrase: B's history up to the fence stays, the later commit is rejected.
        long aSeq;
        try (Workspace again = open(a, ROTATED)) {
            assertEquals(2, again.epoch());
            assertTrue(again.retirement(actorB).isPresent());
            assertEquals(1, again.retirement(actorB).get().lastSeq());
            Indexer.PollReport poll = new Indexer(again).poll();
            assertEquals(1, poll.invalid(), poll.notes().toString());
            assertTrue(poll.notes().getFirst().contains("retired"), poll.notes().toString());
            assertEquals(
                    CommitLog.State.INVALID,
                    logEntry(again, actorB, 2).orElseThrow().state());
            new Applier(again).apply();
            assertEquals("b1", Files.readString(a.resolve("b.txt")), "the fenced edit never lands");
            write(a, "a.txt", "sealed in epoch 2");
            Publisher.Outcome published = new Publisher(again).publish();
            assertTrue(published.published(), published.state());
            aSeq = published.seq().orElseThrow();
            assertEquals(
                    2,
                    again.reader()
                            .readCommit(again.fetcher(), again.actor(), aSeq)
                            .commit()
                            .epoch());
        }

        // The old keys open nothing sealed in the new epoch, and the old passphrase opens no bootstrap.
        Identifier actorA;
        try (Workspace old = wb) {
            actorA = new Indexer(old)
                    .actors().stream()
                            .filter(id -> !id.equals(actorB))
                            .findFirst()
                            .orElseThrow();
            Identifier finalActorA = actorA;
            assertThrows(
                    FormatException.class,
                    () -> old.reader().readCommit(old.fetcher(), finalActorA, aSeq),
                    "an old epoch root must not decrypt a new-epoch object");
        }
        EngineException wrong = assertThrows(
                EngineException.class,
                () -> connect(dir.resolve("late"), store, repoId, Corpus.PASSPHRASE),
                "the old passphrase is an old recovery kit: it must not join any more");
        assertTrue(wrong.getMessage().contains("epoch 2"), wrong.getMessage());
        assertTrue(wrong.getMessage().contains("retired"), wrong.getMessage());

        // A new member with the new passphrase reads history from both epochs and rejects the fenced commit.
        try (Workspace wc = connect(c, store, repoId, ROTATED)) {
            Indexer.PollReport poll = new Indexer(wc).poll();
            assertEquals(1, poll.invalid(), poll.notes().toString());
            new Applier(wc).apply();
            assertEquals("b1", Files.readString(c.resolve("b.txt")), "epoch-1 data opens with the chained root");
            assertEquals("sealed in epoch 2", Files.readString(c.resolve("a.txt")));
            List<Members.Member> members = new Members(wc).list();
            Members.Member retired = members.stream()
                    .filter(m -> m.actor().equals(actorB))
                    .findFirst()
                    .orElseThrow();
            assertTrue(retired.status().startsWith("retired in epoch 2"), retired.status());
            assertEquals(1, retired.commits());
            Members.Member owner = members.stream()
                    .filter(m -> m.actor().equals(actorA))
                    .findFirst()
                    .orElseThrow();
            assertEquals(Optional.of(2), owner.lastEpoch(), "the epoch of an actor's newest commit is its ack");
        }
        MembershipRecord record;
        try (Workspace wc = open(c, ROTATED)) {
            record = wc.membership().orElseThrow();
        }
        assertEquals(2, record.epoch());
        assertEquals(actorA, record.actor());
        assertFalse(record.retained().contains(actorB));
    }

    /** Retires A from B, then returns what a client that joins afterwards has in its folder. */
    private Set<String> filesOfANewcomerAfterRetiring(Identifier actorA, String store, Identifier repoId, Path b)
            throws IOException {
        try (Workspace wb = open(b, Corpus.PASSPHRASE)) {
            new Indexer(wb).poll();
            new Members(wb).retire(List.of(actorA), ROTATED.toCharArray());
        }
        Path c = Files.createDirectories(dir.resolve("newcomer"));
        try (Workspace wc = connect(c, store, repoId, ROTATED)) {
            Indexer.PollReport poll = new Indexer(wc).poll();
            assertEquals(0, poll.invalid(), poll.toString());
            new Applier(wc).apply();
        }
        return Corpus.snapshot(c, false).keySet();
    }

    @Test
    void retirementKeepsWhatWasPublishedAfterAnInterruptedPublication() throws IOException {
        String store = "membership-interrupted";
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Identifier repoId;
        Identifier actorA;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
            actorA = wa.actor();
            write(a, "one.txt", "1");
            new Publisher(wa).publish();
            write(a, "two.txt", "2");
            Publisher killed = new Publisher(wa, point -> {
                if (point.equals("after-reserve")) {
                    throw new IllegalStateException("killed");
                }
            });
            assertThrows(IllegalStateException.class, killed::publish);
        }
        try (Workspace wa = open(a, Corpus.PASSPHRASE)) {
            assertTrue(new Publisher(wa).publish().published());
            write(a, "three.txt", "3");
            assertTrue(new Publisher(wa).publish().published());
        }
        connect(b, store, repoId, Corpus.PASSPHRASE).close();
        assertEquals(
                Set.of("one.txt", "two.txt", "three.txt"), filesOfANewcomerAfterRetiring(actorA, store, repoId, b));
    }

    @Test
    void retirementKeepsWhatFollowsASkippedSequence() throws IOException {
        String store = "membership-skipped";
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Identifier repoId;
        Identifier actorA;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
            actorA = wa.actor();
            write(a, "one.txt", "1");
            new Publisher(wa).publish();
            Syncr04.wrote(wa, 1);
            wa.state().transaction(tx -> tx.reserve());
            write(a, "two.txt", "2");
            assertEquals(Optional.of(3L), new Publisher(wa).publish().seq());
            Checkpoints checkpoints = new Checkpoints(wa);
            checkpoints.write();
            assertEquals(
                    3, checkpoints.available().getFirst().checkpoint().lastSeq(), "a checkpoint reaches past it too");
        }
        connect(b, store, repoId, Corpus.PASSPHRASE).close();
        assertEquals(Set.of("one.txt", "two.txt"), filesOfANewcomerAfterRetiring(actorA, store, repoId, b));
    }

    @Test
    void aDeviceThatStartedFromACheckpointRetiresAnotherWithoutLosingItsHistory() throws IOException {
        String store = "membership-from-checkpoint";
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Identifier repoId;
        Identifier actorA;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
            actorA = wa.actor();
            write(a, "one.txt", "1");
            new Publisher(wa).publish();
            write(a, "two.txt", "2");
            new Publisher(wa).publish();
            new Checkpoints(wa).write();
            write(a, "three.txt", "3");
            new Publisher(wa).publish();
        }
        try (Workspace wb = connect(b, store, repoId, Corpus.PASSPHRASE)) {
            Indexer.PollReport poll = new Indexer(wb).poll();
            assertTrue(poll.notes().stream().anyMatch(n -> n.startsWith("restored checkpoint")), poll.toString());
        }
        assertEquals(
                Set.of("one.txt", "two.txt", "three.txt"), filesOfANewcomerAfterRetiring(actorA, store, repoId, b));
    }

    @Test
    void aRetiredFolderRejoinsUnderAFreshActorAndKeepsItsUnsyncedFiles() throws IOException {
        String store = "membership-rejoin";
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Identifier repoId;
        Identifier actorB;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
            write(a, "shared.txt", "from a");
            new Publisher(wa).publish();
            try (Workspace wb = connect(b, store, repoId, Corpus.PASSPHRASE)) {
                actorB = wb.actor();
                new Indexer(wb).poll();
                new Applier(wb).apply();
                write(b, "b.txt", "published by b");
                new Publisher(wb).publish();
            }
            new Indexer(wa).poll();
            new Members(wa).retire(List.of(actorB), ROTATED.toCharArray());
        }
        // Meanwhile B edited a synced file and created a new one; neither was published.
        write(b, "shared.txt", "edited on b while retired");
        write(b, "only-b.txt", "never published");

        EngineException refused = assertThrows(EngineException.class, () -> open(b, ROTATED));
        assertTrue(refused instanceof Workspace.RetiredException, refused.getMessage());
        assertTrue(refused.getMessage().contains("rebuild"), refused.getMessage());

        // The rejoin path of 'syncr repo rebuild --force' with the folder's own configuration as the kit.
        Config kit = Config.load(b);
        Files.move(Config.stateDirectory(b), b.resolve(".syncr.broken-test"));
        Identifier fresh;
        try (Workspace wb = Workspace.rejoin(
                b, kit, ROTATED.toCharArray(), Providers.discover(), io.fginc.syncr.storage.spi.Credentials.none())) {
            fresh = wb.actor();
            assertFalse(fresh.equals(actorB), "an old incarnation is never reused");
            new Indexer(wb).poll();
            Rebuilder.Report report = new Rebuilder(wb).rebuild();
            assertEquals(1, report.adopted(), "b.txt already holds its published version: " + report);
            assertTrue(new Publisher(wb).publish().published());
        }
        assertEquals("edited on b while retired", Files.readString(b.resolve("shared.txt")), "never overwritten");
        try (Workspace wa = open(a, ROTATED)) {
            new Indexer(wa).poll();
            new Applier(wa).apply();
            assertEquals("never published", Files.readString(a.resolve("only-b.txt")));
            assertEquals(2, heads(wa, "shared.txt").size(), "the unsynced edit arrives as a sibling, not a loss");
            assertTrue(new Members(wa)
                    .list().stream()
                            .anyMatch(m ->
                                    m.actor().equals(fresh) && m.retirement().isEmpty()));
        }
    }

    @Test
    void aMemberThatMissedTheRotationKeepsItsAcceptedCommitsAndResumesWithTheNewPassphrase() throws IOException {
        String store = "membership-stale";
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Path c = Files.createDirectories(dir.resolve("c"));
        Identifier repoId;
        Identifier actorC;
        Workspace wb;
        try (Workspace wa = init(a, store)) {
            repoId = wa.config().repoId();
            wb = connect(b, store, repoId, Corpus.PASSPHRASE);
            try (Workspace wc = connect(c, store, repoId, Corpus.PASSPHRASE)) {
                actorC = wc.actor();
                write(c, "c.txt", "c1");
                new Publisher(wc).publish();
            }
            new Indexer(wa).poll();
            new Members(wa).retire(List.of(actorC), ROTATED.toCharArray());
        }
        // B, a member, published under the old keys before it noticed (a client without the check).
        write(b, "b.txt", "before noticing");
        assertTrue(new Publisher(wb).ignoringFence().publish().published());
        wb.close();
        try (Workspace wa = open(a, ROTATED)) {
            Indexer.PollReport poll = new Indexer(wa).poll();
            assertEquals(0, poll.invalid(), "a member's old-epoch commit is accepted: " + poll.notes());
            new Applier(wa).apply();
            assertEquals("before noticing", Files.readString(a.resolve("b.txt")));
            assertEquals("c1", Files.readString(a.resolve("c.txt")));
        }
        // With the new passphrase B publishes in epoch 2 and is listed as a member; C stays retired.
        try (Workspace again = open(b, ROTATED)) {
            assertEquals(2, again.epoch());
            new Indexer(again).poll();
            write(b, "b2.txt", "after");
            Publisher.Outcome outcome = new Publisher(again).publish();
            assertTrue(outcome.published(), outcome.state());
        }
        try (Workspace wa = open(a, ROTATED)) {
            new Indexer(wa).poll();
            new Applier(wa).apply();
            assertEquals("after", Files.readString(a.resolve("b2.txt")));
            for (Members.Member m : new Members(wa).list()) {
                if (m.actor().equals(actorC)) {
                    assertTrue(m.retirement().isPresent());
                } else {
                    assertTrue(m.retirement().isEmpty(), m.toString());
                }
            }
            assertThrows(
                    EngineException.class,
                    () -> new Members(wa).retire(List.of(actorC), "again".toCharArray()),
                    "already retired");
            assertThrows(
                    EngineException.class,
                    () -> new Members(wa).retire(List.of(wa.actor()), "again".toCharArray()),
                    "never itself");
        }
    }
}
