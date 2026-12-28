package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.engine.Verifier;
import io.fginc.syncr.model.RepositoryPath;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Relayed replication between two retained stores (RELAY-01, and the SYN-053 half of RELAY-08).
 *
 * <p>The transfers use the same immutable objects, commit identities and durable progress as a
 * direct route: closing a route is only a transport failure, and the next route resumes from the
 * retained local state instead of capturing anything twice.
 */
@SuppressWarnings("try")
class RelayReplicationTest {
    private static final RepositoryPath NOTE = new RepositoryPath("note.txt");

    @TempDir
    Path dir;

    @BeforeEach
    void supportedFilesystem() {
        Assumptions.assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
    }

    @Test
    void relayedTransfersConvergeBothWaysAndResumeOnAFreshRouteWithoutDuplicateCapture() throws Exception {
        try (RelayPeers peers = new RelayPeers(dir);
                RelayDaemon operator = new RelayDaemon(dir.resolve("operator"))) {
            Files.writeString(peers.rootA.resolve("note.txt"), "captured on the first device");
            assertEquals("LOCAL_COMMITTED", peers.publishA().state());

            peers.connect(operator);
            peers.settle();
            assertEquals("captured on the first device", Files.readString(peers.rootB.resolve("note.txt")));

            Files.writeString(peers.rootB.resolve("note.txt"), "edited on the second device");
            assertEquals("LOCAL_COMMITTED", peers.publishB().state());
            peers.settle();
            assertEquals("edited on the second device", Files.readString(peers.rootA.resolve("note.txt")));

            List<String> identities = RelayPeers.versions(peers.a, NOTE);
            assertEquals(identities, RelayPeers.versions(peers.b, NOTE), "relayed history keeps the same identities");
            assertEquals(1, RelayPeers.heads(peers.a, NOTE).size());
            assertEquals(RelayPeers.heads(peers.a, NOTE), RelayPeers.heads(peers.b, NOTE));
            long receipts = peers.receipts();

            // The route closes the way a relay restart or an idle timeout closes it.
            peers.disconnect();
            Files.writeString(peers.rootA.resolve("note.txt"), "written while the route was down");
            assertEquals("LOCAL_COMMITTED", peers.publishA().state());

            peers.connect(operator);
            peers.settle();
            assertEquals("written while the route was down", Files.readString(peers.rootB.resolve("note.txt")));
            assertEquals(RelayPeers.versions(peers.a, NOTE), RelayPeers.versions(peers.b, NOTE));
            assertEquals(1, RelayPeers.heads(peers.a, NOTE).size());
            assertEquals(
                    identities.size() + 1,
                    RelayPeers.versions(peers.a, NOTE).size(),
                    "one new version, not a re-capture");
            assertEquals("NOTHING_TO_PUBLISH", peers.publishA().state());
            assertEquals("NOTHING_TO_PUBLISH", peers.publishB().state());
            assertTrue(peers.receipts() >= receipts);
            assertTrue(new Verifier(peers.a).verify().ok());
            assertTrue(new Verifier(peers.b).verify().ok());
            peers.disconnect();
        }
    }
}
