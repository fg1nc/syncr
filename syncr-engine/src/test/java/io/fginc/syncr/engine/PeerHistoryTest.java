package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.crypto.ActorKey;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.format.Changeset;
import io.fginc.syncr.format.ChangesetRecord;
import io.fginc.syncr.format.Commit;
import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.format.ManifestEntry;
import io.fginc.syncr.format.ObjectRef;
import io.fginc.syncr.format.SealedObject;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.format.SignedRecord;
import io.fginc.syncr.model.Attributes;
import io.fginc.syncr.model.Content;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.model.VersionVector;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.ReplayableSource;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PeerHistoryTest {
    @TempDir
    Path dir;

    @BeforeEach
    void posix() {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
    }

    private Workspace init(String name) {
        return Workspace.initPeer(dir.resolve(name), Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE);
    }

    private Workspace join(Workspace source) {
        return Workspace.joinPeer(
                dir.resolve("receiver"),
                Corpus.PASSPHRASE.toCharArray(),
                source.provider().getBytes(Workspace.BOOTSTRAP, Corpus.SIZE.b()));
    }

    private static List<RetainedStore.Ref> roots(Workspace workspace) {
        RetainedStore store = workspace.retainedStore().orElseThrow();
        return store.inventory(store.generation(), 0, null, 128, 65_536).entries().stream()
                .map(RetainedStore.Entry::root)
                .toList();
    }

    private static void discover(Workspace target, List<RetainedStore.Ref> refs) {
        target.state().transaction(tx -> {
            PeerHistory.discover(tx, refs);
            return null;
        });
    }

    private static PeerHistory.Fetcher fetcher(Workspace source) {
        return (ref, out) -> {
            try (var in = source.retainedStore().orElseThrow().openExact(ref)) {
                in.transferTo(out);
            }
        };
    }

    private static void drain(PeerHistory history, Workspace source) throws IOException {
        for (int i = 0; i < 500 && history.pendingCommits() > 0; i++) history.advance(fetcher(source), 1);
        assertEquals(0, history.pendingCommits());
    }

    @Test
    void interruptedOutOfOrderSparseHistoryResumesExactBytesAndRetainsDeletedContent() throws Exception {
        try (Workspace source = init("source")) {
            Files.writeString(source.root().resolve("note"), "old captured content");
            new Publisher(source).publish(Scanner.HashPolicy.ALL);
            source.state().transaction(tx -> tx.reserve()); // A history that syncr 0.4 began may miss a number.
            Files.writeString(source.root().resolve("note"), "new captured content");
            new Publisher(source).publish(Scanner.HashPolicy.ALL);
            Files.delete(source.root().resolve("note"));
            new Publisher(source).publish(Scanner.HashPolicy.ALL);
            List<RetainedStore.Ref> expected = roots(source);
            assertEquals(
                    List.of(1L, 3L, 4L),
                    expected.stream()
                            .map(ref -> Long.parseLong(ref.key().name()))
                            .toList());
            try (Workspace target = join(source)) {
                List<RetainedStore.Ref> reversed = new ArrayList<>(expected);
                Collections.reverse(reversed);
                discover(target, reversed);
                PeerHistory history = new PeerHistory(target);
                assertThrows(
                        IOException.class,
                        () -> history.advance(
                                (ref, out) -> {
                                    try (var in =
                                            source.retainedStore().orElseThrow().openExact(ref)) {
                                        out.write(in.readNBytes(1024));
                                    }
                                    throw new IOException("sender vanished before OBJECT_END");
                                },
                                1));
                assertEquals(3, history.pendingCommits());
                assertTrue(roots(target).isEmpty());
                for (int i = 0; i < 5; i++) history.advance(fetcher(source), 1);
            }
            try (Workspace target = Workspace.openPeer(dir.resolve("receiver"), Corpus.PASSPHRASE.toCharArray())) {
                PeerHistory history = new PeerHistory(target);
                drain(history, source);
                assertEquals(3, roots(target).size());
                assertEquals(1, history.readyToIndex(128).size());
                assertEquals(3, history.pendingIndexCommits());
                for (RetainedStore.Ref ref : expected) {
                    assertTrue(history.status(ref).retained());
                    try (var original = source.retainedStore().orElseThrow().openExact(ref);
                            var received = target.retainedStore().orElseThrow().openExact(ref)) {
                        assertArrayEquals(original.readAllBytes(), received.readAllBytes());
                    }
                }
                assertEquals(0, history.invalidCommits());
            }
        }
    }

    @Test
    void reversedInventoryCannotStarveCausalParentsWithOneRootIndexBudget() throws Exception {
        try (Workspace source = init("source");
                Workspace target = join(source)) {
            for (String value : List.of("one", "two", "three")) {
                Files.writeString(source.root().resolve("note"), value);
                new Publisher(source).publish(Scanner.HashPolicy.ALL);
            }
            List<RetainedStore.Ref> reversed = new ArrayList<>(roots(source));
            Collections.reverse(reversed);
            discover(target, reversed);
            PeerHistory history = new PeerHistory(target);
            drain(history, source);
            for (int sequence = 1; sequence <= 3; sequence++) {
                assertEquals(4 - sequence, history.pendingIndexCommits());
                List<RetainedStore.Ref> ready = history.readyToIndex(1);
                assertEquals(1, ready.size());
                assertEquals(sequence, Long.parseLong(ready.getFirst().key().name()));
                assertEquals(
                        io.fginc.syncr.state.h2.CommitLog.State.INDEXED,
                        new Indexer(target).ingestExact(ready.getFirst()));
            }
            assertEquals(0, history.pendingIndexCommits());
            assertTrue(history.readyToIndex(1).isEmpty());
        }
    }

    @Test
    void authenticatedRepeatedChangesetPageIsQuarantinedWithoutReceipt() throws Exception {
        try (Workspace source = init("source");
                Workspace target = join(source)) {
            SealedObject leaf = source.sealer()
                    .forAuthor(source.actor())
                    .seal(
                            ObjectKind.CHANGESET,
                            ByteBuffer.allocate(5).put((byte) 1).putInt(0).array());
            ByteBuffer interior =
                    ByteBuffer.allocate(5 + 2 * ObjectRef.LENGTH).put((byte) 2).putInt(2);
            interior.put(leaf.ref().name().bytes())
                    .put(leaf.ref().hash())
                    .put(leaf.ref().name().bytes())
                    .put(leaf.ref().hash());
            SealedObject tree = source.sealer().forAuthor(source.actor()).seal(ObjectKind.CHANGESET, interior.array());
            Commit commit = new Commit(
                    source.config().repoId(),
                    source.epoch(),
                    source.actor(),
                    1,
                    Optional.empty(),
                    tree.ref(),
                    List.of(),
                    0);
            SealedObject sealed = signed(source, source.state().actorKey(), commit);
            RetainedStore.Ref root = installFixture(source, sealed, List.of(leaf, tree));
            discover(target, List.of(root));
            PeerHistory history = new PeerHistory(target);
            drain(history, source);
            assertEquals("INVALID", history.status(root).state());
            assertEquals(1, history.invalidCommits());
            assertTrue(roots(target).isEmpty());
        }
    }

    @Test
    void validCiphertextWithWrongWholeFileDigestNeverBecomesRetained() throws Exception {
        try (Workspace source = init("source");
                Workspace target = join(source)) {
            byte[] actual = "actual".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] wrong = Sha256.of("wrong!".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            SealedObject data = source.sealer().forAuthor(source.actor()).seal(ObjectKind.DATA, actual);
            Version v = new Version(
                    new VersionId(Identifier.random(RandomSource.secure()).encoded()),
                    new RepositoryPath("note"),
                    Kind.FILE,
                    new Dot(source.actorId(), 1),
                    VersionVector.empty().with(source.actorId(), 1),
                    Set.of(),
                    new Content(Sha256.hex(wrong), actual.length),
                    Attributes.none());
            FileManifest manifest =
                    new FileManifest(actual.length, wrong, List.of(new ManifestEntry(data.ref(), 0, actual.length)));
            Changeset.Written tree = Changeset.write(
                    List.of(ChangesetRecord.of(v, manifest)), source.sealer().forAuthor(source.actor()));
            Commit commit = new Commit(
                    source.config().repoId(),
                    source.epoch(),
                    source.actor(),
                    1,
                    Optional.empty(),
                    tree.root(),
                    tree.dependencies(),
                    0);
            SealedObject sealed = signed(source, source.state().actorKey(), commit);
            List<SealedObject> deps = new ArrayList<>(tree.pages());
            deps.add(data);
            RetainedStore.Ref root = installFixture(source, sealed, deps);
            ActorKey childKey = ActorKey.generate(RandomSource.secure());
            Identifier childActor = childKey.actor();
            var childId = new io.fginc.syncr.model.ActorId(childActor.encoded());
            Version child = new Version(
                    new VersionId(Identifier.random(RandomSource.secure()).encoded()),
                    v.path(),
                    Kind.TOMBSTONE,
                    new Dot(childId, 1),
                    v.vector().with(childId, 1),
                    Set.of(v.id()),
                    null,
                    Attributes.none());
            Changeset.Written childTree = Changeset.write(
                    List.of(ChangesetRecord.of(child)), source.sealer().forAuthor(childActor));
            Commit childCommit = new Commit(
                    source.config().repoId(),
                    source.epoch(),
                    childActor,
                    1,
                    Optional.empty(),
                    childTree.root(),
                    List.of(),
                    0);
            SealedObject childSealed = signed(source, childKey, childCommit);
            RetainedStore.Ref childRoot = installFixture(source, childSealed, childTree.pages());
            discover(target, List.of(childRoot, root));
            PeerHistory history = new PeerHistory(target);
            drain(history, source);
            assertEquals("INVALID", history.status(root).state());
            assertFalse(history.status(root).retained());
            assertEquals("INVALID", history.status(childRoot).state());
            assertEquals(2, history.invalidCommits());
            assertTrue(roots(target).isEmpty());
        }
    }

    @Test
    void authorForkAndItsChildNeverEnterRetainedInventory() throws Exception {
        try (Workspace source = init("source");
                Workspace target = join(source)) {
            SealedObject leaf = source.sealer()
                    .forAuthor(source.actor())
                    .seal(
                            ObjectKind.CHANGESET,
                            ByteBuffer.allocate(5).put((byte) 1).putInt(0).array());
            List<RetainedStore.Ref> candidates = new ArrayList<>();
            byte[] forkHash = null;
            for (int sequence = 1; sequence <= 3; sequence++) {
                Commit commit = new Commit(
                        source.config().repoId(),
                        source.epoch(),
                        source.actor(),
                        sequence,
                        sequence == 3 ? Optional.of(forkHash) : Optional.empty(),
                        leaf.ref(),
                        List.of(),
                        0);
                SealedObject sealed = signed(source, source.state().actorKey(), commit);
                candidates.add(installFixture(source, sealed, List.of(leaf)));
                if (sequence == 2) forkHash = sealed.hash();
            }
            discover(target, candidates);
            PeerHistory history = new PeerHistory(target);
            drain(history, source);
            assertEquals("RETAINED", history.status(candidates.get(0)).state());
            assertEquals("INVALID", history.status(candidates.get(1)).state());
            assertEquals("INVALID", history.status(candidates.get(2)).state());
            assertEquals(1, roots(target).size());
        }
    }

    @Test
    void manifestDigestResumesAcrossRestartWithoutRefetchingOrBufferingWholeFile() throws Exception {
        try (Workspace source = init("source")) {
            byte[] content = new byte[1000];
            java.util.Arrays.fill(content, (byte) 'a');
            SealedObject data = source.sealer().forAuthor(source.actor()).seal(ObjectKind.DATA, new byte[] {'a'});
            List<ManifestEntry> segments = Collections.nCopies(content.length, new ManifestEntry(data.ref(), 0, 1));
            byte[] digest = Sha256.of(content);
            Version v = new Version(
                    new VersionId(Identifier.random(RandomSource.secure()).encoded()),
                    new RepositoryPath("fragmented"),
                    Kind.FILE,
                    new Dot(source.actorId(), 1),
                    VersionVector.empty().with(source.actorId(), 1),
                    Set.of(),
                    new Content(Sha256.hex(digest), content.length),
                    Attributes.none());
            Changeset.Written tree = Changeset.write(
                    List.of(ChangesetRecord.of(v, new FileManifest(content.length, digest, segments))),
                    source.sealer().forAuthor(source.actor()));
            Commit commit = new Commit(
                    source.config().repoId(),
                    source.epoch(),
                    source.actor(),
                    1,
                    Optional.empty(),
                    tree.root(),
                    tree.dependencies(),
                    0);
            SealedObject sealed = signed(source, source.state().actorKey(), commit);
            List<SealedObject> deps = new ArrayList<>(tree.pages());
            deps.add(data);
            RetainedStore.Ref root = installFixture(source, sealed, deps);
            int[] downloads = {0};
            PeerHistory.Fetcher counted = (ref, out) -> {
                downloads[0]++;
                fetcher(source).fetch(ref, out);
            };
            try (Workspace target = join(source)) {
                discover(target, List.of(root));
                PeerHistory history = new PeerHistory(target);
                history.advance(counted, 128);
                PeerHistory.Step digestOnly = history.advance(counted, 128);
                assertEquals(0, digestOnly.downloaded());
                assertEquals(128, digestOnly.advanced());
                assertEquals(1, history.pendingCommits());
                assertFalse(history.status(root).retained());
            }
            int beforeRestart = downloads[0];
            try (Workspace target = Workspace.openPeer(dir.resolve("receiver"), Corpus.PASSPHRASE.toCharArray())) {
                PeerHistory history = new PeerHistory(target);
                for (int i = 0; i < 8 && history.pendingCommits() != 0; i++) history.advance(counted, 128);
                assertEquals(0, history.pendingCommits());
                assertTrue(history.status(root).retained());
                assertEquals(beforeRestart, downloads[0]);
            }
        }
    }

    @Test
    void rejectionRevokesDescendantsAndInventorySkipsDurableOffsetGaps() throws Exception {
        try (Workspace source = init("source");
                Workspace target = join(source)) {
            Files.writeString(source.root().resolve("note"), "one");
            new Publisher(source).publish(Scanner.HashPolicy.ALL);
            Files.writeString(source.root().resolve("note"), "two");
            new Publisher(source).publish(Scanner.HashPolicy.ALL);
            List<RetainedStore.Ref> published = roots(source);
            discover(target, published);
            PeerHistory history = new PeerHistory(target);
            drain(history, source);
            assertEquals(2, roots(target).size());
            target.state().transaction(tx -> {
                PeerHistory.reject(tx, source.actorId().value(), 1);
                return null;
            });
            assertEquals(2, history.invalidCommits());
            for (var ref : published) {
                assertEquals("INVALID", history.status(ref).state());
                assertThrows(
                        io.fginc.syncr.storage.spi.StorageException.class,
                        () -> target.retainedStore().orElseThrow().openExact(ref));
                assertTrue(
                        target.retainedStore().orElseThrow().presence(ref.key()).isPresent());
            }
            RetainedStore retained = target.retainedStore().orElseThrow();
            RetainedStore.Page page = retained.inventory(retained.generation(), 0, null, 1, 1024);
            assertTrue(page.entries().isEmpty());
            assertTrue(page.done());
            assertEquals(2, page.through());
            assertEquals(page.through(), page.next());
        }
    }

    @Test
    void catalogRemainsInvisibleUntilGenerationMarkerIsForced() throws Exception {
        try (Workspace source = init("source")) {
            RetainedStore retained = source.retainedStore().orElseThrow();
            boolean[] observed = {false};
            retained.hooks(point -> {
                if (point.equals("before-marker-force")) {
                    observed[0] = true;
                    var page = retained.inventory(retained.generation(), 0, null, 128, 65536);
                    assertTrue(page.entries().isEmpty());
                    assertEquals(0, page.through());
                }
            });
            Files.writeString(source.root().resolve("note"), "durable");
            new Publisher(source).publish(Scanner.HashPolicy.ALL);
            assertTrue(observed[0]);
            assertEquals(1, roots(source).size());
        }
    }

    private static RetainedStore.Ref installFixture(
            Workspace source, SealedObject root, List<SealedObject> dependencies) {
        RetainedStore store = source.retainedStore().orElseThrow();
        List<RetainedStore.Ref> refs = new ArrayList<>();
        for (SealedObject object : dependencies)
            refs.add(store.installExact(
                    new ObjectKey(object.namespace(), object.name()),
                    Corpus.SIZE.b(),
                    Sha256.hex(object.hash()),
                    ReplayableSource.of(object.bytes())));
        RetainedStore.Ref ref = store.installExact(
                new ObjectKey(root.namespace(), root.name()),
                Corpus.SIZE.b(),
                Sha256.hex(root.hash()),
                ReplayableSource.of(root.bytes()));
        refs.add(ref);
        source.state().transaction(tx -> {
            store.advertise(tx, ref, refs);
            return null;
        });
        store.acknowledge();
        return ref;
    }

    @Test
    void aCommitFromANewerVersionWaitsInsteadOfBeingRefused() throws Exception {
        try (Workspace source = init("source");
                Workspace target = join(source)) {
            SealedObject leaf =
                    source.sealer().forAuthor(source.actor()).seal(ObjectKind.CHANGESET, new byte[] {1, 0, 0, 0, 0});
            Commit commit = new Commit(
                    source.config().repoId(),
                    source.epoch(),
                    source.actor(),
                    1,
                    Optional.empty(),
                    leaf.ref(),
                    List.of(),
                    0);
            byte[] record = commit.encode();
            ByteBuffer.wrap(record).putInt(18, 2);
            RetainedStore.Ref root = installFixture(
                    source,
                    source.sealer()
                            .sealAt(
                                    ObjectKind.COMMIT,
                                    commit.namespace(),
                                    commit.name(),
                                    SignedRecord.sign(source.state().actorKey(), ObjectKind.COMMIT, record)),
                    List.of(leaf));
            discover(target, List.of(root));
            PeerHistory history = new PeerHistory(target);
            history.advance(fetcher(source), 8);
            assertEquals("PENDING_DEPENDENCIES", history.status(root).state());
            assertEquals(0, history.invalidCommits());
            assertTrue(target.writeRefusal().orElseThrow().contains("update syncr"));
            assertTrue(target.fenced().isEmpty(), "receiving goes on");
            assertTrue(Gaps.of(target, Optional.empty()).describe().getFirst().contains("newer version of syncr"));
        }
    }

    private static SealedObject signed(Workspace ws, ActorKey key, Commit commit) {
        return ws.sealer()
                .sealAt(
                        ObjectKind.COMMIT,
                        commit.namespace(),
                        commit.name(),
                        SignedRecord.sign(key, ObjectKind.COMMIT, commit.encode()));
    }
}
