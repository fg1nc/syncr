package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * One folder with two destinations (SYN-050). A root that keeps retained history for peers can
 * also publish the same commits to a backend, which is what makes a folder reachable when the
 * other device is asleep.
 *
 * <p>What is being checked is not that two copies exist but that they are one history: the same
 * repository id, the same commit objects under the same names, no second actor for the backend
 * route, and a third client that restores the folder from the backend alone.
 */
class HybridPublicationTest {
    private static final String PASSPHRASE = "hybrid publication protected local input";

    @TempDir
    Path dir;

    @BeforeEach
    void retainedStorageIsSupported() {
        Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "retained history requires POSIX file attribute views");
    }

    @Test
    void aPeerRootGainsABackendAndPublishesTheSameHistoryToIt() throws Exception {
        Path root = Files.createDirectories(dir.resolve("notes"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        Identifier repoId;
        Identifier actor;

        try (Workspace ws = Workspace.initPeer(root, PASSPHRASE.toCharArray(), new WireSize(WireSize.MIN))) {
            repoId = ws.config().repoId();
            actor = ws.actor();
            Files.writeString(root.resolve("note.txt"), "written before the backend existed", StandardCharsets.UTF_8);
            assertEquals("LOCAL_COMMITTED", publish(ws).state());
            assertTrue(ws.retainedStore().isPresent());
        }

        try (Workspace ws = Workspace.attachBackend(
                root,
                "filesystem",
                Map.of("root", backend.toString()),
                PASSPHRASE.toCharArray(),
                Providers.discover(),
                Credentials.none())) {
            // The same repository and the same actor: a second destination is not a second root.
            assertEquals(repoId, ws.config().repoId());
            assertEquals(actor, ws.actor());
            assertTrue(ws.config().hybrid());
            assertTrue(ws.retainedStore().isPresent(), "the peer route survives the attachment");

            BackendDelivery delivery = new BackendDelivery(ws);
            assertTrue(delivery.status().pending() > 0, "history captured before the attachment is owed");
            BackendDelivery.Status done = drain(delivery);
            assertTrue(done.complete(), done.toString());

            // An edit after the attachment reaches the retained store first and the backend after.
            Files.writeString(root.resolve("note.txt"), "written with both destinations", StandardCharsets.UTF_8);
            assertEquals("LOCAL_COMMITTED", publish(ws).state());
            assertTrue(new BackendDelivery(ws).status().pending() > 0, "the new commit is owed to the backend");
            assertTrue(drain(new BackendDelivery(ws)).complete());
        }

        // A client that has never met either device restores the folder from the backend alone.
        Path restored = Files.createDirectories(dir.resolve("restored"));
        try (Workspace ws = Workspace.connect(
                restored,
                "filesystem",
                Map.of("root", backend.toString()),
                repoId,
                PASSPHRASE.toCharArray(),
                Providers.discover())) {
            new Indexer(ws).poll();
            new Applier(ws).apply();
            assertEquals(
                    "written with both destinations",
                    Files.readString(restored.resolve("note.txt"), StandardCharsets.UTF_8));
            assertTrue(new Verifier(ws).verify().ok());
        }
    }

    @Test
    void aBackendOutageLeavesTheWorkOwedRatherThanLost() throws Exception {
        Path root = Files.createDirectories(dir.resolve("notes"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        try (Workspace ws = Workspace.initPeer(root, PASSPHRASE.toCharArray(), new WireSize(WireSize.MIN))) {
            Files.writeString(root.resolve("note.txt"), "first", StandardCharsets.UTF_8);
            publish(ws);
        }
        try (Workspace ws = Workspace.attachBackend(
                root,
                "filesystem",
                Map.of("root", backend.toString()),
                PASSPHRASE.toCharArray(),
                Providers.discover(),
                Credentials.none())) {
            assertTrue(drain(new BackendDelivery(ws)).complete());

            // The backend goes away, the way an unmounted disk or a withdrawn account does.
            Path location = backend.resolve(ws.config().repoId().encoded());
            Files.setPosixFilePermissions(
                    location, java.nio.file.attribute.PosixFilePermissions.fromString("---------"));
            Assumptions.assumeFalse(Files.isReadable(location), "this user bypasses file permissions");

            Files.writeString(root.resolve("note.txt"), "second", StandardCharsets.UTF_8);
            // Capture and retention are unaffected: that is the whole point of two destinations.
            assertEquals("LOCAL_COMMITTED", publish(ws).state());

            BackendDelivery.Status blocked = new BackendDelivery(ws).deliver();
            assertTrue(blocked.pending() > 0, blocked.toString());
            assertTrue(blocked.detail().contains("deferred"), blocked.detail());

            Files.setPosixFilePermissions(
                    location, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            BackendDelivery.Status recovered = drain(new BackendDelivery(ws));
            assertTrue(recovered.complete(), recovered.toString());
            // Nothing was lost while the backend was away: the owed commit went up afterwards.
            assertTrue(recovered.delivered() >= 2, recovered.toString());
        }
    }

    /**
     * Everything a hybrid root does with its own history has to work before delivery has caught up,
     * and while the backend is unreachable. A checkpoint is the case that reads back what it just
     * wrote, so it is the one that notices if the read went to the wrong destination.
     */
    @Test
    void aCheckpointIsWrittenFromRetainedHistoryBeforeTheBackendHasAnything() throws Exception {
        Path root = Files.createDirectories(dir.resolve("notes"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        try (Workspace ws = Workspace.initPeer(root, PASSPHRASE.toCharArray(), new WireSize(WireSize.MIN))) {
            Files.writeString(root.resolve("note.txt"), "before any delivery", StandardCharsets.UTF_8);
            publish(ws);
        }
        try (Workspace ws = Workspace.attachBackend(
                root,
                "filesystem",
                Map.of("root", backend.toString()),
                PASSPHRASE.toCharArray(),
                Providers.discover(),
                Credentials.none())) {
            assertTrue(new BackendDelivery(ws).status().pending() > 0, "nothing has been delivered yet");
            assertTrue(new Checkpoints(ws).write().isPresent(), "the checkpoint was written");
            // And it is itself something the backend is owed, rather than a local-only artefact.
            assertTrue(drain(new BackendDelivery(ws)).complete());
        }
    }

    @Test
    void aRootThatAlreadyPublishesToABackendIsRefusedASecondOne() throws Exception {
        Path root = Files.createDirectories(dir.resolve("notes"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        try (Workspace ws = Workspace.init(
                root,
                "filesystem",
                Map.of("root", backend.toString()),
                PASSPHRASE.toCharArray(),
                new WireSize(WireSize.MIN),
                Providers.discover())) {
            assertFalse(ws.config().hybrid());
        }
        EngineException refused = assertThrows(
                EngineException.class,
                () -> Workspace.attachBackend(
                        root,
                        "filesystem",
                        Map.of("root", dir.resolve("other").toString()),
                        PASSPHRASE.toCharArray(),
                        Providers.discover(),
                        Credentials.none()));
        assertTrue(refused.getMessage().contains("already publishes"), refused.getMessage());
    }

    @Test
    void attachingWhereAnotherRepositoryLivesIsRefused() throws Exception {
        Path mine = Files.createDirectories(dir.resolve("mine"));
        Path theirs = Files.createDirectories(dir.resolve("theirs"));
        Path backend = Files.createDirectories(dir.resolve("shared-backend"));

        Identifier occupant;
        try (Workspace other = Workspace.init(
                theirs,
                "filesystem",
                Map.of("root", backend.toString()),
                PASSPHRASE.toCharArray(),
                new WireSize(WireSize.MIN),
                Providers.discover())) {
            occupant = other.config().repoId();
        }

        Identifier repoId;
        try (Workspace ws = Workspace.initPeer(mine, PASSPHRASE.toCharArray(), new WireSize(WireSize.MIN))) {
            repoId = ws.config().repoId();
            assertNotEquals(occupant, repoId);
        }

        // A location is scoped by repository id, so this needs someone else's repository sitting
        // exactly where this one would go: a reused path, a restored backup, a mistyped id. The
        // second device of a pair finds its own repository there and may attach; this must not.
        copyTree(backend.resolve(occupant.encoded()), backend.resolve(repoId.encoded()));
        EngineException refused = assertThrows(
                EngineException.class,
                () -> Workspace.attachBackend(
                        mine,
                        "filesystem",
                        Map.of("root", backend.toString()),
                        PASSPHRASE.toCharArray(),
                        Providers.discover(),
                        Credentials.none()));
        assertTrue(refused.getMessage().contains("refusing"), refused.getMessage());
        assertTrue(refused.getMessage().contains(occupant.toString()), refused.getMessage());
        assertFalse(Config.loadReadOnly(mine).hasBackend(), "and the root is left as it was");
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (java.util.stream.Stream<Path> walk = Files.walk(from)) {
            for (Path source : walk.toList()) {
                Path target = to.resolve(from.relativize(source).toString());
                if (Files.isDirectory(source)) Files.createDirectories(target);
                else {
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target);
                }
            }
        }
    }

    private static Publisher.Outcome publish(Workspace ws) throws IOException {
        return new Publisher(ws).publish(Scanner.HashPolicy.ALL);
    }

    /** Delivery is bounded per pass, so a caller drains it; sixteen passes is far more than these tests need. */
    private static BackendDelivery.Status drain(BackendDelivery delivery) {
        BackendDelivery.Status status = delivery.status();
        for (int i = 0; i < 16 && !status.complete(); i++) {
            status = delivery.deliver();
        }
        return status;
    }
}
