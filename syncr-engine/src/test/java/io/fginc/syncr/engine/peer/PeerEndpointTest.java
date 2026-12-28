package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.engine.Members;
import io.fginc.syncr.engine.PeerEpochAccess;
import io.fginc.syncr.engine.Publisher;
import io.fginc.syncr.engine.Workspace;
import io.fginc.syncr.engine.WorkspacePeerRepository;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.storage.spi.Providers;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@SuppressWarnings("try")
class PeerEndpointTest {
    @TempDir
    Path dir;

    private static InetSocketAddress loopback() {
        return new InetSocketAddress("127.0.0.1", 0);
    }

    @Test
    void closingWaitsForTheOutstandingAcceptBeforeRebinding() throws Exception {
        var waiting = new java.util.concurrent.CountDownLatch(1);
        var unwinding = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        try (var f = new PeerTestSupport(dir);
                var server = f.endpointA();
                var socket = new java.net.ServerSocket() {
                    @Override
                    public Socket accept() throws IOException {
                        waiting.countDown();
                        try {
                            return super.accept();
                        } finally {
                            unwinding.countDown();
                            try {
                                release.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    }
                }) {
            socket.bind(loopback());
            var address = server.listenBound(socket);
            assertTrue(waiting.await(5, TimeUnit.SECONDS));
            var closing = CompletableFuture.runAsync(server::close);
            try {
                assertTrue(unwinding.await(5, TimeUnit.SECONDS));
                assertThrows(
                        java.util.concurrent.TimeoutException.class, () -> closing.get(200, TimeUnit.MILLISECONDS));
            } finally {
                release.countDown();
            }
            closing.get(5, TimeUnit.SECONDS);
            try (var replacement = f.endpointA()) {
                assertEquals(address, replacement.listen(address));
            }
        }
    }

    @Test
    void mutualTlsProofAndBidirectionalControlSurviveManySequentialRequests() throws Exception {
        try (var f = new PeerTestSupport(dir);
                var server = f.endpointA();
                var client = f.endpointB()) {
            CompletableFuture<PeerSession> incoming = new CompletableFuture<>();
            server.onAccepted(incoming::complete);
            var address = server.listen(loopback());
            try (var outgoing = client.connect(
                    address, f.identityA.deviceId(), f.repoA.open().repoId())) {
                PeerSession accepted = incoming.get(10, TimeUnit.SECONDS);
                assertTrue(outgoing.authenticated());
                assertTrue(accepted.authenticated());
                assertEquals(outgoing.sessionId(), accepted.sessionId());
                var remote = CompletableFuture.runAsync(() -> {
                    try {
                        for (int i = 0; i < 50; i++) accepted.ping();
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                });
                for (int i = 0; i < 50; i++) outgoing.ping();
                remote.get(10, TimeUnit.SECONDS);
                for (int i = 0; i < 5; i++) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    outgoing.controlGet("meta", "bootstrap", f.repoA.open().bootstrapHash(), bytes);
                    assertEquals(f.repoA.open().B(), bytes.size());
                    assertEquals(f.repoA.open().bootstrapHash(), Sha256.hex(Sha256.of(bytes.toByteArray())));
                }
                f.trustA.disable(f.identityB.deviceId(), f.repoA.open().repoId());
                assertTrue(accepted.closed());
                assertThrows(IOException.class, outgoing::ping);
            }
        }
    }

    @Test
    void wrongDeviceMissingGrantAndWrongActorFailBeforeApplicationHandler() throws Exception {
        try (var f = new PeerTestSupport(dir);
                var server = f.endpointA();
                var client = f.endpointB()) {
            java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
            server.activeHandler((s, r) -> {
                calls.incrementAndGet();
                throw new AssertionError("must not reach objects");
            });
            var address = server.listen(loopback());
            assertThrows(
                    IOException.class,
                    () -> client.connect(
                            address, "01".repeat(32), f.repoA.open().repoId()));
            f.trustA.disable(f.identityB.deviceId(), f.repoA.open().repoId());
            assertThrows(
                    IOException.class,
                    () -> client.connect(
                            address, f.identityA.deviceId(), f.repoA.open().repoId()));
            f.approve();
            f.trustA.approve(
                    f.identityB.deviceId(),
                    f.repoA.open().repoId(),
                    f.rootA,
                    f.repoA.open().actorId(),
                    "ab".repeat(16));
            assertThrows(
                    IOException.class,
                    () -> client.connect(
                            address, f.identityA.deviceId(), f.repoA.open().repoId()));
            f.approve();
            assertThrows(IOException.class, () -> client.connect(address, f.identityA.deviceId(), "ab".repeat(16)));
            assertEquals(0, calls.get());
        }
    }

    @Test
    void lockedEnrollmentOnlyStagesPinnedBootstrapAndNeverAuthenticates() throws Exception {
        try (var f = new PeerTestSupport(dir)) {
            Path joinRoot = Files.createDirectories(dir.resolve("locked-root"));
            var enrollment = PeerEnrollment.create(
                    joinRoot,
                    f.repoA.open().repoId(),
                    f.repoA.open().B(),
                    1,
                    f.repoA.open().bootstrapHash());
            assertEquals(enrollment.open(), PeerEnrollment.load(joinRoot).open());
            try (var joinTrust = new PeerTrustStore(dir.resolve("locked-device"))) {
                var identity = PeerIdentity.create(dir.resolve("locked-device/identity"));
                joinTrust.approve(
                        f.identityA.deviceId(),
                        enrollment.open().repoId(),
                        joinRoot,
                        enrollment.open().actorId(),
                        f.repoA.open().actorId());
                f.trustA.approve(
                        identity.deviceId(),
                        enrollment.open().repoId(),
                        f.rootA,
                        f.repoA.open().actorId(),
                        enrollment.open().actorId());
                try (var server = f.endpointA();
                        var client = new PeerEndpoint(identity, joinTrust, List.of(enrollment))) {
                    try (var session = client.connect(
                            server.listen(loopback()),
                            f.identityA.deviceId(),
                            enrollment.open().repoId())) {
                        assertFalse(session.authenticated());
                        session.ping();
                        Path staged = enrollment.stageBootstrap(session);
                        assertEquals(enrollment.open().B(), Files.size(staged));
                        assertThrows(
                                IOException.class,
                                () -> session.request(PeerWire.message("INVENTORY", "after", "0", "through", null)));
                        assertThrows(
                                IOException.class,
                                () -> session.controlGet(
                                        "meta",
                                        "recreated",
                                        enrollment.open().bootstrapHash(),
                                        OutputStreamSink.INSTANCE));
                    }
                }
            }
        }
    }

    @Test
    void knownRetirementRejectsStillPinnedMappedActor() throws Exception {
        try (var f = new PeerTestSupport(dir)) {
            new Members(f.a).retire(List.of(f.b.actor()), "new protected test input".toCharArray());
            f.a.close();
            try (var current = Workspace.open(f.rootA, "new protected test input".toCharArray(), Providers.discover());
                    var server = new PeerEndpoint(
                            f.identityA,
                            f.trustA,
                            List.of(new WorkspacePeerRepository(
                                    current,
                                    io.fginc.syncr.crypto.Identifier.random(
                                            io.fginc.syncr.crypto.RandomSource.secure()))));
                    var client = f.endpointB()) {
                assertThrows(
                        IOException.class,
                        () -> client.connect(
                                server.listen(loopback()),
                                f.identityA.deviceId(),
                                f.repoB.open().repoId()));
            }
        }
    }

    @Test
    void higherEpochAndHashRefusalsFenceActualPublisherAcrossRestart() throws Exception {
        try (var f = new PeerTestSupport(dir)) {
            String repo = f.repoA.open().repoId(), hash = f.repoA.open().bootstrapHash();
            PeerEpochAccess.observe(f.rootA, f.a.config().repoId(), 2, "a1".repeat(32));
            assertEquals(
                    2, PeerEpochAccess.anchor(f.rootA, f.a.config().repoId()).observedFloor());
            assertEquals("FENCED", new Publisher(f.a).publish().state());
            PeerEpochAccess.observe(f.rootB, f.b.config().repoId(), 1, "b2".repeat(32));
            assertEquals(
                    PeerException.Code.ROOT_REVIEW_REQUIRED,
                    PeerEpochAccess.refusal(f.rootB).orElseThrow());
            assertEquals("FENCED", new Publisher(f.b).publish().state());
            f.b.close();
            try (var reopened =
                    Workspace.open(f.rootB, PeerTestSupport.PASSPHRASE.toCharArray(), Providers.discover())) {
                assertEquals("FENCED", new Publisher(reopened).publish().state());
            }
            assertEquals(
                    hash, PeerEpochAccess.anchor(f.rootA, f.a.config().repoId()).bootstrapHash());
            assertEquals(repo, f.repoA.open().repoId());
        }
    }

    @Test
    void rawHttpCannotReachAdministrationAndTinyHeapBudgetCanServeSmallRepository() throws Exception {
        try (var f = new PeerTestSupport(dir);
                var server = new PeerEndpoint(f.identityA, f.trustA, List.of(f.repoA), 4L * 1024 * 1024);
                var client = f.endpointB()) {
            var address = server.listen(loopback());
            try (var raw = new Socket()) {
                raw.connect(address);
                raw.setSoTimeout(3000);
                raw.getOutputStream()
                        .write("GET /api/status HTTP/1.1\r\nHost: local\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                byte[] response = raw.getInputStream().readNBytes(7);
                assertFalse(new String(response, StandardCharsets.US_ASCII).startsWith("HTTP"));
            }
            try (var session = client.connect(
                    address, f.identityA.deviceId(), f.repoA.open().repoId())) {
                assertTrue(session.authenticated());
                session.ping();
            }
        }
    }

    @Test
    void incompatibleVersionOversizedHandshakeAndWrongProofFailOnRealTls() throws Exception {
        try (var f = new PeerTestSupport(dir);
                var server = f.endpointA()) {
            var address = server.listen(loopback());
            for (int mode = 0; mode < 3; mode++) {
                try (var tcp = new Socket()) {
                    tcp.connect(address);
                    try (var tls = PeerTls.wrap(tcp, true, f.identityB, f.trustB, f.identityA.deviceId())) {
                        var input = new java.io.DataInputStream(tls.getInputStream());
                        var output = new java.io.DataOutputStream(tls.getOutputStream());
                        PeerWire.read(input, PeerWire.MAX_FRAME);
                        if (mode == 1) {
                            output.writeInt(PeerWire.MAX_FRAME + 1);
                            output.writeByte(1);
                            output.writeLong(0);
                            output.flush();
                        } else {
                            var hello = PeerWire.message(
                                    "HELLO",
                                    "deviceId",
                                    f.identityB.deviceId(),
                                    "nonce",
                                    "01".repeat(32),
                                    "minMajor",
                                    mode == 0 ? 2 : 1,
                                    "maxMajor",
                                    mode == 0 ? 2 : 1,
                                    "limits",
                                    PeerWire.Limits.defaults().json());
                            PeerWire.write(
                                    output, new PeerWire.Frame(1, 0, PeerWire.encode(hello)), PeerWire.MAX_FRAME);
                            if (mode == 2) {
                                PeerWire.write(
                                        output,
                                        new PeerWire.Frame(
                                                1,
                                                0,
                                                PeerWire.encode(f.repoB.open().json())),
                                        PeerWire.MAX_FRAME);
                                assertEquals(
                                        "OPEN",
                                        PeerWire.string(
                                                PeerWire.decode(PeerWire.read(input, PeerWire.MAX_FRAME)
                                                        .payload()),
                                                "op"));
                                assertEquals(
                                        "AUTH",
                                        PeerWire.string(
                                                PeerWire.decode(PeerWire.read(input, PeerWire.MAX_FRAME)
                                                        .payload()),
                                                "op"));
                                PeerWire.write(
                                        output,
                                        new PeerWire.Frame(
                                                1,
                                                0,
                                                PeerWire.encode(PeerWire.message("AUTH", "mac", "00".repeat(32)))),
                                        PeerWire.MAX_FRAME);
                            }
                        }
                        var error = PeerWire.decode(
                                PeerWire.read(input, PeerWire.MAX_FRAME).payload());
                        assertEquals("ERROR", PeerWire.string(error, "op"));
                        assertEquals(
                                mode == 0 ? "UNSUPPORTED_VERSION" : mode == 1 ? "INVALID_OBJECT" : "NOT_AUTHORIZED",
                                PeerWire.string(error, "code"));
                    }
                }
            }
        }
    }

    @Test
    void lockedDescriptorDisagreementAndConcurrentEpochFloorRemainDurable() throws Exception {
        Path root = Files.createDirectories(dir.resolve("join"));
        String repo = "11".repeat(16), hash = "22".repeat(32);
        var enrollment = PeerEnrollment.create(root, repo, 262144, 1, hash);
        var peer = new PeerRepository.Open(
                repo,
                io.fginc.syncr.crypto.ObjectEnvelope.FORMAT_MAJOR,
                262144,
                1,
                "33".repeat(32),
                "44".repeat(16),
                "55".repeat(16),
                false);
        assertThrows(PeerException.class, () -> enrollment.observe(peer));
        assertEquals(
                PeerException.Code.ROOT_REVIEW_REQUIRED,
                PeerEnrollment.load(root).refusal());
        var id = new io.fginc.syncr.crypto.Identifier(java.util.HexFormat.of().parseHex(repo));
        var tasks = new java.util.ArrayList<CompletableFuture<Void>>();
        for (int epoch = 2; epoch <= 20; epoch++) {
            int observed = epoch;
            tasks.add(CompletableFuture.runAsync(() -> {
                try {
                    PeerEpochAccess.observe(root, id, observed, hash);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }));
        }
        CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
        assertEquals(20, PeerEpochAccess.anchor(root, id).observedFloor());
        assertEquals(
                PeerException.Code.ROOT_REVIEW_REQUIRED,
                PeerEnrollment.load(root).refusal());
    }

    @Test
    void endpointRefusesDeviceSecretsInsideWatchedRoot() throws Exception {
        try (var f = new PeerTestSupport(dir)) {
            var unsafe = PeerIdentity.create(f.rootA.resolve("device-private-key"));
            assertThrows(IOException.class, () -> new PeerEndpoint(unsafe, f.trustA, List.of(f.repoA)));
        }
    }

    @Test
    void impossibleObjectBudgetIsRejectedAtConfigurationBeforeControlReads() throws Exception {
        try (var f = new PeerTestSupport(dir)) {
            PeerRepository huge = new PeerRepository() {
                public Path root() {
                    return f.rootA;
                }

                public Open open() throws IOException {
                    Open normal = f.repoA.open();
                    return new Open(
                            normal.repoId(),
                            normal.formatMajor(),
                            67108864,
                            normal.epoch(),
                            normal.bootstrapHash(),
                            normal.actorId(),
                            normal.storeGeneration(),
                            false);
                }

                public byte[] authKey() {
                    throw new AssertionError("must reject before proof allocation");
                }

                public void observe(Open peer) {
                    throw new AssertionError();
                }

                public PeerException.Code refusal() {
                    return null;
                }

                public java.util.Set<String> retiredActors() {
                    return java.util.Set.of();
                }

                public Control control(String namespace, String name) {
                    throw new AssertionError("must reject before object allocation");
                }

                public AutoCloseable onChange(Runnable callback) {
                    return () -> {};
                }
            };
            IOException failure = assertThrows(
                    IOException.class, () -> new PeerEndpoint(f.identityA, f.trustA, List.of(huge), 4L * 1024 * 1024));
            assertTrue(failure.getMessage().contains("budget"));
        }
    }

    @Test
    void olderNonretiredPeerCanFetchUnknownHashMembershipWithoutAuthenticatingOrAcceptingEpoch() throws Exception {
        try (var f = new PeerTestSupport(dir)) {
            var third = io.fginc.syncr.crypto.Identifier.random(io.fginc.syncr.crypto.RandomSource.secure());
            new Members(f.a).retire(List.of(third), "rotated current input".toCharArray());
            f.a.close();
            try (var current = Workspace.open(f.rootA, "rotated current input".toCharArray(), Providers.discover());
                    var server = new PeerEndpoint(
                            f.identityA, f.trustA, List.of(new WorkspacePeerRepository(current, third)));
                    var client = f.endpointB()) {
                try (var session = client.connect(
                        server.listen(loopback()),
                        f.identityA.deviceId(),
                        f.repoB.open().repoId())) {
                    assertFalse(session.authenticated());
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    var receipt = session.controlGet("membership", "0000000002", bytes);
                    assertEquals(session.peerOpen().B(), bytes.size());
                    assertEquals(receipt.hash(), Sha256.hex(Sha256.of(bytes.toByteArray())));
                    var anchor = PeerEpochAccess.anchor(f.rootB, f.b.config().repoId());
                    assertEquals(1, anchor.acceptedEpoch());
                    assertEquals(2, anchor.observedFloor());
                    assertEquals("FENCED", new Publisher(f.b).publish().state());
                }
            }
        }
    }

    @Test
    void approvingAliasAndRebindingPreservesCanonicalGrantAcrossRestart() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "symbolic link fixture requires POSIX");
        Path rootA, rootB, configA, configB;
        String deviceA, generationA, generationB;
        try (var f = new PeerTestSupport(dir)) {
            Path alias = dir.resolve("root-a-alias");
            Files.createSymbolicLink(alias, f.rootA);
            String repo = f.repoA.open().repoId(),
                    local = f.repoA.open().actorId(),
                    remote = f.repoB.open().actorId();
            f.trustA.rebindLocalActor(repo, alias, local);
            f.trustA.approve(f.identityB.deviceId(), repo, alias, local, remote);
            assertEquals(
                    f.rootA.toRealPath(),
                    f.trustA.require(f.identityB.deviceId(), repo).root());
            rootA = f.rootA.toRealPath();
            rootB = f.rootB.toRealPath();
            configA = f.configA;
            configB = f.configB;
            deviceA = f.identityA.deviceId();
            generationA = f.repoA.open().storeGeneration();
            generationB = f.repoB.open().storeGeneration();
        }
        var hex = java.util.HexFormat.of();
        try (var a = Workspace.open(rootA, PeerTestSupport.PASSPHRASE.toCharArray(), Providers.discover());
                var b = Workspace.open(rootB, PeerTestSupport.PASSPHRASE.toCharArray(), Providers.discover());
                var trustA = new PeerTrustStore(configA);
                var trustB = new PeerTrustStore(configB);
                var server = new PeerEndpoint(
                        PeerIdentity.load(configA.resolve("identity")),
                        trustA,
                        List.of(new WorkspacePeerRepository(
                                a, new io.fginc.syncr.crypto.Identifier(hex.parseHex(generationA)))));
                var client = new PeerEndpoint(
                        PeerIdentity.load(configB.resolve("identity")),
                        trustB,
                        List.of(new WorkspacePeerRepository(
                                b, new io.fginc.syncr.crypto.Identifier(hex.parseHex(generationB)))))) {
            String repo = PeerTestSupport.hex(a.config().repoId());
            try (var session = client.connect(server.listen(loopback()), deviceA, repo)) {
                assertTrue(session.authenticated());
                session.ping();
            }
        }
    }

    private static final class OutputStreamSink extends java.io.OutputStream {
        static final OutputStreamSink INSTANCE = new OutputStreamSink();

        @Override
        public void write(int b) {}
    }
}
