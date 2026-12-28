package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.peer.PeerIdentity;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises the daemon's persisted peer runtime and control-channel status boundary.
 *
 * <p>Retained P2P history is refused on platforms without POSIX durability (P2P-LOCAL-STORAGE.md),
 * so only the case that keeps history is limited to the macOS/Linux profile. The control channel
 * itself is supported everywhere and is exercised on every platform.
 */
class PeerDaemonIntegrationTest {
    /** Unix-domain socket paths are length-limited, so the tree lives under the shortest writable temp base. */
    private final Path dir = shortTempDirectory();

    /**
     * {@code sun_path} holds 104 bytes on macOS and 108 on Linux and Windows. A deep checkout or a
     * build-scoped temp directory can exceed that before the daemon ever starts, which is an
     * environment limit rather than a defect, so the control channel is not exercised there.
     */
    @BeforeEach
    void socketPathFits() {
        Path socket = dir.resolve("config").resolve(Daemon.SOCKET);
        Assumptions.assumeTrue(
                socket.toString().getBytes(StandardCharsets.UTF_8).length < 104,
                () -> "unix-domain socket path too long for this platform: " + socket);
    }

    @AfterEach
    void cleanUp() throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        }
    }

    @Test
    void startsPeerRuntimeAndExposesOfflineDeliveryDimensions() throws Exception {
        // Retained peer storage forces directories, which RetainedFiles only accepts on POSIX
        // filesystems; the sibling peer suites gate on the same view.
        Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "retained peer storage requires POSIX file attribute views");
        Path root = Files.createDirectories(dir.resolve("root")).toRealPath();
        Path config = dir.resolve("config");
        Path passphrase =
                Files.writeString(dir.resolve("passphrase"), "peer daemon test passphrase\n", StandardCharsets.UTF_8);
        String repoId;
        try (Workspace workspace =
                Workspace.initPeer(root, "peer daemon test passphrase".toCharArray(), new WireSize(WireSize.MIN))) {
            repoId = workspace.config().repoId().hex();
        }

        PeerIdentity identity = PeerIdentity.create(PeerConfiguration.identityFile(config));
        String peerDevice = "11".repeat(32);
        String peerActor = "22".repeat(16);
        try (var trust = new io.fginc.syncr.engine.peer.PeerTrustStore(PeerConfiguration.trustDirectory(config))) {
            trust.approve(peerDevice, repoId, root, openActor(root, passphrase), peerActor);
        }
        new PeerConfiguration(
                        new PeerConfiguration.Listener("127.0.0.1", 0),
                        java.util.List.of(
                                new PeerConfiguration.Entry(root, peerDevice, repoId, peerActor, "", 0, true)))
                .save(config);

        Roots roots = Roots.load(config);
        roots.put(new Roots.Entry(root, Optional.of(passphrase), Optional.empty()));
        roots.save();

        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            // start() answers before the roots are open, so wait for the thing being asserted.
            assertTrue(daemon.awaitRootsOpen(java.time.Duration.ofSeconds(30)), "roots opened");
            assertTrue(daemon.peerRuntime().isPresent());
            Daemon.Client client = Daemon.connect(config).orElseThrow();

            var status = client.call("peer-status");
            assertTrue(status.stream().anyMatch(line -> line.contains("waiting-for-peer")), status.toString());
            assertTrue(status.stream().anyMatch(line -> line.contains("local recorded: 0")), status.toString());

            var json = client.call("peer-status-json");
            assertTrue(json.get(1).contains("\"configured\":true"), json.toString());
            assertTrue(json.get(1).contains("\"localRecorded\":0"), json.toString());

            var runtime = daemon.peerRuntime().orElseThrow();
            Path storage = Files.createDirectories(dir.resolve("storage")).toRealPath();
            Corpus.init(storage, dir.resolve("store")).close();
            Path secret = Files.writeString(dir.resolve("storage-pass"), Corpus.PASSPHRASE);
            daemon.addRoot(new Roots.Entry(storage, Optional.of(secret), Optional.empty()));
            assertSame(runtime, daemon.peerRuntime().orElseThrow());
            assertTrue(daemon.removeRoot(storage));
            assertSame(runtime, daemon.peerRuntime().orElseThrow());

            var sync = client.call("peer-sync " + root);
            assertTrue(sync.stream().anyMatch(line -> line.contains("peer is offline")), sync.toString());
        }
        assertTrue(!PeerIdentity.load(PeerConfiguration.identityFile(config))
                .deviceId()
                .isBlank());
        assertTrue(identity.deviceId()
                .equals(PeerIdentity.load(PeerConfiguration.identityFile(config))
                        .deviceId()));
    }

    /**
     * The whole of tonight's flow on one host: a folder is offered, a second device asks who is
     * here, and what comes back is the invite it would otherwise have been given by hand. The
     * browsing side is a plain discovery client because that is exactly what the other daemon is.
     */
    @Test
    void anOfferedFolderIsFoundByAnotherDeviceAsAnInviteItCanJoinWith() throws Exception {
        Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "retained peer storage requires POSIX file attribute views");
        Path root = Files.createDirectories(dir.resolve("offered")).toRealPath();
        Path config = dir.resolve("config");
        Path passphrase = Files.writeString(
                dir.resolve("passphrase"), "peer discovery test passphrase\n", StandardCharsets.UTF_8);
        try (Workspace workspace =
                Workspace.initPeer(root, "peer discovery test passphrase".toCharArray(), new WireSize(WireSize.MIN))) {
            assertTrue(!workspace.config().repoId().hex().isBlank());
        }
        PeerIdentity.create(PeerConfiguration.identityFile(config));

        int discoveryPort = freeUdpPort();
        int listenPort = freeTcpPort();
        new PeerConfiguration(
                        new PeerConfiguration.Listener("127.0.0.1", listenPort),
                        java.util.List.of(),
                        new PeerConfiguration.Discovering(
                                false, discoveryPort, "239.255.42.44", "ff02::42:44", "mini", false, List.of()))
                .save(config);

        Roots roots = Roots.load(config);
        roots.put(new Roots.Entry(root, Optional.of(passphrase), Optional.empty()));
        roots.save();

        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(java.time.Duration.ofSeconds(30)), "roots opened");
            Daemon.Client client = Daemon.connect(config).orElseThrow();

            // Off by default, and an offer says how to turn it on rather than failing obscurely.
            assertTrue(client.call("peer-status").contains("discovery: off"));
            EngineException refused = org.junit.jupiter.api.Assertions.assertThrows(
                    EngineException.class, () -> client.call("peer-offer 60\tNotes\t\t" + root));
            assertTrue(refused.getMessage().contains("peer discover on"), refused.getMessage());

            var runtime = daemon.peerRuntime().orElseThrow();
            assertTrue(client.call("peer-discover on").stream().anyMatch(l -> l.contains("answering")));
            assertSame(runtime, daemon.peerRuntime().orElseThrow(), "turning on discovery keeps the TCP listener");
            assertTrue(runtime.configuration().discovery().enabled());
            assertTrue(
                    Files.readString(PeerConfiguration.file(config)).contains("discover.mode=true"),
                    "answering has to survive a restart");
            assertTrue(client.call("peer-offers").contains("nothing is offered"));

            var offered = client.call("peer-offer 60\tNotes\t\t" + root);
            assertTrue(offered.stream().anyMatch(l -> l.contains("offering Notes")), offered.toString());
            assertTrue(client.call("peer-offers").stream().anyMatch(l -> l.contains("Notes")), "the offer is listed");

            // Different groups on the two sides: only the unicast probe arrives, so the address
            // under test is the one the route to this asker chose and not a race between two.
            var settings = new io.fginc.syncr.engine.peer.Discovery.Settings(
                    discoveryPort, "239.255.42.43", "ff02::42:43", "book", false, List.of("127.0.0.1"));
            try (var asking = new io.fginc.syncr.engine.peer.Discovery(settings, "cd".repeat(32), 4243)) {
                var found = asking.browse(java.time.Duration.ofSeconds(3));
                assertEquals(1, found.size(), found.toString());
                assertEquals("mini", found.getFirst().label());
                assertEquals(listenPort, found.getFirst().endpoint().getPort());
                assertEquals(1, found.getFirst().offers().size(), found.toString());
                // Arming an offer opens the window, and the announcement says where it is: without
                // that, the joining device would be reading a port number off the other screen.
                assertTrue(found.getFirst().pairing().isPresent(), found.toString());
                assertTrue(found.getFirst().pairing().orElseThrow().getPort() > 0);
                assertEquals("Notes", found.getFirst().offers().getFirst().label());
                // The invite is sealed under the repository's passphrase; the label is not.
                char[] secret = Files.readString(passphrase, StandardCharsets.UTF_8)
                        .strip()
                        .toCharArray();
                assertTrue(
                        io.fginc.syncr.engine.peer.Discovery.open(
                                        found.getFirst(),
                                        found.getFirst().offers().getFirst(),
                                        "wrong".toCharArray())
                                .isEmpty(),
                        "a stranger on the network opens nothing");
                String invite = io.fginc.syncr.engine.peer.Discovery.open(
                                found.getFirst(), found.getFirst().offers().getFirst(), secret)
                        .orElseThrow();
                assertTrue(invite.startsWith("syncrp1:"), invite);
                // The address is the one that reaches this asker, not the wildcard it listens on.
                assertEquals(
                        "127.0.0.1:" + listenPort,
                        io.fginc.syncr.engine.PeerInvite.decode(invite).address());
            }

            assertTrue(client.call("peer-revoke " + root).getFirst().contains("no longer offering"));
            assertTrue(client.call("peer-offers").contains("nothing is offered"));
            client.call("peer-offer 60\tNotes\t\t" + root);
            assertTrue(runtime.pairingOpen());
            assertTrue(client.call("peer-discover off").contains("discovery is off"));
            assertSame(runtime, daemon.peerRuntime().orElseThrow(), "turning off discovery keeps the TCP listener");
            assertFalse(runtime.configuration().discovery().enabled());
            assertFalse(PeerConfiguration.load(config).discovery().enabled());
            assertFalse(runtime.pairingOpen(), "turning off discovery withdraws the offer and closes its window");
            assertTrue(client.call("peer-status").contains("discovery: off"));
        }
    }

    private static int freeUdpPort() throws IOException {
        try (java.net.DatagramSocket probe = new java.net.DatagramSocket(0)) {
            return probe.getLocalPort();
        }
    }

    private static int freeTcpPort() throws IOException {
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    /**
     * The relay verbs on a daemon that stays up. The credential is signed by the code the
     * operator's issuer actually runs, so what the control channel accepts here is what a relay
     * would hand somebody, and the assertions are about the running daemon rather than the file:
     * the runtime is a new one afterwards, which is what makes the route real without a restart.
     */
    @Test
    void relayCredentialsAreImportedAndSwitchedWhileTheDaemonRuns() throws Exception {
        Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "retained peer storage requires POSIX file attribute views");
        Path root = Files.createDirectories(dir.resolve("root")).toRealPath();
        Path config = dir.resolve("config");
        Path passphrase =
                Files.writeString(dir.resolve("passphrase"), "relay daemon test passphrase\n", StandardCharsets.UTF_8);
        String repoId;
        try (Workspace workspace =
                Workspace.initPeer(root, "relay daemon test passphrase".toCharArray(), new WireSize(WireSize.MIN))) {
            repoId = workspace.config().repoId().hex();
        }
        PeerIdentity identity = PeerIdentity.create(PeerConfiguration.identityFile(config));
        String peerDevice = "11".repeat(32);
        String peerActor = "22".repeat(16);
        try (var trust = new io.fginc.syncr.engine.peer.PeerTrustStore(PeerConfiguration.trustDirectory(config))) {
            trust.approve(peerDevice, repoId, root, openActor(root, passphrase), peerActor);
        }
        new PeerConfiguration(
                        new PeerConfiguration.Listener("127.0.0.1", 0),
                        List.of(new PeerConfiguration.Entry(root, peerDevice, repoId, peerActor, "", 0, true)))
                .save(config);
        Roots roots = Roots.load(config);
        roots.put(new Roots.Entry(root, Optional.of(passphrase), Optional.empty()));
        roots.save();

        var operator = new io.fginc.syncr.engine.peer.RelayFixture(dir.resolve("operator"));
        Path credentialFile = dir.resolve("device.credential");
        operator.credential(repoId, identity.deviceId(), peerDevice).save(credentialFile);
        String issuerKey = java.util.Base64.getEncoder()
                .encodeToString(operator.issuer.getPublic().getEncoded());
        String address = "relay.example.org:8443";

        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(java.time.Duration.ofSeconds(30)), "roots opened");
            Daemon.Client client = Daemon.connect(config).orElseThrow();
            Object before = daemon.peerRuntime().orElseThrow();

            var added =
                    client.call("peer-relay-add " + root + "\t" + address + "\t" + credentialFile + "\t" + issuerKey);
            assertTrue(added.toString().contains(address), added.toString());
            var stored = io.fginc.syncr.engine.peer.RelayConfiguration.load(config)
                    .find(repoId)
                    .orElseThrow();
            assertEquals(address, stored.address());
            assertTrue(stored.enabled());
            assertTrue(
                    Files.isRegularFile(io.fginc.syncr.engine.peer.RelayConfiguration.credentialFile(config, stored)),
                    "the credential is stored beside the peer configuration");
            assertNotSame(before, daemon.peerRuntime().orElseThrow(), "the runtime was rebuilt around the new route");

            client.call("peer-relay-disable " + root);
            assertFalse(io.fginc.syncr.engine.peer.RelayConfiguration.load(config)
                    .find(repoId)
                    .orElseThrow()
                    .enabled());
            client.call("peer-relay-enable " + root);
            assertTrue(io.fginc.syncr.engine.peer.RelayConfiguration.load(config)
                    .find(repoId)
                    .orElseThrow()
                    .enabled());

            // A credential the issuer key does not sign is refused by the daemon exactly as the
            // command refuses it, and leaves the route that is already there alone.
            Path forged = dir.resolve("forged.credential");
            new io.fginc.syncr.engine.peer.RelayCredential(
                            operator.credential(repoId, identity.deviceId(), peerDevice)
                                    .claims(),
                            new byte[64])
                    .save(forged);
            var refused = client.send("peer-relay-add " + root + "\t" + address + "\t" + forged + "\t" + issuerKey);
            assertTrue(refused.getFirst().startsWith("ERROR"), refused.toString());
            assertTrue(refused.getFirst().contains("not signed"), refused.toString());
            assertTrue(io.fginc.syncr.engine.peer.RelayConfiguration.load(config)
                    .find(repoId)
                    .isPresent());

            client.call("peer-relay-remove " + root);
            assertTrue(io.fginc.syncr.engine.peer.RelayConfiguration.load(config)
                    .find(repoId)
                    .isEmpty());
            assertFalse(
                    Files.exists(io.fginc.syncr.engine.peer.RelayConfiguration.credentialFile(config, stored)),
                    "removing a relay deletes the credential it selected");
        }
    }

    @Test
    void runningDaemonKeepsUnconfiguredPeerStatusHumanReadable() throws Exception {
        Path config = dir.resolve("config");
        Roots roots = Roots.load(config);

        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(java.time.Duration.ofSeconds(30)), "roots opened");
            assertTrue(daemon.peerRuntime().isEmpty());
            assertEquals(
                    java.util.List.of("OK", "P2P is not configured"),
                    Daemon.connect(config).orElseThrow().call("peer-status"));
        }
    }

    @Test
    void anOverlongControlSocketPathIsAConfigurationErrorWithARemedy() throws Exception {
        Path nested = dir;
        while (nested.toString().length() < 140) nested = nested.resolve("nested-configuration-directory");
        Path deep = Files.createDirectories(nested);
        EngineException failure = org.junit.jupiter.api.Assertions.assertThrows(
                EngineException.class,
                () -> Daemon.start(deep, Roots.load(deep), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE));
        assertTrue(failure.getMessage().contains("control socket"), failure.getMessage());
        assertTrue(failure.getMessage().contains("shorter configuration directory"), failure.getMessage());
    }

    private static String openActor(Path root, Path passphrase) throws IOException {
        try (Workspace workspace = Workspace.openPeer(
                root,
                Files.readString(passphrase, StandardCharsets.UTF_8).trim().toCharArray())) {
            return workspace.actor().hex();
        }
    }

    /**
     * Picks the shortest writable temp base so the daemon socket underneath it stays inside
     * {@code sun_path}. Gradle points {@code java.io.tmpdir} at a build-scoped directory, which on a
     * deep checkout is already longer than the limit on its own.
     */
    private static Path shortTempDirectory() {
        List<Path> candidates = new ArrayList<>();
        candidates.add(Path.of("/tmp"));
        for (String variable : List.of("RUNNER_TEMP", "TMPDIR", "TEMP", "TMP")) {
            String value = System.getenv(variable);
            if (value != null && !value.isBlank()) {
                candidates.add(Path.of(value));
            }
        }
        candidates.add(Path.of(System.getProperty("java.io.tmpdir")));
        IOException failure = null;
        for (Path base : candidates.stream()
                .filter(Files::isDirectory)
                .sorted(Comparator.comparingInt(path -> path.toString().length()))
                .toList()) {
            try {
                return Files.createTempDirectory(base, "syncr-").toRealPath();
            } catch (IOException e) {
                failure = e;
            }
        }
        throw new IllegalStateException("no writable temp directory among " + candidates, failure);
    }
}
