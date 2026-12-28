package io.fginc.syncr.storage.sftp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.ServerTrust;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Trust on first use, which is the one moment the strict verifier can be
 * answered rather than obeyed: a person is shown the key a server offers and
 * says yes. These tests are about what that yes is allowed to write, and —
 * more importantly — what it must refuse to write.
 */
class HostKeysTest {

    private static Path dir;
    private static SftpTestServer server;

    @BeforeAll
    static void startServer() throws Exception {
        dir = Files.createTempDirectory("syncr-sftp-trust");
        server = SftpTestServer.start(dir, null);
    }

    @AfterAll
    static void stopServer() {
        server.close();
    }

    private static Credentials password() {
        return Credentials.of(Map.of(SftpStorageProviderFactory.PASSWORD, SftpTestServer.PASSWORD));
    }

    /** The server's configuration pointed at a fresh, empty known-hosts file. */
    private static Map<String, String> unknownHost(String name) throws IOException {
        Map<String, String> config = new HashMap<>(server.config("/" + name));
        config.put(
                SftpStorageProviderFactory.KNOWN_HOSTS,
                Files.writeString(dir.resolve(name + "_known_hosts"), "").toString());
        return config;
    }

    @Test
    void probeReportsTheKeyOnOfferWithoutTrustingIt() throws IOException {
        Map<String, String> config = unknownHost("probe");
        ServerTrust.Offer offer = new SftpStorageProviderFactory().probe(config);

        assertEquals(ServerTrust.Status.UNKNOWN, offer.status());
        assertEquals("127.0.0.1", offer.host());
        assertEquals(server.port(), offer.port());
        assertTrue(offer.fingerprint().startsWith("SHA256:"), offer.fingerprint());
        assertTrue(offer.alreadyTrusted().isEmpty(), offer.alreadyTrusted().toString());
        assertEquals(
                "",
                Files.readString(Path.of(config.get(SftpStorageProviderFactory.KNOWN_HOSTS))),
                "a probe answers a question; it does not decide one");
    }

    @Test
    void trustingTheOfferedKeyMakesTheNextConnectionWork() throws IOException {
        Map<String, String> config = unknownHost("accept");
        SftpStorageProviderFactory factory = new SftpStorageProviderFactory();
        ServerTrust.Offer offered = factory.probe(config);

        ServerTrust.Offer written = factory.trust(config, offered.fingerprint());

        assertEquals(ServerTrust.Status.TRUSTED, written.status());
        assertEquals(offered.fingerprint(), written.fingerprint());
        // The point of the whole feature: the connection that was refused now opens.
        try (StorageProvider p = factory.open(config, password())) {
            p.put(new ObjectKey("meta", "bootstrap"), "ok".getBytes(StandardCharsets.UTF_8));
            assertEquals(List.of("bootstrap"), p.list("meta", Optional.empty()).names());
        }
    }

    @Test
    void trustingTwiceLeavesOneLine() throws IOException {
        Map<String, String> config = unknownHost("twice");
        Path file = Path.of(config.get(SftpStorageProviderFactory.KNOWN_HOSTS));
        SftpStorageProviderFactory factory = new SftpStorageProviderFactory();
        String fingerprint = factory.probe(config).fingerprint();

        factory.trust(config, fingerprint);
        long afterFirst = Files.readAllLines(file).size();
        ServerTrust.Offer again = factory.trust(config, fingerprint);

        assertEquals(ServerTrust.Status.TRUSTED, factory.probe(config).status());
        assertEquals(ServerTrust.Status.TRUSTED, again.status());
        assertEquals(afterFirst, Files.readAllLines(file).size(), "a second yes must not grow the file");
    }

    @Test
    void aKnownHostsFileThatDoesNotExistYetIsCreated() throws IOException {
        Map<String, String> config = new HashMap<>(server.config("/first-run"));
        Path file = dir.resolve("never-written").resolve("known_hosts");
        config.put(SftpStorageProviderFactory.KNOWN_HOSTS, file.toString());
        SftpStorageProviderFactory factory = new SftpStorageProviderFactory();

        // A machine that has never used SSH has no file, and that is exactly when this is asked.
        ServerTrust.Offer offer = factory.probe(config);
        assertEquals(ServerTrust.Status.UNKNOWN, offer.status());
        factory.trust(config, offer.fingerprint());

        assertTrue(Files.isRegularFile(file));
        assertEquals(ServerTrust.Status.TRUSTED, factory.probe(config).status());
    }

    @Test
    void aFileWithoutATrailingNewlineKeepsItsLastEntry() throws IOException {
        Map<String, String> config = unknownHost("no-newline");
        Path file = Path.of(config.get(SftpStorageProviderFactory.KNOWN_HOSTS));
        String existing =
                "other.example ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIHy+5+2Qk1" + "ZLRc9mTQx9bPAYHsvCgBAYzZv5aRvBHzzZ";
        Files.writeString(file, existing, StandardCharsets.UTF_8);
        SftpStorageProviderFactory factory = new SftpStorageProviderFactory();

        factory.trust(config, factory.probe(config).fingerprint());

        assertEquals(2, Files.readAllLines(file).size());
        assertEquals(existing, Files.readAllLines(file).get(0), "the entry that was already there is unchanged");
        assertEquals(ServerTrust.Status.TRUSTED, factory.probe(config).status());
    }

    @Test
    void aDifferentKeyForAKnownServerIsNeverReplaced() throws Exception {
        Map<String, String> config = unknownHost("conflict");
        Path file = Path.of(config.get(SftpStorageProviderFactory.KNOWN_HOSTS));
        // Someone else's key, recorded for this address: either the server was rebuilt or this is
        // not the server. From here the two are indistinguishable, so neither is written over.
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        String impostor = "[127.0.0.1]:" + server.port() + " "
                + PublicKeyEntry.toString(generator.generateKeyPair().getPublic()) + "\n";
        Files.writeString(file, impostor, StandardCharsets.UTF_8);
        SftpStorageProviderFactory factory = new SftpStorageProviderFactory();

        ServerTrust.Offer offer = factory.probe(config);
        assertEquals(ServerTrust.Status.CONFLICT, offer.status());
        assertFalse(offer.alreadyTrusted().isEmpty());

        StorageException refused =
                assertThrows(StorageException.class, () -> factory.trust(config, offer.fingerprint()));
        assertEquals(FailureKind.INVALID_CONFIGURATION, refused.kind());
        assertEquals(impostor, Files.readString(file), "a conflict leaves the file exactly as it was");
    }

    @Test
    void aFingerprintTheUserNeverSawIsRefused() throws IOException {
        Map<String, String> config = unknownHost("stale");
        Path file = Path.of(config.get(SftpStorageProviderFactory.KNOWN_HOSTS));
        SftpStorageProviderFactory factory = new SftpStorageProviderFactory();

        // What a front end sends after the server's key changed under it, or after the answer was
        // built from something other than what this server presented.
        StorageException refused = assertThrows(
                StorageException.class,
                () -> factory.trust(config, "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"));

        assertEquals(FailureKind.INVALID_CONFIGURATION, refused.kind());
        assertTrue(refused.getMessage().contains("not the"), refused.getMessage());
        assertEquals("", Files.readString(file));
    }

    @Test
    void aServerThatDoesNotAnswerIsATransportFailure() {
        Map<String, String> config = new HashMap<>(server.config("/unreachable"));
        config.put(SftpStorageProviderFactory.PORT, "1");
        config.put(SftpStorageProviderFactory.TIMEOUT_SECONDS, "2");

        StorageException e = assertThrows(StorageException.class, () -> new SftpStorageProviderFactory().probe(config));

        assertEquals(FailureKind.RETRYABLE_TRANSPORT, e.kind(), e.getMessage());
    }
}
