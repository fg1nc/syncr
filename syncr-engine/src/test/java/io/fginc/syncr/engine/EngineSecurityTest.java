package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.format.ChangesetRecord;
import io.fginc.syncr.format.Checkpoint;
import io.fginc.syncr.format.MembershipRecord;
import io.fginc.syncr.format.ObjectSealer;
import io.fginc.syncr.format.RecreatedRecord;
import io.fginc.syncr.format.RepositoryWriter;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.Attributes;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.Operations;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Adversarial engine boundary regressions for SYN-031. */
class EngineSecurityTest {
    @TempDir
    Path dir;

    private Workspace init(String name) throws IOException {
        return Corpus.init(Files.createDirectories(dir.resolve(name)), dir.resolve("store"));
    }

    private Workspace connect(String name, Identifier repoId) throws IOException {
        return Workspace.connect(
                Files.createDirectories(dir.resolve(name)),
                "filesystem",
                Map.of("root", dir.resolve("store").toString()),
                repoId,
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover());
    }

    private static void publish(Workspace ws, String name) throws IOException {
        Files.writeString(ws.root().resolve(name), "retained history");
        assertTrue(new Publisher(ws).publish().published());
    }

    @Test
    void unreadableCheckpointRootsBlockCollectionAfterTheGraceExpires() throws IOException {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
        try (Workspace ws = init("a")) {
            publish(ws, "file.txt");
            Checkpoints.Written checkpoint = new Checkpoints(ws).write().orElseThrow();
            ObjectKey root =
                    new ObjectKey(Checkpoint.namespace(checkpoint.actor()), ObjectSealer.commitName(checkpoint.seq()));
            byte[] corrupt = ws.provider().getBytes(root, Corpus.SIZE.b());
            corrupt[corrupt.length - 1] ^= 1;
            // The provider returns a corrupt authenticated root while leaving its pages present.
            Path store = Path.of(ws.config().providerConfig().get("root"));
            Files.write(store.resolve(root.namespace()).resolve(root.name()), corrupt);
            Collector collector = new Collector(ws, now::get, Duration.ofDays(7));
            Collector.Report first = collector.run(false);
            assertEquals(1, first.unreadable());
            assertTrue(first.candidates() > 0, "the corrupt checkpoint's pages cannot be reached");
            now.set(now.get().plus(Duration.ofDays(8)));
            assertThrows(EngineException.class, () -> collector.run(true));
            Collector.Report late = collector.run(false);
            assertTrue(late.deletable() > 0, "the grace period alone no longer protects those pages");
            assertEquals(0, late.deleted());
            assertEquals(first.objectsOnStore(), late.objectsOnStore());
            assertThrows(EngineException.class, () -> new Maintenance(ws).propose());
        }
    }

    @Test
    void hiddenKnownActorsRemainMembersAndTheirMissingRootsBlockDeletion() throws IOException {
        try (Workspace a = init("a");
                Workspace b = connect("b", a.config().repoId())) {
            publish(b, "from-b.txt");
            new Indexer(a).poll();
            new Maintenance(a).propose();
            new Maintenance(a).acknowledgeIfQuiet().orElseThrow();
            // A stale listing omits the entire actor subtree after A has durably indexed it.
            Path actorDirectory = Path.of(a.config().providerConfig().get("root"))
                    .resolve("commits")
                    .resolve(b.actor().encoded());
            try (var walk = Files.walk(actorDirectory)) {
                for (Path path :
                        walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
            assertFalse(a.provider()
                    .list("commits", Optional.empty())
                    .childNamespaces()
                    .contains(b.actor().encoded()));
            assertTrue(new Maintenance(a).status().outstanding().contains(b.actor()));
            assertThrows(EngineException.class, () -> new Maintenance(a).sweep());
            Collector.Marked marked = new Collector(a).mark();
            assertTrue(marked.unreadable() > 0, "a missing known root is an unknown mark, not garbage");
        }
    }

    @Test
    void checkpointVersionsMustBeInsideTheConfirmedFrontier() throws IOException {
        try (Workspace a = init("a")) {
            publish(a, "honest.txt");
            Version outside = Operations.createDirectory(
                    new VersionId(Identifier.random(RandomSource.secure()).encoded()),
                    new RepositoryPath("injected"),
                    new Dot(a.actorId(), 2),
                    Attributes.none());
            byte[] hash = a.reader().commitHash(a.fetcher(), a.actor(), 1).orElseThrow();
            upload(
                    a,
                    a.writer()
                            .writeCheckpoint(
                                    a.config().repoId(),
                                    a.epoch(),
                                    a.actor(),
                                    99,
                                    List.of(new Checkpoint.Frontier(a.actor(), 1, hash)),
                                    List.of(ChangesetRecord.of(outside)),
                                    0));
            try (Workspace fresh = connect("fresh", a.config().repoId())) {
                List<String> notes = new ArrayList<>();
                assertTrue(new Checkpoints(fresh).restoreIfFresh(notes).isEmpty());
                assertTrue(
                        notes.stream().anyMatch(n -> n.contains("outside its authenticated frontier")),
                        notes.toString());
                assertTrue(new Indexer(fresh).snapshot().histories().isEmpty());
                assertTrue(fresh.state().transaction(tx -> tx.commitLog().all()).isEmpty());
            }
        }
    }

    @Test
    @Timeout(30)
    void checkpointFrontierExpansionIsBoundedBeforeAllocatingLocalRows() throws IOException {
        try (Workspace a = init("a")) {
            upload(
                    a,
                    a.writer()
                            .writeCheckpoint(
                                    a.config().repoId(),
                                    a.epoch(),
                                    a.actor(),
                                    99,
                                    List.of(new Checkpoint.Frontier(
                                            a.actor(), Long.MAX_VALUE, Sha256.of(new byte[] {1}))),
                                    List.of(),
                                    0));
            try (Workspace fresh = connect("fresh", a.config().repoId())) {
                List<String> notes = new ArrayList<>();
                assertTrue(new Checkpoints(fresh).restoreIfFresh(notes).isEmpty());
                assertTrue(notes.stream().anyMatch(n -> n.contains("bounded adoption limit")), notes.toString());
                assertTrue(fresh.state().transaction(tx -> tx.commitLog().all()).isEmpty());
            }
        }
    }

    @Test
    void anObservedNextEpochFencesDestructiveOperationsWithoutAPoll() throws IOException {
        try (Workspace ws = init("a")) {
            // The old keys cannot authenticate the new epoch; existence already requires this client to stop.
            ws.provider()
                    .put(new ObjectKey(MembershipRecord.NAMESPACE, MembershipRecord.name(ws.epoch() + 1)), new byte[] {1
                    });
            assertThrows(EngineException.class, () -> new Collector(ws).run(true));
            assertThrows(EngineException.class, () -> new Maintenance(ws).propose());
            assertThrows(EngineException.class, () -> new Maintenance(ws).sweep());
            assertThrows(EngineException.class, () -> new Checkpoints(ws).write());
            assertThrows(EngineException.class, () -> new Recreation(ws).finish(true));
            assertTrue(ws.fenced().isPresent());
        }
    }

    @Test
    void finishingFromAnUnswitchedMemberStillRequiresItsAcknowledgement() throws IOException {
        try (Workspace a = init("a")) {
            publish(a, "honest.txt");
            var pointer = a.writer()
                    .writeRecreated(new RecreatedRecord.Pointer(
                            a.config().repoId(),
                            a.epoch(),
                            a.actor(),
                            0,
                            Identifier.random(RandomSource.secure()),
                            Corpus.SIZE.b(),
                            "filesystem",
                            Map.of("root", dir.resolve("new-store").toString())));
            a.provider().put(new ObjectKey(pointer.namespace(), pointer.name()), pointer.bytes());
            Recreation.Finished result = new Recreation(a).finish(false);
            assertThrows(EngineException.class, () -> new Recreation(a).finish(true));
            assertTrue(result.outstanding().contains(a.actor()));
            assertFalse(result.done());
            assertEquals(0, result.deleted());
            assertEquals(Corpus.SIZE.b(), a.provider().getBytes(Workspace.BOOTSTRAP, Corpus.SIZE.b()).length);
        }
    }

    @Test
    void recreationRefusesToPublishACutoverPointerFromAnIncompleteSourceView() throws IOException {
        try (Workspace a = init("a")) {
            publish(a, "honest.txt");
            var commit = a.reader().readCommit(a.fetcher(), a.actor(), 1).commit();
            var missing = commit.changesetRoot();
            a.provider()
                    .delete(new ObjectKey(missing.namespace(), missing.name().encoded()));
            try (Workspace fresh = connect("fresh", a.config().repoId())) {
                EngineException failure = assertThrows(
                        EngineException.class,
                        () -> new Recreation(fresh)
                                .recreate(
                                        dir.resolve("config"),
                                        "new passphrase".toCharArray(),
                                        Corpus.SIZE,
                                        false,
                                        Providers.discover(),
                                        Credentials.none()));
                assertTrue(failure.getMessage().contains("incomplete repository view"), failure.getMessage());
                assertTrue(new Recreation(fresh).pointer().isEmpty(), "no irreversible cutover from a partial export");
                assertFalse(Files.exists(Config.stateDirectory(fresh.root()).resolve(Recreation.STAGING)));
            }
        }
    }

    @Test
    void unsafeAuthenticatedCommitIsQuarantinedAndIndependentValidPublicationStillApplies() throws IOException {
        try (Workspace bad = init("bad");
                Workspace good = connect("good", bad.config().repoId());
                Workspace fresh = connect("fresh", bad.config().repoId())) {
            Version unsafe = Operations.createDirectory(
                    new VersionId(Identifier.random(RandomSource.secure()).encoded()),
                    new RepositoryPath(".syncr/injected"),
                    new Dot(bad.actorId(), 1),
                    Attributes.none());
            var set = bad.writer()
                    .write(
                            bad.config().repoId(),
                            bad.epoch(),
                            bad.actor(),
                            1,
                            Optional.empty(),
                            List.of(RepositoryWriter.Entry.of(unsafe)),
                            0);
            for (var object : set.uploadOrder()) {
                bad.provider().put(new ObjectKey(object.namespace(), object.name()), object.bytes());
            }
            Indexer.PollReport rejected = new Indexer(fresh).poll();
            assertEquals(1, rejected.invalid(), rejected.toString());
            assertTrue(new Indexer(fresh).snapshot().histories().isEmpty());
            assertFalse(Files.exists(Config.stateDirectory(fresh.root()).resolve("injected")));
            publish(good, "safe.txt");
            assertEquals(1, new Indexer(fresh).poll().indexed());
            new Applier(fresh).apply();
            assertEquals("retained history", Files.readString(fresh.root().resolve("safe.txt")));
        }
    }

    @Test
    void checkpointUnsafePathsAreRejectedBeforeAnyRowsAreAdopted() throws IOException {
        try (Workspace a = init("a")) {
            publish(a, "honest.txt");
            Version unsafe = Operations.createDirectory(
                    new VersionId(Identifier.random(RandomSource.secure()).encoded()),
                    new RepositoryPath(".syncr/injected"),
                    new Dot(a.actorId(), 1),
                    Attributes.none());
            byte[] hash = a.reader().commitHash(a.fetcher(), a.actor(), 1).orElseThrow();
            upload(
                    a,
                    a.writer()
                            .writeCheckpoint(
                                    a.config().repoId(),
                                    a.epoch(),
                                    a.actor(),
                                    99,
                                    List.of(new Checkpoint.Frontier(a.actor(), 1, hash)),
                                    List.of(ChangesetRecord.of(unsafe)),
                                    0));
            try (Workspace fresh = connect("fresh", a.config().repoId())) {
                List<String> notes = new ArrayList<>();
                assertTrue(new Checkpoints(fresh).restoreIfFresh(notes).isEmpty());
                assertTrue(notes.stream().anyMatch(n -> n.contains("unsafe repository path")), notes.toString());
                assertTrue(fresh.state().transaction(tx -> tx.commitLog().all()).isEmpty());
                assertTrue(new Indexer(fresh).snapshot().histories().isEmpty());
            }
        }
    }

    @Test
    void anObservedEpochCannotDisappearForAnAlreadyOpenWorkspace() throws IOException {
        try (Workspace ws = init("a")) {
            ObjectKey next = new ObjectKey(MembershipRecord.NAMESPACE, MembershipRecord.name(ws.epoch() + 1));
            ws.provider().put(next, new byte[] {1});
            assertEquals(Optional.of(2), new Members(ws).newerEpoch());
            ws.provider().delete(next); // provider now hides what this client already observed
            assertEquals(Optional.of(2), new Members(ws).newerEpoch());
            assertTrue(new Members(ws).refreshFence().isPresent());
            assertEquals("FENCED", new Publisher(ws).publish().state());
        }
    }

    @Test
    void anObservedRecreationCannotDisappearForAnAlreadyOpenWorkspace() throws IOException {
        try (Workspace ws = init("a")) {
            var pointer = ws.writer()
                    .writeRecreated(new RecreatedRecord.Pointer(
                            ws.config().repoId(),
                            ws.epoch(),
                            ws.actor(),
                            0,
                            Identifier.random(RandomSource.secure()),
                            Corpus.SIZE.b(),
                            "filesystem",
                            Map.of("root", dir.resolve("new-store").toString())));
            ObjectKey key = new ObjectKey(pointer.namespace(), pointer.name());
            ws.provider().put(key, pointer.bytes());
            assertTrue(new Recreation(ws).pointer().isPresent());
            ws.provider().delete(key); // provider hides the authenticated cutover after it was observed
            assertTrue(new Recreation(ws).pointer().isEmpty());
            Files.writeString(ws.root().resolve("late.txt"), "must stay local after cutover");
            assertEquals("FENCED", new Publisher(ws).publish().state());
            assertTrue(ws.state().transaction(tx -> tx.commitLog().all()).isEmpty());
        }
    }

    private static void upload(Workspace ws, RepositoryWriter.CheckpointSet set) {
        for (var object : set.uploadOrder()) {
            ws.provider().put(new ObjectKey(object.namespace(), object.name()), object.bytes());
        }
    }
}
