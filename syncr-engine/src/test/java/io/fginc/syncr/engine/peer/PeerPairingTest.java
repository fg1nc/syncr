package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The pairing channel is the one place that meets a device nobody has approved. What matters is
 * not that it works but that it can do nothing else: the fingerprint it reports is one the caller
 * proved it holds, and no repository is reachable through it.
 */
class PeerPairingTest {

    private static PeerIdentity identity(Path dir, String name) throws Exception {
        return PeerIdentity.create(dir.resolve(name).resolve("identity"));
    }

    private static final String REPO = "0123456789abcdef0123456789abcdef";
    private static final String ACTOR = "fedcba9876543210fedcba9876543210";

    @Test
    void anUnknownDeviceCanIntroduceItselfAndIsReportedByItsRealFingerprint(@TempDir Path dir) throws Exception {
        PeerIdentity host = identity(dir, "host");
        PeerIdentity joiner = identity(dir, "joiner");
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.loopback())) {
            CompletableFuture<Optional<PeerPairing.Introduction>> accepted = CompletableFuture.supplyAsync(() -> {
                try {
                    return PeerPairing.accept(listener, host, Duration.ofSeconds(20));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            PeerPairing.introduce(address(listener), joiner, host.deviceId(), REPO, ACTOR);
            PeerPairing.Introduction introduction =
                    accepted.get(20, TimeUnit.SECONDS).orElseThrow();
            // The fingerprint comes from the certificate, never from anything the caller said.
            assertEquals(joiner.deviceId(), introduction.deviceId());
            assertEquals(REPO, introduction.repoId());
            assertEquals(ACTOR, introduction.actor());
        }
    }

    /**
     * Advertising an offer removes the assumption that only the intended device knows where to
     * introduce itself, so the first arrival must not consume the window. The runtime accepts on
     * the same socket until the window expires or an approval closes it; both devices then wait
     * with their own fingerprints, and the owner decides which one was theirs.
     */
    @Test
    void oneWindowRecordsEveryDeviceThatIntroducesItself(@TempDir Path dir) throws Exception {
        PeerIdentity host = identity(dir, "host");
        PeerIdentity first = identity(dir, "first");
        PeerIdentity second = identity(dir, "second");
        try (ServerSocket listener = new ServerSocket(0, 4, InetAddress.loopback())) {
            CompletableFuture<Optional<PeerPairing.Introduction>> one = CompletableFuture.supplyAsync(() -> {
                try {
                    return PeerPairing.accept(listener, host, Duration.ofSeconds(20));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            PeerPairing.introduce(address(listener), first, host.deviceId(), REPO, ACTOR);
            PeerPairing.Introduction earlier = one.get(20, TimeUnit.SECONDS).orElseThrow();

            CompletableFuture<Optional<PeerPairing.Introduction>> two = CompletableFuture.supplyAsync(() -> {
                try {
                    return PeerPairing.accept(listener, host, Duration.ofSeconds(20));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            PeerPairing.introduce(address(listener), second, host.deviceId(), REPO, ACTOR);
            PeerPairing.Introduction later = two.get(20, TimeUnit.SECONDS).orElseThrow();

            assertEquals(first.deviceId(), earlier.deviceId());
            assertEquals(second.deviceId(), later.deviceId());
            assertFalse(earlier.deviceId().equals(later.deviceId()));
        }
    }

    @Test
    void theJoinerRefusesAHostThatIsNotTheOneItsInviteNamed(@TempDir Path dir) throws Exception {
        PeerIdentity host = identity(dir, "host");
        PeerIdentity joiner = identity(dir, "joiner");
        PeerIdentity impostor = identity(dir, "impostor");
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.loopback())) {
            CompletableFuture.runAsync(() -> {
                try {
                    PeerPairing.accept(listener, host, Duration.ofSeconds(10));
                } catch (IOException ignored) {
                    // the joiner is expected to walk away
                }
            });
            // The invite names a different device, so the address alone must not be enough.
            assertThrows(
                    IOException.class,
                    () -> PeerPairing.introduce(address(listener), joiner, impostor.deviceId(), REPO, ACTOR));
        }
    }

    @Test
    void aClosedWindowIntroducesNobody(@TempDir Path dir) throws Exception {
        PeerIdentity host = identity(dir, "host");
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.loopback())) {
            long start = System.nanoTime();
            Optional<PeerPairing.Introduction> none = PeerPairing.accept(listener, host, Duration.ofMillis(300));
            assertTrue(none.isEmpty());
            assertTrue(System.nanoTime() - start >= Duration.ofMillis(250).toNanos(), "it waited for its window");
        }
    }

    @Test
    void aPeerSessionCannotArriveOnThePairingChannel(@TempDir Path dir) throws Exception {
        PeerIdentity host = identity(dir, "host");
        PeerIdentity joiner = identity(dir, "joiner");
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.loopback());
                PeerTrustStore trust = new PeerTrustStore(dir.resolve("trust"))) {
            CompletableFuture<Optional<PeerPairing.Introduction>> accepted = CompletableFuture.supplyAsync(() -> {
                try {
                    return PeerPairing.accept(listener, host, Duration.ofMillis(1500));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            // The two protocols are named differently on purpose, so this never negotiates.
            try (java.net.Socket transport = new java.net.Socket()) {
                transport.connect(address(listener), 5000);
                assertThrows(IOException.class, () -> PeerTls.wrap(transport, true, joiner, trust, host.deviceId()));
            }
            assertTrue(accepted.get(10, TimeUnit.SECONDS).isEmpty(), "no introduction was recorded");
        }
    }

    @Test
    void oneRefusedCallerDoesNotEndTheWindowForTheRealOne(@TempDir Path dir) throws Exception {
        PeerIdentity host = identity(dir, "host");
        PeerIdentity joiner = identity(dir, "joiner");
        try (ServerSocket listener = new ServerSocket(0, 4, InetAddress.loopback())) {
            CompletableFuture<Optional<PeerPairing.Introduction>> accepted = CompletableFuture.supplyAsync(() -> {
                try {
                    return PeerPairing.accept(listener, host, Duration.ofSeconds(20));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            // Something that is not a pairing client at all.
            try (java.net.Socket noise = new java.net.Socket()) {
                noise.connect(address(listener), 5000);
                noise.getOutputStream().write("hello?\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                noise.getOutputStream().flush();
            } catch (IOException ignored) {
                // expected to be dropped
            }
            PeerPairing.introduce(address(listener), joiner, host.deviceId(), REPO, ACTOR);
            assertEquals(
                    joiner.deviceId(),
                    accepted.get(20, TimeUnit.SECONDS).orElseThrow().deviceId());
        }
    }

    @Test
    void anIntroductionCarriesNothingBeyondTheThreeValuesItIsFor() {
        // Malformed claims are refused at construction rather than stored and shown to an owner.
        assertThrows(RuntimeException.class, () -> new PeerPairing.Introduction("short", REPO, ACTOR));
        assertThrows(RuntimeException.class, () -> new PeerPairing.Introduction("11".repeat(32), "not-a-repo", ACTOR));
        assertThrows(RuntimeException.class, () -> new PeerPairing.Introduction("11".repeat(32), REPO, "not-an-actor"));
        PeerPairing.Introduction ok = new PeerPairing.Introduction("11".repeat(32), REPO, ACTOR);
        assertFalse(ok.toString().isBlank());
    }

    private static InetSocketAddress address(ServerSocket listener) {
        return new InetSocketAddress(InetAddress.loopback(), listener.getLocalPort());
    }

    /** Keeps every test on loopback; a pairing window must never be opened to a real network here. */
    private static final class InetAddress {
        static java.net.InetAddress loopback() {
            return java.net.InetAddress.getLoopbackAddress();
        }
    }
}
