package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.engine.Daemon;
import io.fginc.syncr.engine.RootSession;
import io.fginc.syncr.engine.Roots;
import io.fginc.syncr.engine.peer.RelayConfiguration;
import io.fginc.syncr.engine.peer.RelayCredential;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

/**
 * The supported two-device workflow: pair with the documented commands, then let two daemons
 * carry the changes over one explicit address (P2P-11).
 *
 * <p>Each device gets its own configuration directory, exactly as two computers would. The tree
 * lives in a short temporary directory because the daemon's control socket is a Unix-domain path.
 */
class PeerCliDaemonTest {
    private static final String PASSPHRASE = "two device command line passphrase";
    private static final Duration DEADLINE = Duration.ofSeconds(60);

    private Path dir;
    private String previousConfig;
    private Path configA;
    private Path configB;

    @BeforeEach
    void setUp() throws IOException {
        Assumptions.assumeTrue(
                Path.of(".").getFileSystem().supportedFileAttributeViews().contains("posix"),
                "P2P retained storage requires POSIX durability support");
        Path base =
                Files.isDirectory(Path.of("/tmp")) ? Path.of("/tmp") : Path.of(System.getProperty("java.io.tmpdir"));
        dir = Files.createTempDirectory(base, "syncr-peer-cli-").toRealPath();
        previousConfig = System.getProperty("syncr.config");
    }

    @AfterEach
    void cleanUp() throws IOException {
        if (previousConfig == null) System.clearProperty("syncr.config");
        else System.setProperty("syncr.config", previousConfig);
        if (dir == null) return;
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
    void twoDevicesPairThroughTheCommandsAndSynchronizeThroughTheirDaemons() throws Exception {
        configA = dir.resolve("config-a");
        configB = dir.resolve("config-b");
        Path rootA = Files.createDirectories(dir.resolve("first"));
        Path rootB = Files.createDirectories(dir.resolve("second"));
        Path passphrase = Files.writeString(dir.resolve("pass"), PASSPHRASE + "\n", StandardCharsets.UTF_8);
        int port = freePort();
        String address = "127.0.0.1:" + port;

        // First device: a standalone retained repository and an explicit listener.
        Result init = run(configA, "peer", "init", rootA.toString(), "--passphrase-file", passphrase.toString());
        assertEquals(Exit.OK, init.exit(), init.err());
        String repoId = value(init.out(), "repo=([0-9a-f]{32})");
        String objectSize = value(init.out(), "B=([0-9]+)");
        String epoch = value(init.out(), "epoch=([0-9]+)");
        String actorA = value(init.out(), "actor=([0-9a-f]{32})");
        String bootstrap = value(init.out(), "bootstrap=([0-9a-f]{64})");
        String deviceA = value(init.out(), "device=([0-9a-f]{64})");
        assertEquals(
                Exit.OK, run(configA, "peer", "listen", "--address", address).exit());

        // Second device: a fresh local actor, before anyone approves it.
        Result identity = run(configB, "peer", "identity");
        assertEquals(Exit.OK, identity.exit(), identity.err());
        String deviceB = value(identity.out(), "device ([0-9a-f]{64})");
        assertNotEquals(deviceA, deviceB);
        Result enroll = run(
                configB,
                "peer",
                "enroll",
                rootB.toString(),
                "--repository",
                repoId,
                "--object-size",
                objectSize,
                "--epoch",
                epoch,
                "--bootstrap-hash",
                bootstrap);
        assertEquals(Exit.OK, enroll.exit(), enroll.err());
        String actorB = value(enroll.out(), "actor=([0-9a-f]{32})");

        // The first device approves that exact device and actor before anything is served.
        Result approve = run(
                configA,
                "peer",
                "add",
                "--folder",
                rootA.toString(),
                "--device",
                deviceB,
                "--peer-actor",
                actorB,
                "--passphrase-file",
                passphrase.toString());
        assertEquals(Exit.OK, approve.exit(), approve.err());

        Files.writeString(rootA.resolve("note.txt"), "written on the first device");
        try (Daemon daemonA = start(configA)) {
            assertTrue(daemonA.peerRuntime().isPresent(), "the first daemon hosts the P2P root");

            Result join = run(
                    configB,
                    "peer",
                    "join",
                    rootB.toString(),
                    "--address",
                    address,
                    "--peer-device",
                    deviceA,
                    "--peer-actor",
                    actorA,
                    "--passphrase-file",
                    passphrase.toString());
            assertEquals(Exit.OK, join.exit(), join.err());

            Daemon daemonB = start(configB);
            try {
                assertTrue(daemonB.peerRuntime().isPresent());
                // Explicit address, no shared backend: the first device's file reaches the second.
                await(
                        "note.txt reaches the second device",
                        () -> content(rootB.resolve("note.txt")).equals("written on the first device"));

                // And back, on the same authenticated session.
                Files.writeString(rootB.resolve("reply.txt"), "written on the second device");
                await(
                        "reply.txt reaches the first device",
                        () -> content(rootA.resolve("reply.txt")).equals("written on the second device"));

                Result status = run(configB, "peer", "status");
                assertEquals(Exit.OK, status.exit(), status.err());
                assertTrue(status.out().contains("connected"), status.out());
                assertTrue(status.out().contains("local recorded:"), status.out());
                assertTrue(status.out().contains("application:"), status.out());
                assertFalse(status.out().contains(PASSPHRASE), "status must not echo a passphrase");

                Result json = run(configB, "peer", "status", "--json");
                assertEquals(Exit.OK, json.exit(), json.err());
                assertTrue(json.out().contains("\"configured\":true"), json.out());
                assertTrue(json.out().contains("\"connection\":\"connected\""), json.out());

                // A reconfiguration must not leave the dialing device permanently refused.
                // Only A has the backend. The second edit can reach B solely by direct sync.
                Path backend = Files.createDirectories(dir.resolve("hybrid storage"));
                Result attached = run(
                        configA,
                        "peer",
                        "backend",
                        "--folder",
                        rootA.toString(),
                        "--backend",
                        "filesystem",
                        "--location",
                        backend.toString());
                assertEquals(Exit.OK, attached.exit(), attached.err());
                Files.writeString(rootA.resolve("hybrid.txt"), "after attach");
                await(
                        "the approved peer reconnects after attaching storage",
                        () -> content(rootB.resolve("hybrid.txt")).equals("after attach"));
            } finally {
                daemonB.close();
            }

            // Restart: the second daemon restores its configuration and catches up on its own.
            Files.writeString(rootA.resolve("note.txt"), "edited while the peer was down");
            try (Daemon restarted = start(configB)) {
                assertTrue(restarted.peerRuntime().isPresent(), "restart restores the persisted peer configuration");
                await(
                        "the offline edit arrives after a restart",
                        () -> content(rootB.resolve("note.txt")).equals("edited while the peer was down"));
                assertEquals("written on the second device", content(rootB.resolve("reply.txt")));
            }

            // A local change captured just before a clean stop is not lost with the process.
            Files.writeString(rootB.resolve("late.txt"), "recorded just before the daemon stopped");
            try (Daemon lastRun = start(configB)) {
                assertTrue(lastRun.peerRuntime().isPresent());
                await(
                        "a change written around a restart still reaches the peer",
                        () -> content(rootA.resolve("late.txt")).equals("recorded just before the daemon stopped"));
            }
        }

        // Withdrawing the approval on the first device is visible on the second, with a reason.
        assertEquals(
                Exit.OK,
                run(configA, "peer", "remove", "--folder", rootA.toString()).exit());
        try (Daemon daemonA = start(configA);
                Daemon daemonB = start(configB)) {
            // The listener stays configured; only the approval is gone.
            assertTrue(
                    daemonA.peerRuntime()
                            .orElseThrow()
                            .configuration()
                            .entries()
                            .isEmpty(),
                    "the first device no longer approves any peer");
            assertTrue(daemonB.peerRuntime().isPresent(), "the second device keeps its own configuration");
            // The refusing device deliberately gives no reason on the wire, so the local status has
            // to say what can be checked instead of reporting the peer as merely offline.
            awaitStatus("the second device reports the withdrawn approval", configB, "refused the authenticated");
            Result refused = run(configB, "peer", "status");
            assertTrue(refused.out().contains("still approved"), refused.out());
            assertFalse(refused.out().contains(PASSPHRASE), "a refusal must not echo a passphrase");
        }

        // Retiring the local approval is explicit and survives into status.
        Result removed = run(configB, "peer", "remove", "--folder", rootB.toString());
        assertEquals(Exit.OK, removed.exit(), removed.err());
        Result afterRemoval = run(configB, "peer", "status");
        assertEquals(Exit.OK, afterRemoval.exit(), afterRemoval.err());
        assertFalse(afterRemoval.out().contains(deviceA), afterRemoval.out());
    }

    /**
     * Adding a folder used to cost a restart: enrolling and joining refused to run while a daemon
     * was up, because joining opens the repository and one writer per root is the rule. The rule
     * stands; what changed is who does the opening. Nothing here stops a daemon, and the join ends
     * with the folder hosted rather than with two more commands to run.
     */
    @Test
    void theSecondDeviceEnrollsAndJoinsWithoutStoppingItsDaemon() throws Exception {
        configA = dir.resolve("config-a");
        configB = dir.resolve("config-b");
        Path rootA = Files.createDirectories(dir.resolve("first"));
        Path rootB = Files.createDirectories(dir.resolve("second"));
        Path passphrase = Files.writeString(dir.resolve("pass"), PASSPHRASE + "\n", StandardCharsets.UTF_8);
        String address = "127.0.0.1:" + freePort();

        Result init = run(configA, "peer", "init", rootA.toString(), "--passphrase-file", passphrase.toString());
        assertEquals(Exit.OK, init.exit(), init.err());
        String deviceA = value(init.out(), "device=([0-9a-f]{64})");
        String actorA = value(init.out(), "actor=([0-9a-f]{32})");
        assertEquals(
                Exit.OK, run(configA, "peer", "listen", "--address", address).exit());

        try (Daemon daemonB = start(configB)) {
            assertTrue(Daemon.connect(configB).isPresent(), "the second device keeps its daemon up throughout");

            Result identity = run(configB, "peer", "identity");
            assertEquals(Exit.OK, identity.exit(), identity.err());
            String deviceB = value(identity.out(), "device ([0-9a-f]{64})");

            // Enrolling writes one descriptor into a folder no daemon hosts.
            Result enroll = run(
                    configB,
                    "peer",
                    "enroll",
                    rootB.toString(),
                    "--invite",
                    invite(configA, rootA, passphrase, address));
            assertEquals(Exit.OK, enroll.exit(), enroll.err());
            String actorB = value(enroll.out(), "actor=([0-9a-f]{32})");

            assertEquals(
                    Exit.OK,
                    run(
                                    configA,
                                    "peer",
                                    "add",
                                    "--folder",
                                    rootA.toString(),
                                    "--device",
                                    deviceB,
                                    "--peer-actor",
                                    actorB,
                                    "--passphrase-file",
                                    passphrase.toString())
                            .exit());

            // The daemon reopens this folder at every start, so it has to be able to read the
            // passphrase again: joining through one without naming a file is refused, with why.
            Result guessed = run(
                    configB,
                    "peer",
                    "join",
                    rootB.toString(),
                    "--address",
                    address,
                    "--peer-device",
                    deviceA,
                    "--peer-actor",
                    actorA);
            assertEquals(Exit.USAGE, guessed.exit());
            assertTrue(guessed.err().contains("--passphrase-file"), guessed.err());

            Files.writeString(rootA.resolve("note.txt"), "written on the first device");
            try (Daemon daemonA = start(configA)) {
                assertTrue(daemonA.peerRuntime().isPresent(), "the first daemon hosts the P2P root");

                Result join = run(
                        configB,
                        "peer",
                        "join",
                        rootB.toString(),
                        "--address",
                        address,
                        "--peer-device",
                        deviceA,
                        "--peer-actor",
                        actorA,
                        "--passphrase-file",
                        passphrase.toString());
                assertEquals(Exit.OK, join.exit(), join.err());
                assertTrue(join.out().contains("now hosted"), join.out());
                assertFalse(join.out().contains(PASSPHRASE), "a join must not echo a passphrase");

                // No `daemon add`, no restart: the daemon that did the join is already hosting it.
                assertTrue(daemonB.peerRuntime().isPresent(), "the peer runtime came up with the new root");
                await(
                        "note.txt reaches a device that never stopped its daemon",
                        () -> content(rootB.resolve("note.txt")).equals("written on the first device"));
                Files.writeString(rootB.resolve("reply.txt"), "written on the second device");
                await(
                        "and back, on the same session",
                        () -> content(rootA.resolve("reply.txt")).equals("written on the second device"));
            }
        }
    }

    /**
     * Moving the listener used to mean restarting. The file was written, the running daemon kept
     * accepting on the old port, and the command said so itself. Now the daemon moves it, which is
     * visible from both ends: the port it left stops answering at once, and the peer that dials
     * the new one gets a file across without this device's daemon ever stopping.
     */
    @Test
    void theListenerMovesWhileTheDaemonKeepsRunning() throws Exception {
        configA = dir.resolve("config-a");
        configB = dir.resolve("config-b");
        Path rootA = Files.createDirectories(dir.resolve("first"));
        Path rootB = Files.createDirectories(dir.resolve("second"));
        Path passphrase = Files.writeString(dir.resolve("pass"), PASSPHRASE + "\n", StandardCharsets.UTF_8);
        int before = freePort();
        int after = freePort();

        Result init = run(configA, "peer", "init", rootA.toString(), "--passphrase-file", passphrase.toString());
        assertEquals(Exit.OK, init.exit(), init.err());
        String deviceA = value(init.out(), "device=([0-9a-f]{64})");
        String actorA = value(init.out(), "actor=([0-9a-f]{32})");
        Result listened = run(configA, "peer", "listen", "--address", "127.0.0.1:" + before);
        assertEquals(Exit.OK, listened.exit(), listened.err());

        Result enroll = run(
                configB,
                "peer",
                "enroll",
                rootB.toString(),
                "--invite",
                invite(configA, rootA, passphrase, "127.0.0.1:" + before));
        assertEquals(Exit.OK, enroll.exit(), enroll.err());
        String actorB = value(enroll.out(), "actor=([0-9a-f]{32})");
        String deviceB = value(run(configB, "peer", "identity").out(), "device ([0-9a-f]{64})");
        assertEquals(
                Exit.OK,
                run(
                                configA,
                                "peer",
                                "add",
                                "--folder",
                                rootA.toString(),
                                "--device",
                                deviceB,
                                "--peer-actor",
                                actorB,
                                "--passphrase-file",
                                passphrase.toString())
                        .exit());

        try (Daemon daemonA = start(configA)) {
            assertEquals(
                    Exit.OK,
                    run(
                                    configB,
                                    "peer",
                                    "join",
                                    rootB.toString(),
                                    "--address",
                                    "127.0.0.1:" + before,
                                    "--peer-device",
                                    deviceA,
                                    "--peer-actor",
                                    actorA,
                                    "--passphrase-file",
                                    passphrase.toString())
                            .exit());
            try (Daemon daemonB = start(configB)) {
                Files.writeString(rootA.resolve("note.txt"), "carried on the first address");
                await(
                        "the pair syncs on the first address",
                        () -> content(rootB.resolve("note.txt")).equals("carried on the first address"));
                assertTrue(daemonB.peerRuntime().isPresent());
            }

            // The move, with the first device's daemon up throughout.
            Result moved = run(configA, "peer", "listen", "--address", "127.0.0.1:" + after);
            assertEquals(Exit.OK, moved.exit(), moved.err());
            assertTrue(moved.out().contains("now accepting peer sessions on 127.0.0.1:" + after), moved.out());
            assertFalse(moved.out().contains("restart the daemon"), moved.out());
            assertEquals(
                    after,
                    daemonA.peerRuntime()
                            .orElseThrow()
                            .configuration()
                            .listener()
                            .port(),
                    "the running daemon holds the new listener");

            // The address it left is free, which is the part a restart used to be needed for: the
            // endpoint was closed, not merely reconfigured on paper.
            try (ServerSocket vacated = new ServerSocket(before)) {
                assertEquals(before, vacated.getLocalPort());
            }

            // The second device is told where the first one moved to. That is its own
            // configuration, so its daemon is down while it is written.
            assertEquals(
                    Exit.OK,
                    run(
                                    configB,
                                    "peer",
                                    "add",
                                    "--folder",
                                    rootB.toString(),
                                    "--device",
                                    deviceA,
                                    "--peer-actor",
                                    actorA,
                                    "--address",
                                    "127.0.0.1:" + after,
                                    "--passphrase-file",
                                    passphrase.toString())
                            .exit());
            try (Daemon daemonB = start(configB)) {
                assertTrue(daemonB.peerRuntime().isPresent());
                Files.writeString(rootA.resolve("later.txt"), "carried on the address it moved to");
                await(
                        "the new address is the one it accepts on",
                        () -> content(rootB.resolve("later.txt")).equals("carried on the address it moved to"));
            }

            // An address that cannot be bound leaves the daemon on the one that works. Saving it
            // would cost the listener now and fail again at every start.
            // Bound to the loopback address itself: a wildcard socket would not stop the daemon,
            // since BSD lets a specific address bind over one.
            try (ServerSocket taken = new ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))) {
                var working = daemonA.peerRuntime().orElseThrow();
                Result refused = run(configA, "peer", "listen", "--address", "127.0.0.1:" + taken.getLocalPort());
                assertNotEquals(Exit.OK, refused.exit(), refused.out());
                assertSame(working, daemonA.peerRuntime().orElseThrow(), "an occupied port leaves the runtime intact");
                assertEquals(
                        after,
                        daemonA.peerRuntime()
                                .orElseThrow()
                                .configuration()
                                .listener()
                                .port(),
                        "the address that works is still the one in use");
                assertEquals(
                        "127.0.0.1:" + after,
                        io.fginc.syncr.engine.PeerConfiguration.load(configA)
                                .listener()
                                .address(),
                        "and the one on disk");
            }
        }
    }

    /**
     * The relay verbs on a device whose daemon is up. What is asserted is not only the file: the
     * runtime is a different object afterwards, which is what makes the routing decision the new
     * one rather than the one loaded at the last start.
     */
    @Test
    void theRelayIsConfiguredWhileTheDaemonRuns() throws Exception {
        configA = dir.resolve("config-a");
        Path root = Files.createDirectories(dir.resolve("notes"));
        Path passphrase = Files.writeString(dir.resolve("pass"), PASSPHRASE + "\n", StandardCharsets.UTF_8);
        Result init = run(configA, "peer", "init", root.toString(), "--passphrase-file", passphrase.toString());
        assertEquals(Exit.OK, init.exit(), init.err());
        String repoId = value(init.out(), "repo=([0-9a-f]{32})");
        String peerDevice = "ab".repeat(32);
        approvedPeer(configA, root, peerDevice, repoId);

        try (Daemon daemon = start(configA)) {
            assertTrue(daemon.peerRuntime().isPresent(), "the daemon hosts the P2P root");

            // A credential nobody signed is refused by the daemon, with the reason, and nothing is
            // written: the checks did not stay behind in the command.
            Result unsigned = run(
                    configA,
                    "peer",
                    "relay",
                    "add",
                    "--folder",
                    root.toString(),
                    "--address",
                    "relay.example.org:8443",
                    "--credential",
                    unsignedCredential(repoId, peerDevice).toString(),
                    "--issuer-key",
                    issuerKey());
            assertNotEquals(Exit.OK, unsigned.exit(), unsigned.out());
            assertTrue(unsigned.err().contains("not signed by that issuer key"), unsigned.err());
            assertFalse(RelayConfiguration.exists(configA), "nothing was written");

            // A route the operator did issue, switched off and on and then forgotten, all with the
            // daemon up. The import itself is covered end to end, with a real signature, by
            // PeerDaemonIntegrationTest.
            Path credential = Files.writeString(
                    Files.createDirectories(RelayConfiguration.directory(configA))
                            .resolve("route.credential"),
                    "not a real credential\n");
            new RelayConfiguration(java.util.List.of(new RelayConfiguration.Entry(
                            repoId, "relay.example.org", 8443, "cd".repeat(32), issuer(), "route.credential", true)))
                    .save(configA);

            Result listed = run(configA, "peer", "relay", "list");
            assertTrue(listed.out().contains("[enabled]"), listed.out());

            Object beforeDisable = daemon.peerRuntime().orElseThrow();
            Result disabled = run(configA, "peer", "relay", "disable", "--folder", root.toString());
            assertEquals(Exit.OK, disabled.exit(), disabled.err());
            assertFalse(relay(configA, repoId).enabled(), "the daemon wrote the switch");
            assertNotSame(beforeDisable, daemon.peerRuntime().orElseThrow(), "and rebuilt the runtime around it");

            Result enabled = run(configA, "peer", "relay", "enable", "--folder", root.toString());
            assertEquals(Exit.OK, enabled.exit(), enabled.err());
            assertTrue(relay(configA, repoId).enabled());

            Result removed = run(configA, "peer", "relay", "remove", "--folder", root.toString());
            assertEquals(Exit.OK, removed.exit(), removed.err());
            assertTrue(RelayConfiguration.load(configA).find(repoId).isEmpty(), removed.out());
            assertFalse(Files.exists(credential), "removing a relay deletes its credential");
            assertTrue(daemon.peerRuntime().isPresent(), "and leaves the direct runtime up");
        }
    }

    /**
     * A backend added to a folder the daemon is hosting. Attaching opens the repository, which is
     * why this used to ask for a stopped daemon; the daemon hands the root over for the length of
     * the attach and takes it back, so the folder is still hosted when the command returns.
     */
    @Test
    void aBackendIsAttachedWhileTheDaemonRuns() throws Exception {
        configA = dir.resolve("config-a");
        Path root = Files.createDirectories(dir.resolve("notes"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        Path passphrase = Files.writeString(dir.resolve("pass"), PASSPHRASE + "\n", StandardCharsets.UTF_8);
        Result init = run(configA, "peer", "init", root.toString(), "--passphrase-file", passphrase.toString());
        assertEquals(Exit.OK, init.exit(), init.err());
        String repoId = value(init.out(), "repo=([0-9a-f]{32})");
        approvedPeer(configA, root, "ab".repeat(32), repoId);

        // Named through a symlink, which is how /tmp is reached on macOS. The daemon keys its
        // roots by path, so a folder registered again under its other spelling would be hosted
        // twice, by two sessions over one database.
        Path throughALink = Files.createSymbolicLink(dir.resolve("link-to-notes"), root);

        try (Daemon daemon = start(configA)) {
            assertTrue(daemon.session(root).isPresent(), "the daemon hosts the folder before the attach");
            Result attached = run(
                    configA,
                    "peer",
                    "backend",
                    "--folder",
                    throughALink.toString(),
                    "--backend",
                    "filesystem",
                    "--location",
                    backend.toString(),
                    "--passphrase-file",
                    passphrase.toString());
            assertEquals(Exit.OK, attached.exit(), attached.err());
            assertTrue(attached.out().contains("still hosted by this daemon"), attached.out());
            assertFalse(attached.out().contains(PASSPHRASE), "an attach must not echo a passphrase");

            // The repository is really there, under its own name, and the folder is hosted again.
            await("the repository records reach the backend", () -> {
                try (Stream<Path> published = Files.list(backend)) {
                    return published.anyMatch(
                            path -> path.getFileName().toString().length() > 8);
                } catch (IOException notYet) {
                    return false;
                }
            });
            await("the daemon takes the root back", () -> daemon.session(root).isPresent());
            assertTrue(daemon.peerRuntime().isPresent(), "and the peer runtime comes back with it");
            assertEquals(
                    1,
                    Roots.load(configA).entries().size(),
                    "the folder is registered once, under the name it already had");

            // A change captured after the attach is still published, which is what "still hosted"
            // has to mean to be worth saying.
            Files.writeString(root.resolve("after.txt"), "written once the backend was attached");
            awaitStatus("the folder is still syncing", configA, "local recorded:");
        }
    }

    /**
     * With no daemon running every one of those commands does what it always did, writing the
     * configuration for the next start. Neither path is the special case.
     */
    @Test
    void thePeerConfigurationCommandsStillWorkWithNoDaemonRunning() throws Exception {
        configA = dir.resolve("config-a");
        Path root = Files.createDirectories(dir.resolve("notes"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        Path passphrase = Files.writeString(dir.resolve("pass"), PASSPHRASE + "\n", StandardCharsets.UTF_8);
        Result init = run(configA, "peer", "init", root.toString(), "--passphrase-file", passphrase.toString());
        assertEquals(Exit.OK, init.exit(), init.err());
        String repoId = value(init.out(), "repo=([0-9a-f]{32})");
        String peerDevice = "ab".repeat(32);
        approvedPeer(configA, root, peerDevice, repoId);
        assertTrue(Daemon.connect(configA).isEmpty(), "no daemon runs in this test");

        int port = freePort();
        Result listened = run(configA, "peer", "listen", "--address", "127.0.0.1:" + port);
        assertEquals(Exit.OK, listened.exit(), listened.err());
        assertEquals(
                "127.0.0.1:" + port,
                io.fginc.syncr.engine.PeerConfiguration.load(configA).listener().address());

        Path credential = Files.writeString(
                Files.createDirectories(RelayConfiguration.directory(configA)).resolve("route.credential"),
                "not a real credential\n");
        new RelayConfiguration(java.util.List.of(new RelayConfiguration.Entry(
                        repoId, "relay.example.org", 8443, "cd".repeat(32), issuer(), "route.credential", true)))
                .save(configA);
        assertEquals(
                Exit.OK,
                run(configA, "peer", "relay", "disable", "--folder", root.toString())
                        .exit());
        assertFalse(relay(configA, repoId).enabled());
        assertEquals(
                Exit.OK,
                run(configA, "peer", "relay", "enable", "--folder", root.toString())
                        .exit());
        assertTrue(relay(configA, repoId).enabled());
        assertEquals(
                Exit.OK,
                run(configA, "peer", "relay", "remove", "--folder", root.toString())
                        .exit());
        assertTrue(RelayConfiguration.load(configA).find(repoId).isEmpty());
        assertFalse(Files.exists(credential));

        Result attached = run(
                configA,
                "peer",
                "backend",
                "--folder",
                root.toString(),
                "--backend",
                "filesystem",
                "--location",
                backend.toString(),
                "--passphrase-file",
                passphrase.toString());
        assertEquals(Exit.OK, attached.exit(), attached.err());
        assertTrue(attached.out().contains("registered for the daemon"), attached.out());
        try (Stream<Path> published = Files.list(backend)) {
            assertTrue(published.findAny().isPresent(), "the repository is on the backend");
        }

        Result removed = run(configA, "peer", "remove", "--folder", root.toString());
        assertEquals(Exit.OK, removed.exit(), removed.err());
        assertTrue(
                io.fginc.syncr.engine.PeerConfiguration.load(configA).entries().isEmpty());
    }

    /**
     * What is left when the blanket check is gone. Approving a peer reads the repository and
     * writes the trust store, so it opens both, and both are held by the daemon: the refusal comes
     * from a lock rather than from a rule in the front end that also stopped nine commands which
     * never opened anything. Which lock speaks first is not pinned here — the database usually
     * refuses the state directory, and the trust store refuses when the open slips through — but
     * every one of them names what is held, and none of them is the old blanket sentence.
     */
    @Test
    void approvingAPeerForARootTheDaemonOwnsIsRefusedByALock() throws Exception {
        configA = dir.resolve("config-a");
        Path root = Files.createDirectories(dir.resolve("notes"));
        Path passphrase = Files.writeString(dir.resolve("pass"), PASSPHRASE + "\n", StandardCharsets.UTF_8);
        Result init = run(configA, "peer", "init", root.toString(), "--passphrase-file", passphrase.toString());
        assertEquals(Exit.OK, init.exit(), init.err());
        approvedPeer(configA, root, "ab".repeat(32), value(init.out(), "repo=([0-9a-f]{32})"));

        try (Daemon daemon = start(configA)) {
            assertTrue(daemon.peerRuntime().isPresent(), "the daemon holds the trust store too");
            assertTrue(daemon.session(root).isPresent(), "the daemon owns this root");
            // A real second process, because that is the boundary H2 enforces: two openers inside
            // one JVM share a connection and would prove nothing.
            Process second = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java")
                                    .toString(),
                            "-cp",
                            System.getProperty("java.class.path"),
                            "-Dsyncr.config=" + configA,
                            "io.fginc.syncr.cli.SyncrCli",
                            "peer",
                            "add",
                            "--folder",
                            root.toString(),
                            "--device",
                            "ab".repeat(32),
                            "--peer-actor",
                            "cd".repeat(16),
                            "--passphrase-file",
                            passphrase.toString())
                    .redirectErrorStream(true)
                    .start();
            String said = new String(second.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertNotEquals(0, second.waitFor(), said);
            assertTrue(
                    said.contains("owned by another process")
                            || said.contains("cannot open state at")
                            || said.contains("trust store is already open"),
                    said);
            assertFalse(said.contains("stop the daemon before"), said);
        }
    }

    /** A folder created while a daemon is up is hosted by it, rather than waiting for a restart. */
    @Test
    void aPeerFolderCreatedUnderARunningDaemonIsHostedByIt() throws Exception {
        configA = dir.resolve("config-a");
        Path root = Files.createDirectories(dir.resolve("notes"));
        Path passphrase = Files.writeString(dir.resolve("pass"), PASSPHRASE + "\n", StandardCharsets.UTF_8);
        try (Daemon daemon = start(configA)) {
            Result init = run(configA, "peer", "init", root.toString(), "--passphrase-file", passphrase.toString());
            assertEquals(Exit.OK, init.exit(), init.err());
            assertTrue(init.out().contains("hosting"), init.out());
            await(
                    "the running daemon hosts the new folder",
                    () -> daemon.session(root).isPresent());
        }
    }

    /** One approved peer for a folder, which is what a relay route hangs off. */
    private void approvedPeer(Path configDir, Path root, String peerDevice, String repoId) throws IOException {
        io.fginc.syncr.engine.PeerConfiguration.load(configDir)
                .withEntry(new io.fginc.syncr.engine.PeerConfiguration.Entry(
                        root.toAbsolutePath().normalize(), peerDevice, repoId, "ef".repeat(16), "", 0, true))
                .save(configDir);
    }

    private static RelayConfiguration.Entry relay(Path configDir, String repoId) throws IOException {
        return RelayConfiguration.load(configDir).find(repoId).orElseThrow();
    }

    /** A credential of the right shape that nobody signed, which is what the checks must catch. */
    private Path unsignedCredential(String repoId, String peerDevice) throws Exception {
        String deviceId = value(run(configA, "peer", "identity").out(), "device ([0-9a-f]{64})");
        RelayCredential.Claims claims = new RelayCredential.Claims(
                1,
                "cd".repeat(32),
                "ef".repeat(32),
                "12".repeat(16),
                repoId,
                deviceId,
                peerDevice,
                "34".repeat(16),
                java.time.Instant.now().minusSeconds(10).getEpochSecond(),
                java.time.Instant.now().plusSeconds(600).getEpochSecond(),
                "56".repeat(16));
        Path file = dir.resolve("operator.credential");
        new RelayCredential(claims, new byte[64]).save(file);
        return file;
    }

    private static java.security.PublicKey issuer() throws Exception {
        return java.security.KeyPairGenerator.getInstance("Ed25519")
                .generateKeyPair()
                .getPublic();
    }

    private static String issuerKey() throws Exception {
        return java.util.Base64.getEncoder().encodeToString(issuer().getEncoded());
    }

    /** The invite the first device prints, which carries the address and its identity. */
    private String invite(Path configDir, Path root, Path passphrase, String address) {
        Result shared = run(
                configDir,
                "peer",
                "share",
                root.toString(),
                "--address",
                address,
                "--passphrase-file",
                passphrase.toString());
        assertEquals(Exit.OK, shared.exit(), shared.err());
        return value(shared.out(), "(syncrp1:[A-Za-z0-9_-]+)");
    }

    private static Daemon start(Path configDir) throws IOException {
        Daemon daemon = startDaemon(configDir);
        try {
            // start() answers before the roots are open; every caller here needs them.
            daemon.awaitRootsOpen(java.time.Duration.ofSeconds(30));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return daemon;
    }

    private static Daemon startDaemon(Path configDir) throws IOException {
        return Daemon.start(
                configDir,
                Roots.load(configDir),
                entry -> {
                    try {
                        return entry.passphraseFile().map(file -> {
                            try {
                                return Files.readString(file, StandardCharsets.UTF_8)
                                        .trim()
                                        .toCharArray();
                            } catch (IOException e) {
                                throw new UncheckedIOException(e);
                            }
                        });
                    } catch (RuntimeException e) {
                        return java.util.Optional.empty();
                    }
                },
                RootSession.Listener.NONE);
    }

    private void awaitStatus(String what, Path configDir, String expected) throws InterruptedException {
        await(what, () -> run(configDir, "peer", "status").out().contains(expected));
    }

    private void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + DEADLINE.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(100);
        }
        fail("timed out waiting for " + what + "\nfirst device:\n"
                + run(configA, "peer", "status").out() + "second device:\n"
                + run(configB, "peer", "status").out());
    }

    private static String content(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.readString(file) : "";
        } catch (IOException e) {
            return "";
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String value(String text, String pattern) {
        Matcher matcher = Pattern.compile(pattern).matcher(text);
        assertTrue(matcher.find(), "no " + pattern + " in:\n" + text);
        return matcher.group(1);
    }

    private record Result(int exit, String out, String err) {}

    private static Result run(Path configDir, String... args) {
        System.setProperty("syncr.config", configDir.toString());
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = SyncrCli.commandLine().setOut(new PrintWriter(out)).setErr(new PrintWriter(err));
        int exit = cli.execute(args);
        return new Result(exit, out.toString(), err.toString());
    }
}
