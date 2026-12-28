package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.peer.PeerEndpoint;
import io.fginc.syncr.engine.peer.PeerIdentity;
import io.fginc.syncr.engine.peer.PeerSession;
import io.fginc.syncr.engine.peer.PeerTrustStore;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.Providers;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The point of SYN-050: one folder, one history, reaching a peer directly and a backend that is
 * always up. The two destinations acknowledge separately, so what this checks is that neither
 * substitutes for the other, and that a commit made on either device ends up in both places with
 * the identity it was created with.
 */
@SuppressWarnings("try")
class HybridPeerAndBackendTest {
    private static final String PASSPHRASE = "hybrid peer and backend protected local input";

    @TempDir
    Path dir;

    @BeforeEach
    void retainedStorageIsSupported() {
        Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "retained history requires POSIX file attribute views");
    }

    @Test
    void aFolderReachesItsPeerDirectlyAndItsBackendAsWell() throws Exception {
        Path rootA = Files.createDirectories(dir.resolve("first"));
        Path rootB = Files.createDirectories(dir.resolve("second"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        WireSize size = new WireSize(WireSize.MIN);
        Identifier repoId;

        // Two devices that already share a P2P repository, as `peer init` and `peer join` leave it.
        try (Workspace a = Workspace.initPeer(rootA, PASSPHRASE.toCharArray(), size)) {
            repoId = a.config().repoId();
            Workspace.joinPeer(
                            rootB,
                            PASSPHRASE.toCharArray(),
                            a.provider().getBytes(Workspace.bootstrapKey(a.epoch()), size.b()),
                            a.fetcher())
                    .close();
        }

        // Only the first device publishes to the backend. The second device knows nothing about it.
        try (Workspace a = Workspace.attachBackend(
                rootA,
                "filesystem",
                Map.of("root", backend.toString()),
                PASSPHRASE.toCharArray(),
                Providers.discover(),
                Credentials.none())) {
            assertTrue(a.config().hybrid());
        }

        try (Workspace a = Workspace.open(rootA, PASSPHRASE.toCharArray(), Providers.discover());
                Workspace b = Workspace.openPeer(rootB, PASSPHRASE.toCharArray())) {
            assertTrue(a.config().hybrid(), "the hybrid root reopens as one");
            assertTrue(a.retainedStore().isPresent(), "and still keeps retained history");
            assertEquals(repoId, b.config().repoId());

            Files.writeString(rootA.resolve("note.txt"), "made on the first device", StandardCharsets.UTF_8);
            assertEquals(
                    "LOCAL_COMMITTED",
                    new Publisher(a).publish(Scanner.HashPolicy.ALL).state());

            // The peer route carries it.
            replicate(a, b);
            new Applier(b).apply();
            assertEquals(
                    "made on the first device", Files.readString(rootB.resolve("note.txt"), StandardCharsets.UTF_8));

            // The backend route carries the same commit, and owes nothing afterwards.
            BackendDelivery delivery = new BackendDelivery(a);
            BackendDelivery.Status status = delivery.status();
            for (int i = 0; i < 16 && !status.complete(); i++) status = delivery.deliver();
            assertTrue(status.complete(), status.toString());
        }

        // A third device, which has met neither of the two, restores the folder from the backend.
        Path restored = Files.createDirectories(dir.resolve("restored"));
        try (Workspace c = Workspace.connect(
                restored,
                "filesystem",
                Map.of("root", backend.toString()),
                repoId,
                PASSPHRASE.toCharArray(),
                Providers.discover())) {
            new Indexer(c).poll();
            new Applier(c).apply();
            assertEquals(
                    "made on the first device", Files.readString(restored.resolve("note.txt"), StandardCharsets.UTF_8));
            assertTrue(new Verifier(c).verify().ok());
        }
    }

    /**
     * The hybrid root is in the middle: a third device publishes only to the backend, and the peer
     * has no backend at all. Applying the change to the folder is not enough, because retained
     * history is what a peer reads; a commit this device applied but did not retain is one it
     * cannot pass on.
     */
    @Test
    void aCommitLearnedFromTheBackendReachesThePeerToo() throws Exception {
        Path rootA = Files.createDirectories(dir.resolve("first"));
        Path rootB = Files.createDirectories(dir.resolve("second"));
        Path rootC = Files.createDirectories(dir.resolve("third"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        WireSize size = new WireSize(WireSize.MIN);
        Identifier repoId;

        try (Workspace a = Workspace.initPeer(rootA, PASSPHRASE.toCharArray(), size)) {
            repoId = a.config().repoId();
            Workspace.joinPeer(
                            rootB,
                            PASSPHRASE.toCharArray(),
                            a.provider().getBytes(Workspace.bootstrapKey(a.epoch()), size.b()),
                            a.fetcher())
                    .close();
        }
        try (Workspace a = Workspace.attachBackend(
                rootA,
                "filesystem",
                Map.of("root", backend.toString()),
                PASSPHRASE.toCharArray(),
                Providers.discover(),
                Credentials.none())) {
            BackendDelivery delivery = new BackendDelivery(a);
            assertTrue(delivery.deliverAll().complete(), "the backend has the repository");
        }

        // A device that reaches the backend and nothing else.
        try (Workspace c = Workspace.connect(
                rootC,
                "filesystem",
                Map.of("root", backend.toString()),
                repoId,
                PASSPHRASE.toCharArray(),
                Providers.discover())) {
            new Indexer(c).poll();
            new Applier(c).apply();
            Files.writeString(rootC.resolve("third.txt"), "published to the server only", StandardCharsets.UTF_8);
            assertEquals(
                    "PUBLISHED",
                    new Publisher(c).publish(Scanner.HashPolicy.ALL).state());
        }

        try (Workspace a = Workspace.open(rootA, PASSPHRASE.toCharArray(), Providers.discover());
                Workspace b = Workspace.openPeer(rootB, PASSPHRASE.toCharArray())) {
            Indexer.PollReport poll = new Indexer(a).poll();
            assertEquals(1, poll.indexed(), poll.notes().toString());
            new Applier(a).apply();
            assertEquals(
                    "published to the server only",
                    Files.readString(rootA.resolve("third.txt"), StandardCharsets.UTF_8));

            // The peer has no backend, so anything it receives came through the hybrid root.
            replicate(a, b);
            new Applier(b).apply();
            assertEquals(
                    "published to the server only",
                    Files.readString(rootB.resolve("third.txt"), StandardCharsets.UTF_8));
        }
    }

    @Test
    void retainedQuotaDebtSurvivesRestartAndReachesAnOfflinePeerInOrder() throws Exception {
        Path root = Files.createDirectories(dir.resolve("hybrid"));
        Path peer = Files.createDirectories(dir.resolve("peer"));
        Path writer = Files.createDirectories(dir.resolve("writer"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        WireSize size = new WireSize(WireSize.MIN);
        try (Workspace a = Workspace.initPeer(root, PASSPHRASE.toCharArray(), size)) {
            Workspace.joinPeer(
                            peer,
                            PASSPHRASE.toCharArray(),
                            a.provider().getBytes(Workspace.bootstrapKey(a.epoch()), size.b()),
                            a.fetcher())
                    .close();
        }
        attach(root, backend);
        List<String> expected;
        try (Workspace a = Workspace.open(root, PASSPHRASE.toCharArray(), Providers.discover())) {
            assertTrue(new BackendDelivery(a).deliverAll().complete());
            RetainedStore retained = a.retainedStore().orElseThrow();
            retained.saveByteLimit(0);
            try (Workspace c = Workspace.connect(
                    writer,
                    "filesystem",
                    Map.of("root", backend.toString()),
                    a.config().repoId(),
                    PASSPHRASE.toCharArray(),
                    Providers.discover())) {
                for (int version = 1; version <= 2; version++) {
                    Files.writeString(writer.resolve("note.txt"), "version " + version);
                    assertTrue(new Publisher(c).publish(Scanner.HashPolicy.ALL).published());
                    Indexer.PollReport report = new Indexer(a).poll();
                    assertEquals(1, report.indexed());
                    assertEquals(version, report.pending(), report.toString());
                    assertEquals(version, new PeerProgress(a).localSummary().pending());
                    assertEquals(0, retained.catalogHeight(), "no partial advertisement");
                    new Applier(a).apply();
                    assertEquals("version " + version, Files.readString(root.resolve("note.txt")));
                }
                expected = versions(c);
                assertEquals(2, expected.size());
            }
        }
        try (Workspace a = Workspace.open(root, PASSPHRASE.toCharArray(), Providers.discover());
                Workspace b = Workspace.openPeer(peer, PASSPHRASE.toCharArray())) {
            Indexer indexer = new Indexer(a);
            assertEquals(2, indexer.pendingRetention());
            RetainedStore retained = a.retainedStore().orElseThrow();
            retained.saveByteLimit(Long.MAX_VALUE);
            for (int poll = 0; poll < 3; poll++) {
                Indexer.PollReport report = indexer.poll();
                assertEquals(0, report.indexed());
                assertEquals(0, report.pending(), report.toString());
                assertEquals(2, retained.catalogHeight());
                assertEquals(2, new PeerProgress(a).localSummary().locallyRecorded());
                assertEquals(0, new PeerProgress(a).localSummary().pending());
            }
            replicate(a, b);
            new Applier(b).apply();
            assertEquals(expected, versions(b));
            assertEquals("version 2", Files.readString(peer.resolve("note.txt")));
            assertTrue(new Verifier(b).verify().ok());
        }
    }

    @Test
    void theSameCommitArrivingByBothRoutesChangesNothing() throws Exception {
        Path rootA = Files.createDirectories(dir.resolve("first"));
        Path rootB = Files.createDirectories(dir.resolve("second"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        WireSize size = new WireSize(WireSize.MIN);

        try (Workspace a = Workspace.initPeer(rootA, PASSPHRASE.toCharArray(), size)) {
            Workspace.joinPeer(
                            rootB,
                            PASSPHRASE.toCharArray(),
                            a.provider().getBytes(Workspace.bootstrapKey(a.epoch()), size.b()),
                            a.fetcher())
                    .close();
        }
        // Both devices publish to the same backend, so each can learn the same commit twice:
        // once from the other over the direct session, once from the server.
        attach(rootA, backend);
        attach(rootB, backend);

        List<String> versionsOnA;
        try (Workspace a = Workspace.open(rootA, PASSPHRASE.toCharArray(), Providers.discover());
                Workspace b = Workspace.open(rootB, PASSPHRASE.toCharArray(), Providers.discover())) {
            Files.writeString(rootA.resolve("note.txt"), "captured once", StandardCharsets.UTF_8);
            assertEquals(
                    "LOCAL_COMMITTED",
                    new Publisher(a).publish(Scanner.HashPolicy.ALL).state());
            assertTrue(deliver(a).complete());
            versionsOnA = versions(a);
            assertEquals(1, versionsOnA.size(), versionsOnA.toString());

            // The peer route first.
            replicate(a, b);
            new Applier(b).apply();
            assertEquals("captured once", Files.readString(rootB.resolve("note.txt"), StandardCharsets.UTF_8));
            List<String> afterPeer = versions(b);
            assertEquals(versionsOnA, afterPeer, "the peer route carries the identity, not a copy of it");

            // Then the same commit again from the backend. An arrival is not an event that can
            // create a version: the object is named by its content, and the commit is already
            // indexed under that name.
            new Indexer(b).poll();
            new Applier(b).apply();
            assertEquals(afterPeer, versions(b), "the second arrival adds nothing");
            assertEquals(1, heads(b).size(), heads(b).toString());
            assertEquals(
                    "NOTHING_TO_PUBLISH",
                    new Publisher(b).publish(Scanner.HashPolicy.ALL).state(),
                    "and leaves nothing for this device to publish");

            // Nor in the other direction: A indexes the backend copy of its own commit.
            new Indexer(a).poll();
            new Applier(a).apply();
            assertEquals(versionsOnA, versions(a));
            assertEquals(
                    "NOTHING_TO_PUBLISH",
                    new Publisher(a).publish(Scanner.HashPolicy.ALL).state());
            assertTrue(deliver(a).complete(), "and owes the backend nothing new");
            assertTrue(new Verifier(a).verify().ok());
            assertTrue(new Verifier(b).verify().ok());
        }
    }

    @Test
    void aHybridRootStillRefusesToCollectItsHistory() throws Exception {
        Path root = Files.createDirectories(dir.resolve("first"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        try (Workspace ws = Workspace.initPeer(root, PASSPHRASE.toCharArray(), new WireSize(WireSize.MIN))) {
            Files.writeString(root.resolve("note.txt"), "kept forever", StandardCharsets.UTF_8);
            assertEquals(
                    "LOCAL_COMMITTED",
                    new Publisher(ws).publish(Scanner.HashPolicy.ALL).state());
        }
        attach(root, backend);
        try (Workspace ws = Workspace.open(root, PASSPHRASE.toCharArray(), Providers.discover())) {
            // Adding a backend does not make the history collectable. A peer may still need any
            // of it, and nothing here can prove otherwise.
            EngineException refused = org.junit.jupiter.api.Assertions.assertThrows(
                    EngineException.class, () -> new Collector(ws).run(true));
            assertTrue(refused.getMessage().contains("refused"), refused.getMessage());
            // Reporting what is reachable stays available, because it deletes nothing.
            assertTrue(new Collector(ws).run(false).candidates() >= 0);
        }
    }

    @Test
    void aConflictIsTheSameConflictWhicheverRouteTheEditsArriveBy() throws Exception {
        Path rootA = Files.createDirectories(dir.resolve("first"));
        Path rootB = Files.createDirectories(dir.resolve("second"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        WireSize size = new WireSize(WireSize.MIN);

        try (Workspace a = Workspace.initPeer(rootA, PASSPHRASE.toCharArray(), size)) {
            Files.writeString(rootA.resolve("note.txt"), "shared starting point", StandardCharsets.UTF_8);
            assertEquals(
                    "LOCAL_COMMITTED",
                    new Publisher(a).publish(Scanner.HashPolicy.ALL).state());
            Workspace.joinPeer(
                            rootB,
                            PASSPHRASE.toCharArray(),
                            a.provider().getBytes(Workspace.bootstrapKey(a.epoch()), size.b()),
                            a.fetcher())
                    .close();
        }
        attach(rootA, backend);
        attach(rootB, backend);

        try (Workspace a = Workspace.open(rootA, PASSPHRASE.toCharArray(), Providers.discover());
                Workspace b = Workspace.open(rootB, PASSPHRASE.toCharArray(), Providers.discover())) {
            replicate(a, b);
            new Applier(b).apply();
            assertEquals("shared starting point", Files.readString(rootB.resolve("note.txt"), StandardCharsets.UTF_8));

            // Both devices edit the same file while apart, and the two edits then travel by
            // different routes: one over the direct session, one through the server.
            Files.writeString(rootA.resolve("note.txt"), "edited on the first device", StandardCharsets.UTF_8);
            Files.writeString(rootB.resolve("note.txt"), "edited on the second device", StandardCharsets.UTF_8);
            assertEquals(
                    "LOCAL_COMMITTED",
                    new Publisher(a).publish(Scanner.HashPolicy.ALL).state());
            assertEquals(
                    "LOCAL_COMMITTED",
                    new Publisher(b).publish(Scanner.HashPolicy.ALL).state());
            assertTrue(deliver(b).complete(), "the second device's edit goes to the server");

            replicate(a, b);
            new Applier(b).apply();
            new Indexer(a).poll();
            new Applier(a).apply();

            // The route an edit arrived by is not part of the conflict, so both devices see the
            // same two sides. A device that kept only its own version is the failure here.
            List<Conflicts.Conflict> onA = new Conflicts(a).list();
            List<Conflicts.Conflict> onB = new Conflicts(b).list();
            assertEquals(1, onA.size(), onA.toString());
            assertEquals(1, onB.size(), onB.toString());
            assertEquals(2, onA.getFirst().sides().size(), onA.toString());
            assertEquals(
                    sides(onA.getFirst()),
                    sides(onB.getFirst()),
                    "both devices preserve the same versions whichever way each arrived");
            assertEquals(versions(a), versions(b));
            assertTrue(new Verifier(a).verify().ok());
            assertTrue(new Verifier(b).verify().ok());
        }
    }

    private static List<String> sides(Conflicts.Conflict conflict) {
        return conflict.sides().stream()
                .map(side -> side.representative().id().value())
                .sorted()
                .toList();
    }

    private void attach(Path root, Path backend) {
        Workspace.attachBackend(
                        root,
                        "filesystem",
                        Map.of("root", backend.toString()),
                        PASSPHRASE.toCharArray(),
                        Providers.discover(),
                        Credentials.none())
                .close();
    }

    private static BackendDelivery.Status deliver(Workspace ws) {
        BackendDelivery delivery = new BackendDelivery(ws);
        BackendDelivery.Status status = delivery.status();
        for (int i = 0; i < 16 && !status.complete(); i++) status = delivery.deliver();
        return status;
    }

    private static List<String> versions(Workspace ws) {
        return new History(ws)
                .list(new io.fginc.syncr.model.RepositoryPath("note.txt")).stream()
                        .map(entry -> entry.version().id().value())
                        .sorted()
                        .toList();
    }

    private static List<String> heads(Workspace ws) {
        return new History(ws)
                .list(new io.fginc.syncr.model.RepositoryPath("note.txt")).stream()
                        .filter(History.Entry::head)
                        .map(entry -> entry.version().id().value())
                        .toList();
    }

    /**
     * A device keeps its identity across exchanges, as a real one does. Creating it every time
     * made a second call fail, which limited any test to a single meeting between the two.
     */
    private static PeerIdentity identity(Path file) throws Exception {
        return Files.isRegularFile(file) ? PeerIdentity.load(file) : PeerIdentity.create(file);
    }

    /** One bounded direct peer exchange between two open workspaces. */
    private void replicate(Workspace a, Workspace b) throws Exception {
        replicateFrom(dir, a, b);
    }

    void replicateFrom(Path dir, Workspace a, Workspace b) throws Exception {
        PeerIdentity deviceA = identity(dir.resolve("device-a/identity"));
        PeerIdentity deviceB = identity(dir.resolve("device-b/identity"));
        WorkspacePeerRepository repositoryA =
                new WorkspacePeerRepository(a, a.retainedStore().orElseThrow().generation());
        WorkspacePeerRepository repositoryB =
                new WorkspacePeerRepository(b, b.retainedStore().orElseThrow().generation());
        try (PeerTrustStore trustA = new PeerTrustStore(dir.resolve("device-a"));
                PeerTrustStore trustB = new PeerTrustStore(dir.resolve("device-b"))) {
            trustA.approve(
                    deviceB.deviceId(),
                    repositoryA.open().repoId(),
                    a.root(),
                    repositoryA.open().actorId(),
                    repositoryB.open().actorId());
            trustB.approve(
                    deviceA.deviceId(),
                    repositoryB.open().repoId(),
                    b.root(),
                    repositoryB.open().actorId(),
                    repositoryA.open().actorId());
            PeerReplicator replicatorB = new PeerReplicator(b);
            try (PeerEndpoint endpointA = new PeerEndpoint(deviceA, trustA, List.of(repositoryA));
                    PeerEndpoint endpointB = new PeerEndpoint(deviceB, trustB, List.of(repositoryB))) {
                endpointA.activeHandler(new PeerReplicator(a).handler());
                InetSocketAddress address =
                        endpointA.listen(new InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0));
                try (PeerSession session = endpointB.connect(
                        address, deviceA.deviceId(), repositoryB.open().repoId())) {
                    assertTrue(session.authenticated(), "the peer session is open");
                    for (int i = 0; i < 64; i++) {
                        PeerReplicator.Report report = replicatorB.replicate(session, 128);
                        replicatorB.apply();
                        if (report.pending() == 0
                                && report.inventoryComplete()
                                && report.discovered() == 0
                                && report.downloaded() == 0) return;
                    }
                    fail("bounded peer replication did not become quiescent");
                }
            }
        }
    }
}
