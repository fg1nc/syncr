package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.Workspace;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The actor a peer is asked to approve has to be the actor the joined workspace publishes under. */
class PeerEnrollmentTest {
    private static final String PASSPHRASE = "enrollment actor continuity passphrase";

    @TempDir
    Path dir;

    @BeforeEach
    void supportedPlatform() {
        Assumptions.assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
    }

    @Test
    void theEnrolledActorSurvivesTheJoinThatUnlocksTheRepository() throws Exception {
        WireSize size = new WireSize(WireSize.MIN);
        Path first = Files.createDirectories(dir.resolve("first"));
        Path second = Files.createDirectories(dir.resolve("second"));
        try (Workspace host = Workspace.initPeer(first, PASSPHRASE.toCharArray(), size)) {
            String repoId = host.config().repoId().hex();
            byte[] bootstrap = host.provider().getBytes(Workspace.bootstrapKey(host.epoch()), size.b());
            String bootstrapHash = io.fginc.syncr.format.Sha256.hex(io.fginc.syncr.format.Sha256.of(bootstrap));

            PeerEnrollment enrollment = PeerEnrollment.create(second, repoId, size.b(), host.epoch(), bootstrapHash);
            String approved = enrollment.open().actorId();
            assertEquals(approved, PeerEnrollment.load(second).open().actorId(), "the descriptor is durable");
            assertNotEquals(host.actor().hex(), approved);

            // Unlocking must adopt that actor. Minting a replacement here would silently invalidate
            // the grant the other device already approved, and no retry could repair it.
            try (Workspace joined = Workspace.joinPeer(second, PASSPHRASE.toCharArray(), bootstrap, host.fetcher())) {
                assertEquals(approved, joined.actor().hex());
                assertEquals(repoId, joined.config().repoId().hex());
            }
            try (Workspace reopened = Workspace.openPeer(second, PASSPHRASE.toCharArray())) {
                assertEquals(approved, reopened.actor().hex(), "and it survives a restart");
            }
        }
    }
}
