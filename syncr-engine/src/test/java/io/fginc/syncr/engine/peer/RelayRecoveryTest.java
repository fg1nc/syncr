package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.engine.Conflicts;
import io.fginc.syncr.engine.Verifier;
import io.fginc.syncr.model.RepositoryPath;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Recovery across a relay that goes away (RELAY-08).
 *
 * <p>A route is transport, so losing one costs a transfer and never a commit: the work published
 * before the relay died keeps its object identities, the next route resumes from the retained
 * stores rather than capturing anything again, and concurrent edits made while no relay existed
 * still become the same two-sided conflict a direct route would have produced.
 */
@SuppressWarnings("try")
class RelayRecoveryTest {
    private static final RepositoryPath NOTE = new RepositoryPath("note.txt");
    private static final RepositoryPath LATE = new RepositoryPath("late.txt");

    @TempDir
    Path dir;

    @BeforeEach
    void supportedFilesystem() {
        Assumptions.assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
    }

    @Test
    void aRelayThatStopsMidTransferCostsTheRouteAndNotTheCommit() throws Exception {
        try (RelayPeers peers = new RelayPeers(dir.resolve("restart"))) {
            Files.writeString(peers.rootA.resolve("note.txt"), "carried before the relay stopped");
            assertEquals("LOCAL_COMMITTED", peers.publishA().state());

            List<String> identities;
            long receipts;
            try (RelayDaemon operator = new RelayDaemon(dir.resolve("operator-one"))) {
                peers.connect(operator);
                peers.settle();
                assertEquals("carried before the relay stopped", Files.readString(peers.rootB.resolve("note.txt")));
                identities = RelayPeers.versions(peers.a, NOTE);
                receipts = peers.receipts();

                // Published, then the relay process stops with the session still open.
                Files.writeString(peers.rootA.resolve("late.txt"), "published while the relay was up");
                assertEquals("LOCAL_COMMITTED", peers.publishA().state());
                operator.close();
                assertThrows(IOException.class, peers::settle, "the route dies with the relay");
            }
            assertTrue(RelayPeers.absent(peers.b, LATE), "the undelivered commit is owed, not applied");
            assertFalse(Files.exists(peers.rootB.resolve("late.txt")));

            // A replacement deployment: its own endpoint key, its own credentials, no memory of the
            // registrations, tokens or route generations the old process handed out.
            peers.disconnect();
            try (RelayDaemon replacement = new RelayDaemon(dir.resolve("operator-two"))) {
                peers.connect(replacement);
                peers.settle();
                assertEquals("published while the relay was up", Files.readString(peers.rootB.resolve("late.txt")));
                assertEquals(RelayPeers.versions(peers.a, LATE), RelayPeers.versions(peers.b, LATE));
                assertEquals(1, RelayPeers.heads(peers.b, LATE).size());
                assertEquals(identities, RelayPeers.versions(peers.a, NOTE), "no version was rewritten");
                assertEquals(identities, RelayPeers.versions(peers.b, NOTE));
                assertEquals("NOTHING_TO_PUBLISH", peers.publishA().state(), "nothing was captured twice");
                assertEquals("NOTHING_TO_PUBLISH", peers.publishB().state());
                assertTrue(peers.receipts() >= receipts, "durable progress does not go backwards");
                assertTrue(new Verifier(peers.a).verify().ok());
                assertTrue(new Verifier(peers.b).verify().ok());
            }
        }
    }

    @Test
    void concurrentEditsAcrossARelayOutageStillBecomeTheSameTwoSidedConflict() throws Exception {
        try (RelayPeers peers = new RelayPeers(dir.resolve("conflict"))) {
            Files.writeString(peers.rootA.resolve("note.txt"), "agreed before the outage");
            assertEquals("LOCAL_COMMITTED", peers.publishA().state());
            try (RelayDaemon operator = new RelayDaemon(dir.resolve("operator-one"))) {
                peers.connect(operator);
                peers.settle();
                assertEquals("agreed before the outage", Files.readString(peers.rootB.resolve("note.txt")));
                peers.disconnect();
            }

            // No relay exists now, and both devices edit the same path.
            Files.writeString(peers.rootA.resolve("note.txt"), "edited on the first device");
            Files.writeString(peers.rootB.resolve("note.txt"), "edited on the second device");
            assertEquals("LOCAL_COMMITTED", peers.publishA().state());
            assertEquals("LOCAL_COMMITTED", peers.publishB().state());

            try (RelayDaemon replacement = new RelayDaemon(dir.resolve("operator-two"))) {
                peers.connect(replacement);
                peers.settle();

                Set<String> onA = Set.copyOf(RelayPeers.heads(peers.a, NOTE));
                Set<String> onB = Set.copyOf(RelayPeers.heads(peers.b, NOTE));
                assertEquals(2, onA.size(), "concurrent edits stay two sides: " + onA);
                assertEquals(onA, onB, "both devices see the same two sides");
                assertEquals(2, new Conflicts(peers.a).list().getFirst().sides().size());
                assertEquals(2, new Conflicts(peers.b).list().getFirst().sides().size());
                assertEquals(1, conflictCopies(peers.rootA).size(), "one conflict copy beside the path");
                assertEquals(1, conflictCopies(peers.rootB).size());
                assertEquals(
                        Files.readString(peers.rootA.resolve("note.txt")),
                        Files.readString(peers.rootB.resolve("note.txt")),
                        "which side sits at the path is decided by identity, not by route");
                assertEquals("NOTHING_TO_PUBLISH", peers.publishA().state(), "a conflict copy is not a new path");
                assertEquals("NOTHING_TO_PUBLISH", peers.publishB().state());
                assertTrue(new Verifier(peers.a).verify().ok());
                assertTrue(new Verifier(peers.b).verify().ok());
            }
        }
    }

    private static List<Path> conflictCopies(Path root) throws IOException {
        try (Stream<Path> files = Files.list(root)) {
            return files.filter(path -> path.getFileName().toString().contains(".syncr-conflict-"))
                    .toList();
        }
    }
}
