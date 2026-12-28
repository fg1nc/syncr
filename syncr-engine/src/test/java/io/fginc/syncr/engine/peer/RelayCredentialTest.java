package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** RELAY.md section 2.3: the exact credential object, its canonical bytes and its protection. */
class RelayCredentialTest {
    @TempDir
    Path dir;

    private static final String RELAY = "11".repeat(32);
    private static final String ISSUER = "22".repeat(32);
    private static final String PAIR = "33".repeat(16);
    private static final String REPO = "44".repeat(16);
    private static final String DEVICE = "55".repeat(32);
    private static final String PEER = "66".repeat(32);
    private static final String CREDENTIAL = "77".repeat(16);
    private static final String KEY = "88".repeat(16);
    private static final String SIGNATURE = "99".repeat(64);

    private static RelayCredential.Claims claims() {
        return new RelayCredential.Claims(1, RELAY, ISSUER, PAIR, REPO, DEVICE, PEER, CREDENTIAL, 1000, 2000, KEY);
    }

    private static RelayCredential credential() {
        return new RelayCredential(claims(), java.util.HexFormat.of().parseHex(SIGNATURE));
    }

    @Test
    void canonicalEncodingIsTheSignedByteVector() {
        String expected = "{\"claims\":{\"v\":1,\"relayId\":\"" + RELAY + "\",\"issuerId\":\"" + ISSUER
                + "\",\"pairId\":\"" + PAIR + "\",\"repoId\":\"" + REPO + "\",\"deviceId\":\"" + DEVICE
                + "\",\"peerDeviceId\":\"" + PEER + "\",\"credentialId\":\"" + CREDENTIAL
                + "\",\"notBefore\":\"1000\",\"expiresAt\":\"2000\",\"keyId\":\"" + KEY + "\"},\"signature\":\""
                + SIGNATURE + "\"}";
        assertEquals(expected, new String(credential().encoded(), StandardCharsets.UTF_8));
        // The issuer signs the claims alone, length-prefixed under its own domain.
        byte[] signed = credential().signedMessage();
        String domain = "syncr/relay/v1/credential";
        assertEquals(domain, new String(signed, 0, domain.length(), StandardCharsets.US_ASCII));
        int length = java.nio.ByteBuffer.wrap(signed, domain.length(), 4).getInt();
        assertEquals(signed.length - domain.length() - 4, length);
        assertTrue(new String(signed, domain.length() + 4, length, StandardCharsets.UTF_8).startsWith("{\"v\":1,"));
    }

    @Test
    void parsingRoundTripsAndRejectsEverythingOutsideTheSchema() throws Exception {
        assertEquals(credential(), RelayCredential.parse(credential().encoded()));
        String valid = new String(credential().encoded(), StandardCharsets.UTF_8);
        for (String broken : java.util.List.of(
                valid.replace("\"v\":1", "\"v\":1,\"extra\":\"00\""),
                valid.replace(",\"keyId\":\"" + KEY + "\"", ""),
                valid.replace("\"v\":1", "\"v\":2"),
                valid.replace("\"v\":1", "\"v\":1.0"),
                valid.replace("\"notBefore\":\"1000\"", "\"notBefore\":1000"),
                valid.replace("\"expiresAt\":\"2000\"", "\"expiresAt\":\"1000\""),
                valid.replace("\"repoId\":\"" + REPO + "\"", "\"repoId\":\"" + REPO + "ff\""),
                valid.replace("\"signature\":\"" + SIGNATURE + "\"", "\"signature\":\"00\""),
                valid.replace("\"peerDeviceId\":\"" + PEER + "\"", "\"peerDeviceId\":\"" + DEVICE + "\""),
                "{\"signature\":\"" + SIGNATURE + "\",\"claims\":{}}",
                valid + "{}")) {
            RelayException failure = assertThrows(
                    RelayException.class, () -> RelayCredential.parse(broken.getBytes(StandardCharsets.UTF_8)));
            assertFalse(failure.retryable());
        }
    }

    @Test
    void issuerSignatureIsVerifiedAgainstThePinnedKey() throws Exception {
        RelayFixture fixture = new RelayFixture(dir.resolve("operator"));
        RelayCredential issued = fixture.credential(REPO, DEVICE, PEER);
        assertTrue(issued.verify(fixture.issuer.getPublic()));
        assertTrue(issued.current(Instant.now()));
        assertFalse(issued.verify(
                KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic()));
        RelayCredential.Claims altered = issued.claims();
        RelayCredential tampered = new RelayCredential(
                new RelayCredential.Claims(
                        1,
                        altered.relayId(),
                        altered.issuerId(),
                        altered.pairId(),
                        altered.repoId(),
                        altered.deviceId(),
                        altered.peerDeviceId(),
                        altered.credentialId(),
                        altered.notBefore(),
                        altered.expiresAt() + 1,
                        altered.keyId()),
                issued.signature());
        assertFalse(tampered.verify(fixture.issuer.getPublic()));
    }

    @Test
    void storedCredentialsAreOwnerOnlyAndNeverAppearInDiagnostics() throws Exception {
        Path file = dir.resolve("state").resolve("device.credential");
        credential().save(file);
        assertEquals(credential(), RelayCredential.load(file));
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertEquals(
                    "rw-------",
                    java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        }
        String text = credential().toString() + " " + credential().claims().toString();
        assertFalse(text.contains(SIGNATURE), "a signature must never reach a diagnostic");
        assertEquals("RelayCredential[redacted]", credential().toString());

        Path link = dir.resolve("link.credential");
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createSymbolicLink(link, file);
            assertThrows(RelayException.class, () -> RelayCredential.load(link));
        }
        assertThrows(RelayException.class, () -> RelayCredential.load(dir.resolve("absent.credential")));
        Path big = dir.resolve("big.credential");
        Files.write(big, new byte[20_000]);
        assertThrows(RelayException.class, () -> RelayCredential.load(big));
    }
}
