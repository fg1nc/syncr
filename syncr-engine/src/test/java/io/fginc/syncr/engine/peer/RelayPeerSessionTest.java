package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The adapter through a relay (RELAY-01, RELAY-05).
 *
 * <p>Neither client opens an inbound peer listener for the relayed session: both dial the relay
 * outbound and the ordinary pinned peer handshake runs inside the tunnel.
 */
@SuppressWarnings("try")
class RelayPeerSessionTest {
    @TempDir
    Path dir;

    @Test
    void bothDevicesDialOutboundAndStillCompleteTheAuthenticatedPeerHandshake() throws Exception {
        try (var f = new PeerTestSupport(dir);
                var operator = new RelayDaemon(dir.resolve("operator"));
                var endpointA = f.endpointA();
                var endpointB = f.endpointB()) {
            String repoId = f.repoA.open().repoId();
            List<RelayEvent> events = Collections.synchronizedList(new ArrayList<>());
            var routes = operator.pair(f.identityA, f.identityB, repoId, events::add);
            try (RelayRoute routeA = routes.first();
                    RelayRoute routeB = routes.second()) {
                assertEquals(f.identityB.deviceId(), routeA.peerDeviceId());
                assertEquals(f.identityA.deviceId(), routeB.peerDeviceId());
                assertEquals(routeA.routeGeneration(), routeB.routeGeneration());
                assertNotEquals(routeA.initiator(), routeB.initiator(), "exactly one side drives the handshake");

                CompletableFuture<PeerSession> a = CompletableFuture.supplyAsync(() -> connect(endpointA, routeA));
                try (PeerSession sessionB = endpointB.connect(routeB);
                        PeerSession sessionA = a.get(30, TimeUnit.SECONDS)) {
                    assertTrue(sessionA.authenticated());
                    assertTrue(sessionB.authenticated());
                    assertEquals(sessionA.sessionId(), sessionB.sessionId());
                    assertEquals(f.identityB.deviceId(), sessionA.peerDeviceId());
                    assertEquals(f.identityA.deviceId(), sessionB.peerDeviceId());
                    assertEquals(repoId, sessionA.peerOpen().repoId());
                    for (int i = 0; i < 20; i++) {
                        sessionA.ping();
                        sessionB.ping();
                    }
                }
            }
            assertEquals(
                    List.of(RelayEvent.Phase.READY, RelayEvent.Phase.READY),
                    events.stream()
                            .map(RelayEvent::phase)
                            .filter(phase -> phase == RelayEvent.Phase.READY)
                            .toList());
            // A closed route is transport state: the events report it, nothing else changes.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (events.stream()
                                    .filter(e -> e.phase() == RelayEvent.Phase.CLOSED)
                                    .count()
                            < 2
                    && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(
                    2,
                    events.stream()
                            .filter(e -> e.phase() == RelayEvent.Phase.CLOSED)
                            .count());
        }
    }

    @Test
    void idleDeadlineClosesTheTcpConnectionUnderBothTlsLayers() throws Exception {
        try (var f = new PeerTestSupport(dir);
                var operator = new RelayDaemon(dir.resolve("operator"));
                var endpointA = f.endpointA();
                var endpointB = f.endpointB()) {
            var routes = operator.pair(f.identityA, f.identityB, f.repoA.open().repoId(), event -> {});
            var first = CompletableFuture.supplyAsync(() -> connect(endpointA, routes.first()));
            try (PeerSession sessionB = endpointB.connect(routes.second());
                    PeerSession sessionA = first.get(30, TimeUnit.SECONDS)) {
                sessionA.ping();
                assertFalse(routes.first().tcp().isClosed());
                sessionA.checkTimeouts(System.nanoTime() + TimeUnit.SECONDS.toNanos(95));
                assertTrue(routes.first().tcp().isClosed());
                closes(sessionA);
                closes(sessionB);
            }
        }
    }

    @Test
    void nothingIsWrittenBeforeReadyAndTheFirstTunnelByteIsThePeerHandshake() throws Exception {
        try (var f = new PeerTestSupport(dir);
                var endpointA = f.endpointA()) {
            RelayFixture fixture = new RelayFixture(dir.resolve("operator"));
            String repoId = f.repoA.open().repoId();
            // The lowest possible device identifier makes this side the initiator, so it speaks first.
            String peerDeviceId = "00".repeat(32);
            RelayCredential credential = fixture.credential(repoId, f.identityA.deviceId(), peerDeviceId);
            CompletableFuture<byte[]> firstBytes = new CompletableFuture<>();
            try (RelayStub stub = new RelayStub(fixture.relayTls, channel -> {
                channel.read();
                channel.registered();
                assertEquals("BIND", channel.read().get("op"));
                assertTrue(channel.quiet(500), "a client must not send tunnel bytes before READY");
                channel.ready(peerDeviceId);
                firstBytes.complete(channel.tunnel(3));
            })) {
                RelayConfiguration.Entry entry = fixture.entry(repoId, stub.address(), "a.credential");
                RelayRoute route = new RelayTransport(f.identityA).open(entry, credential);
                assertTrue(route.initiator());
                CompletableFuture<PeerSession> attempt = CompletableFuture.supplyAsync(() -> connect(endpointA, route));
                byte[] head = firstBytes.get(20, TimeUnit.SECONDS);
                // TLS 1.3 handshake record: the peer TLS bytes of P2P.md, unchanged.
                assertEquals(0x16, head[0] & 0xff);
                assertEquals(0x03, head[1] & 0xff);
                stub.close();
                assertThrows(java.util.concurrent.ExecutionException.class, () -> attempt.get(20, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void oneAlteredTunnelByteFailsTheInnerPeerAuthentication() throws Exception {
        try (var f = new PeerTestSupport(dir);
                var operator = new RelayDaemon(dir.resolve("operator"));
                var endpointA = f.endpointA();
                var endpointB = f.endpointB()) {
            String repoId = f.repoA.open().repoId();
            CompletableFuture<PeerSession> accepted = new CompletableFuture<>();
            endpointB.onAccepted(accepted::complete);
            // The listener is the far side of a hostile middlebox standing in for a byte-changing
            // relay; the relayed client still never opens an inbound port.
            InetSocketAddress direct = endpointB.listen(new InetSocketAddress("127.0.0.1", 0));
            var routes = operator.pair(f.identityA, f.identityB, repoId, event -> {});
            try (RelayRoute routeA = routes.first();
                    RelayRoute routeB = routes.second();
                    Socket tampered = new Socket()) {
                tampered.connect(direct, 10_000);
                Socket tunnel = routeB.attach();
                CompletableFuture<Void> forward = CompletableFuture.runAsync(() -> splice(tunnel, tampered, true));
                CompletableFuture<Void> back = CompletableFuture.runAsync(() -> splice(tampered, tunnel, false));

                assertThrows(IOException.class, () -> endpointA.connect(routeA));
                assertFalse(accepted.isDone(), "a mutated tunnel must not produce an authenticated session");
                tunnel.close();
                forward.handle((ignored, error) -> null).get(10, TimeUnit.SECONDS);
                back.handle((ignored, error) -> null).get(10, TimeUnit.SECONDS);
            }
        }
    }

    /**
     * The device with the greater id initiates over the relay. When it also dials directly, both
     * connection orders start with the same id and only their random nonces differ, so several
     * rounds are needed to show that the nonce does not decide which route wins.
     */
    @Test
    void aDirectSessionAlwaysReplacesARelayedOneAndIsNeverReplacedByIt() throws Exception {
        try (var f = new PeerTestSupport(dir);
                var operator = new RelayDaemon(dir.resolve("operator"));
                var endpointA = f.endpointA();
                var endpointB = f.endpointB()) {
            String repoId = f.repoA.open().repoId();
            boolean greaterA = f.identityA.deviceId().compareTo(f.identityB.deviceId()) > 0;
            PeerEndpoint dialer = greaterA ? endpointA : endpointB;
            PeerEndpoint listener = greaterA ? endpointB : endpointA;
            String listenerId = (greaterA ? f.identityB : f.identityA).deviceId();
            InetSocketAddress address = listener.listen(new InetSocketAddress("127.0.0.1", 0));
            for (int round = 0; round < 8; round++) {
                operator.awaitQuiet();
                var routes = operator.pair(f.identityA, f.identityB, repoId, event -> {});
                CompletableFuture<PeerSession> a =
                        CompletableFuture.supplyAsync(() -> connect(endpointA, routes.first()));
                PeerSession relayedB = endpointB.connect(routes.second());
                PeerSession relayedA = a.get(30, TimeUnit.SECONDS);

                PeerSession direct = dialer.connect(address, listenerId, repoId);
                direct.ping();
                closes(relayedA);
                closes(relayedB);

                operator.awaitQuiet();
                var late = operator.pair(f.identityA, f.identityB, repoId, event -> {});
                CompletableFuture<PeerSession> lateA =
                        CompletableFuture.supplyAsync(() -> connect(endpointA, late.first()));
                assertThrows(IOException.class, () -> {
                    // One side may finish its handshake just before the other refuses the route.
                    PeerSession lateB = endpointB.connect(late.second());
                    closes(lateB);
                    throw new IOException("closed by the peer");
                });
                try {
                    closes(lateA.get(30, TimeUnit.SECONDS));
                } catch (java.util.concurrent.ExecutionException refused) {
                    assertInstanceOf(java.io.UncheckedIOException.class, refused.getCause());
                }
                direct.ping();
                direct.close();
            }
        }
    }

    private static void closes(PeerSession session) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!session.closed() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(session.closed(), "the session ended");
    }

    private static PeerSession connect(PeerEndpoint endpoint, RelayRoute route) {
        try {
            return endpoint.connect(route);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** Copies bytes, changing the first one in the flagged direction. */
    private static void splice(Socket from, Socket to, boolean tamper) {
        try (InputStream in = from.getInputStream();
                OutputStream out = to.getOutputStream()) {
            byte[] buffer = new byte[4096];
            boolean first = tamper;
            int count;
            while ((count = in.read(buffer)) >= 0) {
                if (first && count > 0) {
                    buffer[0] ^= 0x01;
                    first = false;
                }
                out.write(buffer, 0, count);
                out.flush();
            }
        } catch (IOException ignored) {
            // The route closes as soon as the inner check fails; that is the expected end.
        }
    }
}
