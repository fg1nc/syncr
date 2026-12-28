package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.Applier;
import io.fginc.syncr.engine.History;
import io.fginc.syncr.engine.PeerProgress;
import io.fginc.syncr.engine.PeerReplicator;
import io.fginc.syncr.engine.Publisher;
import io.fginc.syncr.engine.Workspace;
import io.fginc.syncr.engine.WorkspacePeerRepository;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.model.RepositoryPath;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Two independent retained stores that only ever meet through a relay, and the bounded replication
 * steps that make them converge.
 *
 * <p>Nothing here knows which relay: {@link #connect(RelayDaemon)} uses the real daemon, and
 * {@link #connect(RelayDaemon, RelaySplice.Factory)} puts a middlebox where the relay's splice point
 * is, so a hostile or dying relay can be driven against the same stores.
 */
final class RelayPeers implements AutoCloseable {
    private static final String PASSPHRASE = "relay replication protected local input";

    final Path rootA;
    final Path rootB;
    final Workspace a;
    final Workspace b;
    final PeerReplicator repA;
    final PeerReplicator repB;
    final PeerIdentity identityA;
    final PeerIdentity identityB;
    final String repoId;
    private final PeerTrustStore trustA;
    private final PeerTrustStore trustB;
    private PeerEndpoint endpointA;
    private PeerEndpoint endpointB;
    private PeerSession sessionA;
    private PeerSession sessionB;
    private RelaySplice splice;

    RelayPeers(Path base) throws Exception {
        rootA = base.resolve("first");
        rootB = base.resolve("second");
        WireSize size = new WireSize(WireSize.MIN);
        a = Workspace.initPeer(rootA, PASSPHRASE.toCharArray(), size);
        b = Workspace.joinPeer(
                rootB,
                PASSPHRASE.toCharArray(),
                a.provider().getBytes(Workspace.bootstrapKey(a.epoch()), size.b()),
                a.fetcher());
        repA = new PeerReplicator(a);
        repB = new PeerReplicator(b);
        identityA = PeerIdentity.create(base.resolve("device-first/identity"));
        identityB = PeerIdentity.create(base.resolve("device-second/identity"));
        trustA = new PeerTrustStore(base.resolve("device-first"));
        trustB = new PeerTrustStore(base.resolve("device-second"));
        repoId = repository(a).open().repoId();
    }

    Publisher.Outcome publishA() throws IOException {
        return new Publisher(a).publish(Scanner.HashPolicy.ALL);
    }

    Publisher.Outcome publishB() throws IOException {
        return new Publisher(b).publish(Scanner.HashPolicy.ALL);
    }

    void connect(RelayDaemon operator) throws Exception {
        connect(operator, null);
    }

    /** Opens the pair of routes and runs the ordinary pinned peer handshake over both of them. */
    void connect(RelayDaemon operator, RelaySplice.Factory middlebox) throws Exception {
        WorkspacePeerRepository repositoryA = repository(a);
        WorkspacePeerRepository repositoryB = repository(b);
        trustA.approve(
                identityB.deviceId(),
                repoId,
                rootA,
                repositoryA.open().actorId(),
                repositoryB.open().actorId());
        trustB.approve(
                identityA.deviceId(),
                repoId,
                rootB,
                repositoryB.open().actorId(),
                repositoryA.open().actorId());
        endpointA = new PeerEndpoint(identityA, trustA, List.of(repositoryA));
        endpointB = new PeerEndpoint(identityB, trustB, List.of(repositoryB));
        endpointA.activeHandler(repA.handler());
        endpointB.activeHandler(repB.handler());
        operator.awaitQuiet();
        RelayDaemon.Routes routes = operator.pair(identityA, identityB, repoId, event -> {});
        RelayRoute routeB = routes.second();
        if (middlebox != null) {
            splice = middlebox.create(routeB.attach());
            routeB = new RelayRoute(
                    splice.clientSide(),
                    splice.clientSide(),
                    routeB.repoId(),
                    routeB.peerDeviceId(),
                    routeB.routeGeneration(),
                    routeB.tunnelId(),
                    routeB.expiresAt(),
                    routeB.initiator(),
                    event -> {});
        }
        RelayRoute openB = routeB;
        CompletableFuture<PeerSession> first = CompletableFuture.supplyAsync(() -> {
            try {
                return endpointA.connect(routes.first());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        sessionB = endpointB.connect(openB);
        sessionA = first.get(30, TimeUnit.SECONDS);
        assertTrue(sessionA.authenticated());
        assertTrue(sessionB.authenticated());
    }

    RelaySplice splice() {
        return splice;
    }

    /** One bounded replication and application step in both directions. */
    boolean step() throws IOException {
        PeerReplicator.Report fromB = repA.replicate(sessionA, 128);
        PeerReplicator.Report fromA = repB.replicate(sessionB, 128);
        Applier.Report appliedA = repA.apply();
        Applier.Report appliedB = repB.apply();
        return fromA.pending() == 0
                && fromB.pending() == 0
                && fromA.inventoryComplete()
                && fromB.inventoryComplete()
                && fromA.discovered() == 0
                && fromB.discovered() == 0
                && fromA.downloaded() == 0
                && fromB.downloaded() == 0
                && appliedA.applied() == 0
                && appliedB.applied() == 0;
    }

    void settle() throws IOException {
        int quiet = 0;
        for (int i = 0; i < 64; i++) {
            boolean idle = step();
            if (idle && ++quiet == 2) return;
            if (!idle) quiet = 0;
        }
        fail("bounded relayed replication steps did not become quiescent");
    }

    long receipts() throws IOException {
        // A local publication advances the catalog even if no bytes reach B.
        return new PeerProgress(a)
                .summary(
                        identityB.deviceId(),
                        b.retainedStore().orElseThrow().generation().hex(),
                        a.epoch())
                .peerIndexed();
    }

    static List<String> versions(Workspace workspace, RepositoryPath path) {
        return new History(workspace)
                .list(path).stream().map(entry -> entry.version().id().value()).toList();
    }

    /** True when the store has no version of {@code path} at all, including no such path. */
    static boolean absent(Workspace workspace, RepositoryPath path) {
        try {
            return new History(workspace).list(path).isEmpty();
        } catch (io.fginc.syncr.engine.EngineException unknownPath) {
            return true;
        }
    }

    static List<String> heads(Workspace workspace, RepositoryPath path) {
        return new History(workspace)
                .list(path).stream()
                        .filter(History.Entry::head)
                        .map(entry -> entry.version().id().value())
                        .toList();
    }

    void disconnect() {
        if (sessionA != null) sessionA.close();
        if (sessionB != null) sessionB.close();
        if (endpointA != null) endpointA.close();
        if (endpointB != null) endpointB.close();
        if (splice != null) splice.close();
        sessionA = sessionB = null;
        endpointA = endpointB = null;
        splice = null;
    }

    @Override
    public void close() throws IOException {
        disconnect();
        trustA.close();
        trustB.close();
        a.close();
        b.close();
    }

    private static WorkspacePeerRepository repository(Workspace workspace) {
        return new WorkspacePeerRepository(
                workspace, workspace.retainedStore().orElseThrow().generation());
    }
}
