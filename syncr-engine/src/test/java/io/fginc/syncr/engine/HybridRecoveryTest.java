package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Recovering a folder that had two destinations (SYN-050). The server holds the history because
 * something delivered it there, and that something was a root which also served a peer directly.
 * Rebuilding it from the server has to restore both halves, because a recovery that quietly
 * returns a backend-only root looks complete while the other device waits for a peer that no
 * longer serves anything.
 */
class HybridRecoveryTest {
    private static final String PASSPHRASE = "hybrid recovery protected local input";

    @TempDir
    Path dir;

    @BeforeEach
    void retainedStorageIsSupported() {
        Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "retained history requires POSIX file attribute views");
    }

    @Test
    void aRebuiltHybridRootKeepsItsPeerHalfAndItsContent() throws Exception {
        Path root = Files.createDirectories(dir.resolve("notes"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        Identifier repoId;
        Identifier originalActor;
        Config kit;

        try (Workspace ws = Workspace.initPeer(root, PASSPHRASE.toCharArray(), new WireSize(WireSize.MIN))) {
            repoId = ws.config().repoId();
        }
        try (Workspace ws = Workspace.attachBackend(
                root,
                "filesystem",
                Map.of("root", backend.toString()),
                PASSPHRASE.toCharArray(),
                Providers.discover(),
                Credentials.none())) {
            originalActor = ws.actor();
            Files.writeString(root.resolve("note.txt"), "captured before the loss", StandardCharsets.UTF_8);
            assertEquals("LOCAL_COMMITTED", publish(ws).state());
            assertTrue(drain(new BackendDelivery(ws)).complete(), "the server has the history");
            kit = ws.config();
            assertTrue(kit.retained(), "the kit records that this root also served a peer");
        }

        // Both Macs are gone. All that survives is the server, the passphrase and the kit.
        Path rebuilt = dir.resolve("rebuilt");
        try (Workspace ws =
                Workspace.rejoin(rebuilt, kit, PASSPHRASE.toCharArray(), Providers.discover(), Credentials.none())) {
            assertEquals(repoId, ws.config().repoId());
            assertTrue(ws.config().hybrid(), "the rebuilt root still has both destinations");
            assertTrue(ws.retainedStore().isPresent(), "and a local publication boundary to serve from");
            // A restored device is a new writer: reusing the actor would replay a sequence the
            // history already contains.
            assertNotEquals(originalActor, ws.actor());

            new Indexer(ws).poll();
            new Applier(ws).apply();
            assertEquals(
                    "captured before the loss", Files.readString(rebuilt.resolve("note.txt"), StandardCharsets.UTF_8));
        }

        // It opens again as a hybrid root rather than only the first time.
        try (Workspace ws =
                Workspace.open(rebuilt, PASSPHRASE.toCharArray(), Providers.discover(), Credentials.none())) {
            assertTrue(ws.config().hybrid());
            assertTrue(ws.retainedStore().isPresent());
            assertTrue(new Verifier(ws).verify().ok());
        }
    }

    @Test
    void aBackendOnlyRootIsStillRebuiltWithoutARetainedHalf() throws Exception {
        Path root = Files.createDirectories(dir.resolve("plain"));
        Path backend = Files.createDirectories(dir.resolve("plain-backend"));
        Config kit;
        try (Workspace ws = Workspace.init(
                root,
                "filesystem",
                Map.of("root", backend.toString()),
                PASSPHRASE.toCharArray(),
                new WireSize(WireSize.MIN),
                Providers.discover())) {
            Files.writeString(root.resolve("note.txt"), "no peer ever saw this", StandardCharsets.UTF_8);
            assertEquals("PUBLISHED", publish(ws).state());
            kit = ws.config();
            assertFalse(kit.retained());
        }
        Path rebuilt = dir.resolve("plain-rebuilt");
        try (Workspace ws =
                Workspace.rejoin(rebuilt, kit, PASSPHRASE.toCharArray(), Providers.discover(), Credentials.none())) {
            // Recovery restores what the root was, and this one never retained anything.
            assertFalse(ws.config().hybrid());
            assertTrue(ws.retainedStore().isEmpty());
        }
    }

    private static Publisher.Outcome publish(Workspace ws) throws IOException {
        return new Publisher(ws).publish(Scanner.HashPolicy.ALL);
    }

    private static BackendDelivery.Status drain(BackendDelivery delivery) {
        BackendDelivery.Status status = delivery.status();
        for (int i = 0; i < 16 && !status.complete(); i++) {
            status = delivery.deliver();
        }
        return status;
    }

    @SuppressWarnings("unused")
    private static void deleteTree(Path path) throws IOException {
        try (Stream<Path> walk = Files.walk(path)) {
            walk.sorted(Comparator.reverseOrder()).forEach(entry -> {
                try {
                    Files.deleteIfExists(entry);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        }
    }
}
