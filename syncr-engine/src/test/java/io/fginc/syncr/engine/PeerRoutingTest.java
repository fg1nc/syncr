package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.peer.PeerIdentity;
import io.fginc.syncr.engine.peer.PeerTrustStore;
import io.fginc.syncr.engine.peer.RelayDaemon;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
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
 * Routing between two running daemons (SYN-054). The question here is not whether a relay can
 * carry bytes, which the relay replication suite settles, but which route the runtime chooses and
 * when: direct is tried first, the relay is a fallback, and choosing one over the other changes
 * nothing about what the two devices agree on.
 *
 * <p>Direct connectivity is blocked the way a NAT blocks it, by making the stored address dial
 * somewhere nothing is listening, while both listeners stay on ephemeral ports neither side knows.
 */
class PeerRoutingTest {
    private static final String PASSPHRASE = "peer routing test local protected input";

    /**
     * Port 1 is privileged, so an unprivileged test run cannot have anything listening there and
     * the refusal is immediate. Binding an ephemeral port and closing it would leave a window in
     * which something else takes it.
     */
    private static final int UNREACHABLE = 1;

    private final Path dir = shortTempDirectory();

    @BeforeEach
    void requirements() {
        Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "retained peer storage requires POSIX file attribute views");
        Path socket = dir.resolve("config-b").resolve(Daemon.SOCKET);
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
    void theRelayCarriesTheSyncWhenTheDirectAddressCannotBeReached() throws Exception {
        Fixture peer = new Fixture();
        // Each side holds an address for the other that nothing answers, and listens on an
        // ephemeral port the other was never told about.
        peer.peers(peer.configA, peer.rootA, peer.deviceB, peer.actorB, "127.0.0.1", UNREACHABLE);
        peer.peers(peer.configB, peer.rootB, peer.deviceA, peer.actorA, "127.0.0.1", UNREACHABLE);

        try (RelayDaemon operator = new RelayDaemon(dir.resolve("operator"))) {
            peer.relay(operator);
            try (Daemon daemonA = peer.starting(peer.configA);
                    Daemon daemonB = peer.starting(peer.configB)) {
                peer.ready(daemonA, daemonB);
                Daemon.Client clientA = Daemon.connect(peer.configA).orElseThrow();
                Daemon.Client clientB = Daemon.connect(peer.configB).orElseThrow();

                // Neither side can be reached at the address it holds, so a connection at all is
                // the relay's doing. Each side reports its own end, one a moment after the other.
                await(
                        "a relayed link",
                        () -> status(clientA).contains("[connected via relay]")
                                && status(clientB).contains("[connected via relay]"),
                        () -> "first device:\n" + status(clientA) + "\nsecond device:\n" + status(clientB));
                assertTrue(daemonA.peerRuntime().isPresent()
                        && daemonB.peerRuntime().isPresent());

                Files.writeString(peer.rootA.resolve("note.txt"), "carried by the relay", StandardCharsets.UTF_8);
                publishForPeer(daemonA, peer.rootA);
                await("the file to arrive over the relay", () -> converged(peer, clientA, "carried by the relay"));
            }
        }
    }

    /**
     * The fallback must stay a fallback. A relay that gets used whenever it is configured would
     * quietly move every user's traffic through an operator they only meant to keep in reserve.
     */
    @Test
    void aDirectlyReachablePeerNeverTouchesTheRelay() throws Exception {
        Fixture peer = new Fixture();
        int portB = fixedPort();
        peer.peers(peer.configA, peer.rootA, peer.deviceB, peer.actorB, "127.0.0.1", portB);
        peer.peers(peer.configB, peer.rootB, peer.deviceA, peer.actorA, "", 0, portB);

        try (RelayDaemon operator = new RelayDaemon(dir.resolve("operator"))) {
            operator.fixture.install(
                    peer.configA,
                    operator.fixture.credential(peer.repoId, peer.deviceA, peer.deviceB),
                    operator.address());
            // The second daemon is listening before the first one dials, which is the condition
            // being tested; starting them the other way round tests the fallback instead.
            try (Daemon daemonB = peer.daemon(peer.configB);
                    Daemon daemonA = peer.daemon(peer.configA)) {
                Daemon.Client clientA = Daemon.connect(peer.configA).orElseThrow();
                await("a direct link", () -> status(clientA).contains("[connected via direct]"));
                assertTrue(daemonA.peerRuntime().isPresent()
                        && daemonB.peerRuntime().isPresent());
                assertEquals(
                        0,
                        operator.acceptedChannels(),
                        "the relay was never dialed while the peer answered directly:\n" + status(clientA));
            }
        }
    }

    /**
     * A relay is rented reachability: it costs someone else's bandwidth and stops working when
     * they stop running it. So being on one is a state to leave, not to settle into, and leaving
     * must cost nothing the two devices had already agreed on.
     */
    @Test
    void aRelayedPeerReturnsToDirectOnceTheAddressAnswersAgain() throws Exception {
        Fixture peer = new Fixture();
        int portB = fixedPort();
        int published = fixedPort();
        // A dials an address nothing answers yet; B listens somewhere else entirely.
        peer.peers(peer.configA, peer.rootA, peer.deviceB, peer.actorB, "127.0.0.1", published);
        peer.peers(peer.configB, peer.rootB, peer.deviceA, peer.actorA, "", 0, portB);

        try (RelayDaemon operator = new RelayDaemon(dir.resolve("operator"))) {
            peer.relay(operator);
            try (Daemon daemonB = peer.daemon(peer.configB);
                    Daemon daemonA = peer.daemon(peer.configA)) {
                Daemon.Client clientA = Daemon.connect(peer.configA).orElseThrow();
                await(
                        "a relayed link: " + status(clientA),
                        () -> status(clientA).contains("[connected via relay]"));

                Files.writeString(peer.rootA.resolve("note.txt"), "written while relayed", StandardCharsets.UTF_8);
                publishForPeer(daemonA, peer.rootA);
                await("the relayed file", () -> converged(peer, clientA, "written while relayed"));

                // The address starts answering: here a forwarder, in life a VPN coming back or a
                // port mapping appearing.
                try (Forwarder direct = new Forwarder(published, portB)) {
                    assertTrue(direct.listening(), "the direct address answers now");
                    // The probe reports whether it moved the peer, so what is asserted is that the
                    // swap happened through it. Waiting on the status instead would also pass if
                    // the link had simply dropped and been redialled, which is a different thing
                    // that happens on its own. One attempt can lose a race with a socket that is
                    // bound but not yet being accepted on, and finding the address unreachable is
                    // an ordinary answer, so the probe is repeated rather than trusted once.
                    PeerRuntime runtime = daemonA.peerRuntime().orElseThrow();
                    boolean swapped = false;
                    for (int attempt = 0; attempt < 40 && !swapped; attempt++) {
                        swapped = runtime.probeDirectNow();
                        if (!swapped) Thread.sleep(250);
                    }
                    assertTrue(swapped, "the direct probe took the route back: " + status(clientA));
                    assertTrue(status(clientA).contains("[connected via direct]"), status(clientA));

                    // Switching route is a transport change only: the same repository carries on.
                    Files.writeString(
                            peer.rootA.resolve("note.txt"), "written after the switch", StandardCharsets.UTF_8);
                    publishForPeer(daemonA, peer.rootA);
                    await("the direct file", () -> converged(peer, clientA, "written after the switch"));
                    assertTrue(daemonB.peerRuntime().isPresent(), "the second daemon stayed up throughout");
                }
            }
        }
    }

    private static void publishForPeer(Daemon daemon, Path root) {
        // A bounded turn can finish before the other daemon reports applying the commit.
        // In that case the caller must see partial delivery, never a successful sync.
        var reply = daemon.handle("sync " + root);
        String header = reply.getFirst();
        assertTrue(
                header.startsWith("OK synced") && reply.getLast().contains("peer: SYNCED")
                        || header.startsWith("ERROR ")
                                && header.contains("PARTIAL")
                                && header.contains("peer: PENDING"),
                reply.toString());
    }

    private boolean converged(Fixture peer, Daemon.Client clientA, String expected) throws IOException {
        clientA.call("peer-sync " + peer.rootA);
        Daemon.connect(peer.configB).orElseThrow().call("peer-sync " + peer.rootB);
        Path note = peer.rootB.resolve("note.txt");
        return Files.exists(note)
                && Files.readString(note, StandardCharsets.UTF_8).equals(expected)
                && clientA.call("status").stream().anyMatch(line -> line.contains("destination peer: SYNCED"));
    }

    /** Makes one port answer as another, which is what a route becoming reachable looks like. */
    private static final class Forwarder implements AutoCloseable {
        private final java.net.ServerSocket listener;
        private final Thread thread;
        private final java.util.List<java.io.Closeable> open =
                java.util.Collections.synchronizedList(new ArrayList<>());
        private volatile boolean running = true;

        Forwarder(int from, int to) throws IOException {
            listener = new java.net.ServerSocket(from, 8, java.net.InetAddress.getLoopbackAddress());
            thread = new Thread(
                    () -> {
                        while (running) {
                            try {
                                java.net.Socket inbound = listener.accept();
                                java.net.Socket outbound =
                                        new java.net.Socket(java.net.InetAddress.getLoopbackAddress(), to);
                                open.add(inbound);
                                open.add(outbound);
                                pump(inbound, outbound);
                                pump(outbound, inbound);
                            } catch (IOException stopped) {
                                return;
                            }
                        }
                    },
                    "routing-test-forwarder");
            thread.setDaemon(true);
            thread.start();
        }

        boolean listening() {
            return !listener.isClosed();
        }

        private void pump(java.net.Socket in, java.net.Socket out) {
            Thread.ofVirtual().start(() -> {
                try {
                    in.getInputStream().transferTo(out.getOutputStream());
                } catch (IOException closed) {
                    // the far end went away, which is the only way this ends
                } finally {
                    try {
                        out.close();
                    } catch (IOException ignored) {
                        // best effort
                    }
                }
            });
        }

        @Override
        public void close() throws IOException {
            running = false;
            listener.close();
            synchronized (open) {
                for (java.io.Closeable socket : open) {
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                        // best effort
                    }
                }
            }
        }
    }

    /** Two devices that already share a repository, each with its own configuration directory. */
    private final class Fixture {
        private final Path rootA =
                Files.createDirectories(dir.resolve("root-a")).toRealPath();
        private final Path rootB =
                Files.createDirectories(dir.resolve("root-b")).toRealPath();
        private final Path configA = dir.resolve("config-a");
        private final Path configB = dir.resolve("config-b");
        private final Path passphrase =
                Files.writeString(dir.resolve("passphrase"), PASSPHRASE + "\n", StandardCharsets.UTF_8);
        private final String repoId;
        private final String actorA;
        private final String actorB;
        private final String deviceA;
        private final String deviceB;

        private Fixture() throws Exception {
            WireSize size = new WireSize(WireSize.MIN);
            try (Workspace a = Workspace.initPeer(rootA, PASSPHRASE.toCharArray(), size)) {
                repoId = a.config().repoId().hex();
                Workspace.joinPeer(
                                rootB,
                                PASSPHRASE.toCharArray(),
                                a.provider().getBytes(Workspace.bootstrapKey(a.epoch()), size.b()),
                                a.fetcher())
                        .close();
            }
            actorA = actor(rootA);
            actorB = actor(rootB);
            deviceA =
                    PeerIdentity.create(PeerConfiguration.identityFile(configA)).deviceId();
            deviceB =
                    PeerIdentity.create(PeerConfiguration.identityFile(configB)).deviceId();
            try (PeerTrustStore trustA = new PeerTrustStore(PeerConfiguration.trustDirectory(configA));
                    PeerTrustStore trustB = new PeerTrustStore(PeerConfiguration.trustDirectory(configB))) {
                trustA.approve(deviceB, repoId, rootA, actorA, actorB);
                trustB.approve(deviceA, repoId, rootB, actorB, actorA);
            }
        }

        /** Listens on an ephemeral port, which is to say at an address no peer can be told. */
        private void peers(Path config, Path root, String peerDevice, String peerActor, String host, int port)
                throws IOException {
            peers(config, root, peerDevice, peerActor, host, port, 0);
        }

        private void peers(
                Path config, Path root, String peerDevice, String peerActor, String host, int port, int listenOn)
                throws IOException {
            new PeerConfiguration(
                            new PeerConfiguration.Listener("127.0.0.1", listenOn),
                            List.of(new PeerConfiguration.Entry(root, peerDevice, repoId, peerActor, host, port, true)))
                    .save(config);
            Roots roots = Roots.load(config);
            roots.put(new Roots.Entry(root, Optional.of(passphrase), Optional.empty()));
            roots.save();
        }

        private void relay(RelayDaemon operator) throws Exception {
            operator.fixture.install(
                    configA, operator.fixture.credential(repoId, deviceA, deviceB), operator.address());
            operator.fixture.install(
                    configB, operator.fixture.credential(repoId, deviceB, deviceA), operator.address());
        }

        /**
         * Starts a daemon without waiting for it. Two daemons that have to meet on a relay are
         * started this way and awaited afterwards, so they come up together: opening one root
         * fully before starting the other skews their first dials by however long that took,
         * which on a loaded machine is long enough for each to reach the route after the other
         * has given up on it.
         */
        private Daemon starting(Path config) throws IOException {
            return Daemon.start(config, Roots.load(config), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE);
        }

        private void ready(Daemon... daemons) throws InterruptedException {
            for (Daemon daemon : daemons) {
                assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(60)), "daemon opened its root");
                // Finishing the start is not hosting the folder: a folder that did not open leaves
                // the runtime with nothing to connect, and only the daemon knows why.
                assertEquals(
                        1,
                        daemon.sessions().size(),
                        () -> "the folder is not hosted; unopened: " + daemon.unopened() + ", events: "
                                + daemon.events());
            }
        }

        private Daemon daemon(Path config) throws IOException, InterruptedException {
            Daemon daemon = starting(config);
            ready(daemon);
            return daemon;
        }
    }

    private static String status(Daemon.Client client) throws IOException {
        return String.join("\n", client.call("peer-status"));
    }

    /** A condition that may fail while the daemons are still settling, which is not a test failure. */
    private interface Condition {
        boolean met() throws IOException;
    }

    private static void await(String what, Condition until) throws Exception {
        await(what, until, () -> "");
    }

    /**
     * {@code context} is read when the wait fails, not when it starts. A status captured up front
     * shows the moment nothing had happened yet, which is the one moment that explains nothing.
     */
    private static void await(String what, Condition until, Context context) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < deadline) {
            if (until.met()) return;
            Thread.sleep(250);
        }
        fail("timed out waiting for " + what + "\n" + context.describe());
    }

    private interface Context {
        String describe() throws IOException;
    }

    private static void peers(Path config, Path root, String peerDevice, String repoId, String peerActor)
            throws IOException {
        new PeerConfiguration(
                        new PeerConfiguration.Listener("127.0.0.1", 0),
                        List.of(new PeerConfiguration.Entry(
                                root, peerDevice, repoId, peerActor, "127.0.0.1", UNREACHABLE, true)))
                .save(config);
    }

    private static void roots(Path config, Path root, Path passphrase) throws IOException {
        Roots roots = Roots.load(config);
        roots.put(new Roots.Entry(root, Optional.of(passphrase), Optional.empty()));
        roots.save();
    }

    private static String actor(Path root) throws IOException {
        try (Workspace workspace = Workspace.openPeer(root, PASSPHRASE.toCharArray())) {
            return workspace.actor().hex();
        }
    }

    /** A port for the listening side, chosen the only way a test can: take one and give it back. */
    private static int fixedPort() throws IOException {
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            return probe.getLocalPort();
        }
    }

    private static Path shortTempDirectory() {
        List<Path> candidates = new ArrayList<>();
        candidates.add(Path.of("/tmp"));
        for (String variable : List.of("RUNNER_TEMP", "TMPDIR", "TEMP", "TMP")) {
            String value = System.getenv(variable);
            if (value != null && !value.isBlank()) candidates.add(Path.of(value));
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
