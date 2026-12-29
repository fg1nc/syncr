package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.format.Changeset;
import io.fginc.syncr.format.ChangesetRecord;
import io.fginc.syncr.format.Commit;
import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.format.SealedObject;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.Attributes;
import io.fginc.syncr.model.Content;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.Operations;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.model.VersionVector;
import io.fginc.syncr.state.h2.CommitLog;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.ReplayableSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The rules a device's history follows, held in the three kinds of folder at once: {@code online} uses the
 * storage only, {@code direct} its peer only, and {@code hybrid} stands between them with both.
 */
class AuthorHistoryTest {

    private static final int P = Corpus.SIZE.payloadCapacity();
    private static final char[] PASSPHRASE = Corpus.PASSPHRASE.toCharArray();

    @TempDir
    Path dir;

    @BeforeEach
    void retainedStorageIsSupported() {
        assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "retained history requires POSIX file attribute views");
    }

    private final class Folders implements AutoCloseable {
        final Workspace online;
        final Workspace hybrid;
        final Workspace direct;

        Folders() throws IOException {
            Path root = Files.createDirectories(dir.resolve("hybrid"));
            Path peer = Files.createDirectories(dir.resolve("direct"));
            try (Workspace first = Workspace.initPeer(root, PASSPHRASE.clone(), Corpus.SIZE)) {
                Workspace.joinPeer(
                                peer,
                                PASSPHRASE.clone(),
                                first.provider().getBytes(Workspace.BOOTSTRAP, Corpus.SIZE.b()),
                                first.fetcher())
                        .close();
            }
            hybrid = Workspace.attachBackend(
                    root,
                    "filesystem",
                    Map.of("root", dir.resolve("store").toString()),
                    PASSPHRASE.clone(),
                    Providers.discover(),
                    Credentials.none());
            deliver();
            direct = Workspace.openPeer(peer, PASSPHRASE.clone());
            online = join("online");
        }

        Workspace join(String name) throws IOException {
            return Workspace.connect(
                    Files.createDirectories(dir.resolve(name)),
                    "filesystem",
                    Map.of("root", dir.resolve("store").toString()),
                    hybrid.config().repoId(),
                    PASSPHRASE.clone(),
                    Providers.discover());
        }

        private void deliver() {
            assertTrue(new BackendDelivery(hybrid).deliverAll().complete());
        }

        /** What the three devices do on their own, until each has seen the two others. */
        void sync() throws Exception {
            for (int round = 0; round < 2; round++) {
                receive(hybrid);
                new HybridPeerAndBackendTest().replicateFrom(dir.resolve("to-direct"), hybrid, direct);
                new Applier(direct).apply();
                new HybridPeerAndBackendTest().replicateFrom(dir.resolve("to-hybrid"), direct, hybrid);
                new Applier(hybrid).apply();
                deliver();
                receive(online);
            }
        }

        Map<String, Workspace> all() {
            Map<String, Workspace> out = new LinkedHashMap<>();
            out.put("online", online);
            out.put("hybrid", hybrid);
            out.put("direct", direct);
            return out;
        }

        @Override
        public void close() {
            online.close();
            direct.close();
            hybrid.close();
        }
    }

    private static Indexer.PollReport receive(Workspace ws) throws IOException {
        Indexer.PollReport poll = new Indexer(ws).poll();
        new Applier(ws).apply();
        return poll;
    }

    private static void publish(Workspace ws, String name, byte[] content) throws IOException {
        Files.write(ws.root().resolve(name), content);
        Publisher.Outcome outcome = new Publisher(ws).publish(io.fginc.syncr.filesystem.Scanner.HashPolicy.ALL);
        assertTrue(outcome.published() || outcome.state().equals("LOCAL_COMMITTED"), outcome.toString());
    }

    private static void publish(Workspace ws, String name, String content) throws IOException {
        publish(ws, name, content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static Optional<CommitLog.Entry> commit(Workspace ws, Identifier actor, long seq) {
        return ws.state().transaction(tx -> tx.commitLog().get(new io.fginc.syncr.model.ActorId(actor.encoded()), seq));
    }

    private static FileManifest manifest(Workspace ws, String path) {
        Indexer.Index index = new Indexer(ws).snapshot();
        return index.manifests()
                .get(index.presented().get(new RepositoryPath(path)).id());
    }

    private static boolean retained(Workspace ws, Identifier actor, long seq) {
        RetainedStore store = ws.retainedStore().orElseThrow();
        return store.inventory(store.generation(), 0, null, 128, 65_536).entries().stream()
                .map(entry -> entry.root().key())
                .anyMatch(key ->
                        key.namespace().startsWith("commits/" + actor.encoded()) && Long.parseLong(key.name()) == seq);
    }

    @Test
    void theThreeKindsOfFolderAgreeOnAHistoryWithItsCheckpoints() throws Exception {
        try (Folders folders = new Folders()) {
            for (int round = 1; round <= 3; round++) {
                for (var folder : folders.all().entrySet()) {
                    publish(folder.getValue(), folder.getKey() + ".txt", folder.getKey() + " " + round);
                    publish(folder.getValue(), "shared.txt", "round " + round + " by " + folder.getKey());
                    folders.sync();
                }
                for (Workspace ws : folders.all().values()) {
                    Checkpoints.Written written = new Checkpoints(ws).write().orElseThrow();
                    assertEquals(round, written.number());
                    assertEquals(2L * round, written.lastSeq());
                }
                folders.sync();
            }
            publish(folders.direct, "shared.txt", "after the checkpoints");
            folders.sync();
            Map<String, String> expected = Corpus.snapshot(folders.online.root(), false);
            assertEquals(4, expected.size());
            for (var folder : folders.all().entrySet()) {
                Workspace ws = folder.getValue();
                assertEquals(expected, Corpus.snapshot(ws.root(), false), folder.getKey());
                assertEquals(
                        10,
                        new History(ws).list(new RepositoryPath("shared.txt")).size(),
                        folder.getKey());
                assertTrue(new Conflicts(ws).list().isEmpty(), folder.getKey());
                assertTrue(new Verifier(ws).verify().ok(), folder.getKey());
                assertTrue(Gaps.of(ws, Optional.empty()).none(), folder.getKey());
            }
            // The checkpoints that reached the storage serve the next device to join.
            try (Workspace fresh = folders.join("fresh")) {
                Indexer.PollReport poll = receive(fresh);
                assertEquals(
                        2,
                        poll.notes().stream()
                                .filter(n -> n.startsWith("restored checkpoint"))
                                .count(),
                        poll.toString());
                assertEquals(expected, Corpus.snapshot(fresh.root(), false));
                assertTrue(new Verifier(fresh).verify().ok());
            }
        }
    }

    /** A commit of {@code author} adding {@code records}, with the statement about its objects as given. */
    private static List<SealedObject> commit(
            Workspace author, long seq, Optional<byte[]> previous, boolean ownObjects, List<ChangesetRecord> records) {
        Changeset.Written changeset = Changeset.write(records, author.sealer().forAuthor(author.actor()));
        List<SealedObject> out = new ArrayList<>(changeset.pages());
        out.add(Forged.commit(
                author,
                new Commit(
                        author.config().repoId(),
                        author.epoch(),
                        author.actor(),
                        seq,
                        previous,
                        changeset.root(),
                        changeset.dependencies(),
                        0,
                        ownObjects)));
        return out;
    }

    private static Dot dot(Workspace ws, long seq) {
        return new Dot(ws.actorId(), seq);
    }

    private static VersionId newId() {
        return new VersionId(Identifier.random(RandomSource.secure()).encoded());
    }

    private static ChangesetRecord directory(Workspace author, long seq, String path) {
        return ChangesetRecord.of(
                Operations.createDirectory(newId(), new RepositoryPath(path), dot(author, seq), Attributes.none()));
    }

    /** A new file of {@code author} made of objects that another device uploaded. */
    private static ChangesetRecord borrowing(Workspace author, long seq, FileManifest theirs) {
        Version version = new Version(
                newId(),
                new RepositoryPath("borrowed.bin"),
                Kind.FILE,
                dot(author, seq),
                VersionVector.empty().with(author.actorId(), seq),
                Set.of(),
                new Content(theirs.digestHex(), theirs.fileLength()),
                Attributes.none());
        return ChangesetRecord.of(version, theirs);
    }

    private static void upload(Workspace author, List<SealedObject> objects) {
        objects.forEach(object -> Forged.put(author, object));
    }

    /** Puts a commit in the history that a device passes to its peer, as a dishonest one could. */
    private static void offer(Workspace source, List<SealedObject> objects, FileManifest data) {
        RetainedStore store = source.retainedStore().orElseThrow();
        List<RetainedStore.Ref> closure = new ArrayList<>();
        for (var entry : data.entries()) {
            closure.add(new RetainedStore.Ref(
                    new ObjectKey(
                            entry.object().namespace(), entry.object().name().encoded()),
                    Corpus.SIZE.b(),
                    Sha256.hex(entry.object().hash())));
        }
        for (SealedObject object : objects) {
            closure.add(store.installExact(
                    new ObjectKey(object.namespace(), object.name()),
                    Corpus.SIZE.b(),
                    Sha256.hex(object.hash()),
                    ReplayableSource.of(object.bytes())));
        }
        source.state().transaction(tx -> {
            store.advertise(tx, closure.getLast(), closure);
            return null;
        });
        store.acknowledge();
    }

    @Test
    void aCommitMadeOfTheDataOfAnotherDeviceIsRefusedByEveryKindOfFolder() throws Exception {
        try (Folders folders = new Folders();
                Workspace other = folders.join("other")) {
            publish(folders.hybrid, "large.bin", Corpus.bytes(7, 2 * P));
            publish(folders.online, "mine.bin", Corpus.bytes(8, 2 * P));
            folders.sync();
            Identifier attacker = folders.online.actor();
            byte[] first = folders.online
                    .reader()
                    .commitHash(folders.online.fetcher(), attacker, 1)
                    .orElseThrow();
            upload(
                    folders.online,
                    commit(
                            folders.online,
                            2,
                            Optional.of(first),
                            true,
                            List.of(borrowing(folders.online, 2, manifest(folders.online, "large.bin")))));
            for (Workspace reader : List.of(other, folders.hybrid)) {
                Indexer.PollReport poll = receive(reader);
                assertEquals(1, poll.invalid(), poll.toString());
                assertTrue(poll.notes().toString().contains("uses data that another device uploaded"), poll.toString());
                assertFalse(Files.exists(reader.root().resolve("borrowed.bin")));
            }
            assertFalse(retained(folders.hybrid, attacker, 2), "not passed on");

            // The same thing on the direct route, by the peer itself.
            Identifier peer = folders.hybrid.actor();
            offer(
                    folders.hybrid,
                    commit(
                            folders.hybrid,
                            2,
                            Optional.of(folders.hybrid
                                    .reader()
                                    .commitHash(folders.hybrid.fetcher(), peer, 1)
                                    .orElseThrow()),
                            true,
                            List.of(borrowing(folders.hybrid, 2, manifest(folders.hybrid, "mine.bin")))),
                    manifest(folders.hybrid, "mine.bin"));
            new HybridPeerAndBackendTest().replicateFrom(dir.resolve("to-direct"), folders.hybrid, folders.direct);
            new Applier(folders.direct).apply();
            assertEquals(1, new PeerHistory(folders.direct).invalidCommits());
            assertFalse(retained(folders.direct, peer, 2), "not passed on");
            assertFalse(Files.exists(folders.direct.root().resolve("borrowed.bin")));
        }
    }

    @Test
    void anAuthorCannotGoBackToSayingNothing() throws Exception {
        refusedEverywhere(2, false, "it does not say whose data it uses");
    }

    @Test
    void anAuthorCannotSkipANumber() throws Exception {
        refusedEverywhere(3, true, "skips a number");
    }

    /** {@code online} and then {@code hybrid} publish one honest commit and a forged one after it. */
    private void refusedEverywhere(long seq, boolean ownObjects, String why) throws Exception {
        try (Folders folders = new Folders();
                Workspace other = folders.join("other")) {
            publish(folders.hybrid, "one.bin", Corpus.bytes(7, P));
            publish(folders.online, "two.bin", Corpus.bytes(8, P));
            folders.sync();
            for (Workspace author : List.of(folders.online, folders.hybrid)) {
                byte[] first = author.reader()
                        .commitHash(author.fetcher(), author.actor(), 1)
                        .orElseThrow();
                List<SealedObject> forged =
                        commit(author, seq, Optional.of(first), ownObjects, List.of(directory(author, seq, "forged")));
                if (author == folders.online) {
                    upload(author, forged);
                    for (Workspace reader : List.of(other, folders.hybrid)) {
                        Indexer.PollReport poll = receive(reader);
                        assertEquals(1, poll.invalid(), poll.toString());
                        assertTrue(poll.notes().toString().contains(why), poll.toString());
                    }
                    assertFalse(retained(folders.hybrid, author.actor(), seq), "not passed on");
                } else {
                    offer(author, forged, new FileManifest(0, Sha256.of(new byte[0]), List.of()));
                }
            }
            new HybridPeerAndBackendTest().replicateFrom(dir.resolve("to-direct"), folders.hybrid, folders.direct);
            new Applier(folders.direct).apply();
            CommitLog.Entry refused =
                    commit(folders.direct, folders.hybrid.actor(), seq).orElseThrow();
            assertEquals(CommitLog.State.INVALID, refused.state());
            assertTrue(refused.detail().contains(why), refused.detail());
            assertFalse(retained(folders.direct, folders.hybrid.actor(), seq), "not passed on");
            assertFalse(Files.exists(folders.direct.root().resolve("forged")));
        }
    }

    /** Commits that say nothing about their data, a missing number, borrowed data and a shared checkpoint. */
    @Test
    void aFolderThatSyncr04BeganContinuesInPlace() throws Exception {
        try (Folders folders = new Folders()) {
            byte[] content = Corpus.bytes(9, 3 * P + 10);
            publish(folders.hybrid, "theirs.bin", Corpus.bytes(7, P));
            folders.sync();
            Workspace online = folders.online;
            publish(online, "large.bin", content);
            Syncr04.wrote(online, 1);
            FileManifest before = manifest(online, "large.bin");
            online.state().transaction(tx -> tx.reserve());
            upload(
                    online,
                    commit(
                            online,
                            3,
                            online.reader().commitHash(online.fetcher(), online.actor(), 1),
                            false,
                            List.of(borrowing(online, 3, manifest(online, "theirs.bin")))));
            online.state().transaction(tx -> tx.reserve());
            assertEquals(CommitLog.State.INDEXED, indexOwn(online, 3), "its own history, read back");
            ObjectKey old = Syncr04.checkpoint(
                    online,
                    3,
                    Map.of(online.actor(), 3L, folders.hybrid.actor(), 1L),
                    List.of(directory(folders.hybrid, 1, "only there")));

            content[P + 5] ^= 1;
            publish(online, "large.bin", content);
            FileManifest after = manifest(online, "large.bin");
            assertTrue(
                    java.util.Collections.disjoint(before.entries(), after.entries()),
                    "the names given by syncr 0.4 are not used again");
            content[5] ^= 1;
            publish(online, "large.bin", content);
            assertEquals(
                    after.entries().subList(1, 4),
                    manifest(online, "large.bin").entries().subList(1, 4),
                    "from then on only what changed is sent");
            folders.sync();
            Checkpoints.Written written = new Checkpoints(online).write().orElseThrow();
            assertEquals(4, written.number(), "above the numbers that syncr 0.4 used");
            assertEquals(
                    4,
                    new Checkpoints(online).available().getFirst().checkpoint().ownObjectsFrom());

            try (Workspace fresh = folders.join("fresh")) {
                Indexer.PollReport poll = receive(fresh);
                assertEquals(0, poll.invalid(), poll.toString());
                Map<String, String> expected = Corpus.snapshot(fresh.root(), false);
                assertEquals(Set.of("theirs.bin", "borrowed.bin", "large.bin"), expected.keySet());
                assertTrue(Gaps.of(fresh, Optional.empty()).none());
                for (var folder : folders.all().entrySet()) {
                    assertEquals(expected, Corpus.snapshot(folder.getValue().root(), false), folder.getKey());
                    assertTrue(new Verifier(folder.getValue()).verify().ok(), folder.getKey());
                }
                Collector.Report collected = new Collector(online).run(false);
                assertEquals(0, collected.unreadable(), collected.toString());
                assertEquals(2, collected.checkpointsWalked(), "what " + old + " uses is still in use");
            }
        }
    }

    private static CommitLog.State indexOwn(Workspace ws, long seq) throws IOException {
        receive(ws);
        return commit(ws, ws.actor(), seq).orElseThrow().state();
    }
}
