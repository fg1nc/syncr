package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.engine.peer.PeerIdentity;
import io.fginc.syncr.engine.peer.PeerTrustStore;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Two connected devices, one of them paused. The paused one neither receives nor publishes, and
 * still hands over what it had published before.
 */
class PeerPauseTest {

    private static final long PATIENCE_SECONDS = 60;

    /** Longer than several turns of every automatic worker under {@link #LOCAL} and {@link #REMOTE}. */
    private static final Duration SEVERAL_TURNS = Duration.ofSeconds(3);

    private static final LocalSync.Settings LOCAL = new LocalSync.Settings(
            Duration.ofMillis(100),
            Duration.ofSeconds(1),
            Duration.ofMillis(500),
            Duration.ofMillis(500),
            Duration.ofHours(1));
    private static final RemoteSync.Settings REMOTE =
            new RemoteSync.Settings(Duration.ofMillis(500), 0, Duration.ofSeconds(1), Duration.ofMillis(200));

    /** One device: its folder, its configuration and the identity its peer trusts. */
    private static final class Device {
        private final Path root;
        private final Path config;
        private String actor;
        private String id;

        Device(Path base, String name) throws IOException {
            root = Files.createDirectories(base.resolve("root-" + name));
            config = base.resolve(name);
        }

        void write(String file, String text) throws IOException {
            Files.writeString(root.resolve(file), text);
        }

        String read(String file) throws IOException {
            Path path = root.resolve(file);
            return Files.exists(path) ? Files.readString(path) : null;
        }

        Daemon start() throws Exception {
            Daemon daemon = Daemon.start(
                    config, Roots.load(config), Daemon.PassphraseSource.NONE, LOCAL, REMOTE, RootSession.Listener.NONE);
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(PATIENCE_SECONDS)));
            return daemon;
        }
    }

    private Path dir;
    private Device a;
    private Device b;

    @BeforeEach
    void pairTwoDevices() throws Exception {
        // Unix-domain socket paths are short-limited, so the tree lives under /tmp when it exists.
        Path tmp = Path.of("/tmp");
        dir = (Files.isDirectory(tmp) ? Files.createTempDirectory(tmp, "s") : Files.createTempDirectory("s"))
                .toRealPath();
        Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "retained history requires POSIX file attribute views");
        a = new Device(dir, "a");
        b = new Device(dir, "b");
        String repoId;
        try (Workspace first = Workspace.initPeer(a.root, Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE);
                Workspace second = Workspace.joinPeer(
                        b.root,
                        Corpus.PASSPHRASE.toCharArray(),
                        first.provider().getBytes(Workspace.bootstrapKey(first.epoch()), Corpus.SIZE.b()),
                        first.fetcher())) {
            repoId = first.config().repoId().hex();
            a.actor = first.actor().hex();
            b.actor = second.actor().hex();
        }
        a.id = PeerIdentity.create(PeerConfiguration.identityFile(a.config)).deviceId();
        b.id = PeerIdentity.create(PeerConfiguration.identityFile(b.config)).deviceId();
        int port;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = probe.getLocalPort();
        }
        configure(a, b, repoId, "127.0.0.1", port, 0);
        configure(b, a, repoId, "", 0, port);
    }

    private void configure(Device device, Device peer, String repoId, String host, int port, int listenOn)
            throws IOException {
        try (PeerTrustStore trust = new PeerTrustStore(PeerConfiguration.trustDirectory(device.config))) {
            trust.approve(peer.id, repoId, device.root, device.actor, peer.actor);
        }
        new PeerConfiguration(
                        new PeerConfiguration.Listener("127.0.0.1", listenOn),
                        List.of(new PeerConfiguration.Entry(
                                device.root, peer.id, repoId, peer.actor, host, port, true)))
                .save(device.config);
        Path pass = Files.writeString(device.config.resolve("pass"), Corpus.PASSPHRASE);
        Roots roots = Roots.load(device.config);
        roots.put(new Roots.Entry(device.root, Optional.of(pass), Optional.empty()));
        roots.save();
    }

    @AfterEach
    void cleanUp() throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        }
    }

    private interface Condition {
        boolean met() throws IOException;
    }

    private static void await(String what, Condition condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
        while (!condition.met()) {
            assertTrue(System.nanoTime() < deadline, "timed out waiting for " + what);
            Thread.sleep(50);
        }
    }

    /** Commits this folder's own device has made, and commits it holds from anyone. */
    private record History(long own, long held) {
        static History of(Daemon daemon) {
            Workspace ws = daemon.sessions().getFirst().workspace();
            RetainedStore retained = ws.retainedStore().orElseThrow();
            return new History(
                    ws.state().lastReserved(),
                    retained.inventory(retained.generation(), 0, null, 100, 65_536).entries().stream()
                            .filter(e -> e.root().key().namespace().startsWith("commits/"))
                            .count());
        }
    }

    @Test
    void aPausedDeviceReceivesAndPublishesNothingUntilItIsResumed() throws Exception {
        b.write("mine.txt", "published before the pause");
        try (Daemon daemonA = a.start();
                Daemon daemonB = b.start()) {
            a.write("shared.txt", "first");
            await("both devices to agree", () -> "first".equals(b.read("shared.txt")) && a.read("mine.txt") != null);

            daemonB.handle("pause " + b.root);
            Thread.sleep(SEVERAL_TURNS.toMillis()); // whatever had started before the pause is over
            History paused = History.of(daemonB);

            b.write("shared.txt", "edited on the paused device");
            b.write("offline.txt", "also edited there");
            a.write("shared.txt", "edited on the other device");
            a.write("arrives.txt", "published during the pause");
            await("the other device to publish", () -> History.of(daemonA).own() >= 2);
            Thread.sleep(SEVERAL_TURNS.toMillis());

            assertEquals(paused, History.of(daemonB), "the paused device received or published a commit");
            assertFalse(Files.exists(b.root.resolve("arrives.txt")), "a paused folder was written to");
            assertEquals("edited on the paused device", b.read("shared.txt"));
            assertFalse(Files.exists(a.root.resolve("offline.txt")), "a paused edit reached the peer");

            daemonB.handle("resume " + b.root);
            await(
                    "both devices to agree after the resume",
                    () -> "also edited there".equals(a.read("offline.txt")) && b.read("arrives.txt") != null);
            Thread.sleep(SEVERAL_TURNS.toMillis());
            assertEquals(paused.own() + 1, History.of(daemonB).own(), "the paused edits arrived more than once");
            // Both edits of the shared file are kept, as they are when neither device was paused.
            assertEquals(2, conflicting(daemonA));
            assertEquals(2, conflicting(daemonB));
        }
    }

    private static int conflicting(Daemon daemon) {
        return daemon.sessions().getFirst().conflicts().stream()
                .mapToInt(c -> c.sides().size())
                .sum();
    }

    @Test
    void aPausedDeviceStillServesWhatItPublishedAndSyncsOnRequest() throws Exception {
        a.write("shared.txt", "first");
        try (Daemon daemonB = b.start()) {
            // A device that has just joined publishes nothing before it has met its peer.
            try (Daemon daemonA = a.start()) {
                await("the devices to meet", () -> b.read("shared.txt") != null);
                assertEquals(1, History.of(daemonA).own());
            }
            b.write("mine.txt", "published before the pause");
            await("the publication", () -> History.of(daemonB).own() == 1);
            daemonB.handle("pause " + b.root);
            b.write("held.txt", "made while paused");
        }
        a.write("theirs.txt", "from the other device");
        // Both come up with the folder still paused, so the link itself is made during the pause.
        try (Daemon daemonB = b.start();
                Daemon daemonA = a.start()) {
            await("the earlier commit", () -> "published before the pause".equals(a.read("mine.txt")));
            Thread.sleep(SEVERAL_TURNS.toMillis());
            assertEquals(new History(1, 2), History.of(daemonB));
            assertFalse(Files.exists(b.root.resolve("theirs.txt")));

            await("an explicit sync to bring the file", () -> {
                daemonB.handle("sync " + b.root);
                return b.read("theirs.txt") != null;
            });
            await("the held edit", () -> "made while paused".equals(a.read("held.txt")));
            assertTrue(daemonB.sessions().getFirst().status().paused());
            assertEquals(2, History.of(daemonB).own());
            assertEquals(2, History.of(daemonA).own());
        }
    }
}
