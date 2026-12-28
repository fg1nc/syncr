package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.engine.Verifier;
import io.fginc.syncr.model.RepositoryPath;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A relay that changes the bytes it was trusted to copy (RELAY-06), and what that costs the
 * repositories on either side of it.
 *
 * <p>Each case establishes an authenticated relayed session first, so the mutation lands on a live
 * route rather than on a handshake: the question is not only whether the inner authentication
 * notices, but whether a noticed tamper can advance object or receipt progress. It cannot, and the
 * commit the hostile relay refused to carry crosses the next honest route with the identity it
 * already had.
 */
@SuppressWarnings("try")
class RelayTamperTest {
    private static final RepositoryPath CARRIED = new RepositoryPath("carried.txt");
    private static final RepositoryPath REFUSED = new RepositoryPath("refused.txt");

    @TempDir
    Path dir;

    @BeforeEach
    void supportedFilesystem() {
        Assumptions.assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
    }

    @ParameterizedTest
    @EnumSource(RelaySplice.Tamper.class)
    void aRelayThatChangesTheStreamAdvancesNothingAndLosesTheRouteInstead(RelaySplice.Tamper tamper) throws Exception {
        try (RelayPeers peers = new RelayPeers(dir.resolve(tamper.name().toLowerCase(java.util.Locale.ROOT)));
                RelayDaemon operator = new RelayDaemon(dir.resolve("operator"))) {
            Files.writeString(peers.rootA.resolve("carried.txt"), "carried while the relay behaved");
            assertEquals("LOCAL_COMMITTED", peers.publishA().state());
            peers.connect(operator, RelaySplice::new);
            peers.settle();
            assertEquals("carried while the relay behaved", Files.readString(peers.rootB.resolve("carried.txt")));

            List<String> carriedOnA = RelayPeers.versions(peers.a, CARRIED);
            List<String> carriedOnB = RelayPeers.versions(peers.b, CARRIED);
            long receipts = peers.receipts();

            // The same route, the same session, and from here a relay that does not copy faithfully.
            // The tampered direction is the one carrying the new object to the second device.
            Files.writeString(peers.rootA.resolve("refused.txt"), "written while the relay was hostile");
            assertEquals("LOCAL_COMMITTED", peers.publishA().state());
            peers.splice().arm(tamper);
            assertThrows(IOException.class, peers::settle, "the inner peer session must not accept the change");

            // Nothing crossed: no file, no version, no receipt, and both stores still verify.
            assertFalse(Files.exists(peers.rootB.resolve("refused.txt")));
            assertTrue(RelayPeers.absent(peers.b, REFUSED), "the refused commit left no version behind");
            assertEquals(carriedOnA, RelayPeers.versions(peers.a, CARRIED));
            assertEquals(carriedOnB, RelayPeers.versions(peers.b, CARRIED));
            assertEquals(receipts, peers.receipts());
            assertTrue(new Verifier(peers.a).verify().ok());
            assertTrue(new Verifier(peers.b).verify().ok());

            // An honest route afterwards carries the same commit, with the identity B gave it.
            peers.disconnect();
            peers.connect(operator);
            peers.settle();
            assertEquals("written while the relay was hostile", Files.readString(peers.rootB.resolve("refused.txt")));
            assertEquals(RelayPeers.versions(peers.a, REFUSED), RelayPeers.versions(peers.b, REFUSED));
            assertEquals(1, RelayPeers.heads(peers.b, REFUSED).size());
            assertEquals("NOTHING_TO_PUBLISH", peers.publishA().state());
            assertEquals("NOTHING_TO_PUBLISH", peers.publishB().state());
        }
    }

    @Test
    void aRelayThatKeepsEveryByteItCarriesStillLearnsNoNameOrContent() throws Exception {
        String content = "sensitive plaintext the relay operator must never read";
        try (RelayPeers peers = new RelayPeers(dir.resolve("capture"));
                RelayDaemon operator = new RelayDaemon(dir.resolve("operator"))) {
            Files.writeString(peers.rootA.resolve("salary-review-2026.txt"), content);
            assertEquals("LOCAL_COMMITTED", peers.publishA().state());
            peers.connect(operator, RelaySplice::new);
            peers.settle();
            assertEquals(content, Files.readString(peers.rootB.resolve("salary-review-2026.txt")));

            // The relay kept a copy of the whole route. It is the peers' own TLS connection.
            String seen = new String(peers.splice().captured(), java.nio.charset.StandardCharsets.ISO_8859_1);
            assertTrue(seen.length() > content.length(), "the relay did carry the transfer: " + seen.length());
            assertFalse(seen.contains(content), "the payload is not in what the relay carried");
            assertFalse(seen.contains("salary-review-2026"), "nor is the filename");
            assertFalse(seen.contains(peers.repoId), "nor is the repository identifier");
        }
    }

    @Test
    void aRelayThatDropsTheRouteWithoutAProtocolCloseLosesNoCommittedWork() throws Exception {
        try (RelayPeers peers = new RelayPeers(dir.resolve("reset"));
                RelayDaemon operator = new RelayDaemon(dir.resolve("operator"))) {
            peers.connect(operator, RelaySplice::new);
            Files.writeString(peers.rootA.resolve("carried.txt"), "committed before the route died");
            assertEquals("LOCAL_COMMITTED", peers.publishA().state());

            // Not a close: a reset, which is what a crashed process' socket sends.
            peers.splice().reset();
            assertThrows(IOException.class, peers::settle);
            assertFalse(Files.exists(peers.rootB.resolve("carried.txt")));

            peers.disconnect();
            peers.connect(operator);
            peers.settle();
            assertEquals("committed before the route died", Files.readString(peers.rootB.resolve("carried.txt")));
            assertEquals(RelayPeers.versions(peers.a, CARRIED), RelayPeers.versions(peers.b, CARRIED));
            assertEquals(1, RelayPeers.heads(peers.b, CARRIED).size());
            assertEquals("NOTHING_TO_PUBLISH", peers.publishA().state());
            assertTrue(new Verifier(peers.b).verify().ok());
        }
    }
}
