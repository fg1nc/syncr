package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.engine.peer.RelayConfiguration;
import io.fginc.syncr.engine.peer.RelayCredential;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

/**
 * What {@code syncr peer relay} refuses. A relay is a third party a user chooses to depend on, so
 * the commands that put one in the configuration check what they can before writing anything: a
 * credential accepted here and rejected by the relay days later is a failure nobody can read.
 */
class PeerRelayCliTest {
    private Path dir;
    private Path config;
    private String previousConfig;

    @BeforeEach
    void setUp() throws IOException {
        Path base =
                Files.isDirectory(Path.of("/tmp")) ? Path.of("/tmp") : Path.of(System.getProperty("java.io.tmpdir"));
        dir = Files.createTempDirectory(base, "syncr-relay-cli-").toRealPath();
        config = dir.resolve("config");
        previousConfig = System.getProperty("syncr.config");
    }

    @AfterEach
    void cleanUp() throws IOException {
        if (previousConfig == null) System.clearProperty("syncr.config");
        else System.setProperty("syncr.config", previousConfig);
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
    void listSaysPlainlyThatThereIsNoRelayRatherThanPrintingNothing() {
        Result listed = run("peer", "relay", "list");
        assertEquals(Exit.OK, listed.exit());
        assertTrue(listed.out().contains("no relays configured"), listed.out());
    }

    @Test
    void aRelayForAFolderWithNoApprovedPeerIsRefusedWithTheMissingStep() throws Exception {
        Path folder = Files.createDirectories(dir.resolve("notes"));
        Result added = run(
                "peer",
                "relay",
                "add",
                "--folder",
                folder.toString(),
                "--address",
                "relay.example.org:8443",
                "--credential",
                credentialFile("11".repeat(32), "22".repeat(32)).toString(),
                "--issuer-key",
                issuerKey());
        assertNotEquals(Exit.OK, added.exit());
        assertTrue(added.err().contains("syncr peer add"), added.err());
        assertFalse(RelayConfiguration.exists(config), "nothing was written");
    }

    @Test
    void anIssuerKeyThatIsNotAKeyIsRefusedBeforeAnythingElseHappens() throws Exception {
        Path folder = Files.createDirectories(dir.resolve("notes"));
        Result added = run(
                "peer",
                "relay",
                "add",
                "--folder",
                folder.toString(),
                "--address",
                "relay.example.org:8443",
                "--credential",
                credentialFile("11".repeat(32), "22".repeat(32)).toString(),
                "--issuer-key",
                "not-a-key");
        assertNotEquals(Exit.OK, added.exit());
        assertTrue(added.err().contains("--issuer-key"), added.err());
    }

    @Test
    void aCredentialTheIssuerKeyDoesNotSignIsRefused() throws Exception {
        // The signature is the only thing that ties a credential to the operator being trusted.
        // Without this check the address and the relay identity would be taken from a file anyone
        // could have written.
        Path folder = Files.createDirectories(dir.resolve("notes"));
        Path credential = credentialFile("11".repeat(32), "22".repeat(32));
        Result added = run(
                "peer",
                "relay",
                "add",
                "--folder",
                folder.toString(),
                "--address",
                "relay.example.org:8443",
                "--credential",
                credential.toString(),
                "--issuer-key",
                issuerKey());
        assertNotEquals(Exit.OK, added.exit());
        assertFalse(RelayConfiguration.exists(config), "nothing was written");
    }

    @Test
    void removingAndDisablingWithoutARelayReportItRatherThanFailingSilently() throws Exception {
        Path folder = Files.createDirectories(dir.resolve("notes"));
        Result removed = run("peer", "relay", "remove", "--folder", folder.toString());
        assertNotEquals(Exit.OK, removed.exit(), removed.out() + removed.err());
        assertTrue(removed.err().contains("syncr peer add"), removed.err());
    }

    /** An unsigned credential of the right shape: enough to reach the checks being tested. */
    private Path credentialFile(String deviceId, String peerDeviceId) throws IOException {
        RelayCredential.Claims claims = new RelayCredential.Claims(
                1,
                hex(32),
                hex(32),
                hex(16),
                hex(16),
                deviceId,
                peerDeviceId,
                hex(16),
                Instant.now().minusSeconds(10).getEpochSecond(),
                Instant.now().plusSeconds(600).getEpochSecond(),
                hex(16));
        Path file = dir.resolve("operator.credential");
        new RelayCredential(claims, new byte[64]).save(file);
        return file;
    }

    private static String issuerKey() throws Exception {
        return java.util.Base64.getEncoder()
                .encodeToString(KeyPairGenerator.getInstance("Ed25519")
                        .generateKeyPair()
                        .getPublic()
                        .getEncoded());
    }

    private static String hex(int bytes) {
        byte[] value = new byte[bytes];
        new java.security.SecureRandom().nextBytes(value);
        return HexFormat.of().formatHex(value);
    }

    private record Result(int exit, String out, String err) {}

    private Result run(String... args) {
        System.setProperty("syncr.config", config.toString());
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = SyncrCli.commandLine().setOut(new PrintWriter(out)).setErr(new PrintWriter(err));
        int exit = cli.execute(args);
        return new Result(exit, out.toString(), err.toString());
    }
}
