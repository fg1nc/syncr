package io.fginc.syncr.storage.sftp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** What the SFTP backend adds beyond the shared contract: strict host keys, both authentications, remote layout. */
class SftpStorageProviderTest {

    private static Path dir;
    private static SftpTestServer server;
    private static KeyPair identity;
    private static Path identityFile;

    @Test
    void ambiguousWriteAdvisesOnSpaceButDoesNotInventAQuotaError() {
        var unknown = SftpStorageProvider.transport(
                "cannot write object",
                new org.apache.sshd.sftp.common.SftpException(
                        org.apache.sshd.sftp.common.SftpConstants.SSH_FX_FAILURE, "Failure"));
        assertEquals(FailureKind.RETRYABLE_TRANSPORT, unknown.kind());
        assertTrue(unknown.getMessage().contains("remote free space"));
        var full = SftpStorageProvider.transport(
                "cannot write object",
                new org.apache.sshd.sftp.common.SftpException(
                        org.apache.sshd.sftp.common.SftpConstants.SSH_FX_NO_SPACE_ON_FILESYSTEM, "Full"));
        assertEquals(FailureKind.QUOTA_EXCEEDED, full.kind());
    }

    @BeforeAll
    static void startServer() throws Exception {
        dir = Files.createTempDirectory("syncr-sftp");
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        identity = generator.generateKeyPair();
        identityFile = dir.resolve("id_ecdsa");
        try (var out = Files.newOutputStream(identityFile)) {
            OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(identity, "test key", null, out);
        }
        server = SftpTestServer.start(dir, identity.getPublic());
    }

    @AfterAll
    static void stopServer() {
        server.close();
    }

    private static Credentials password() {
        return Credentials.of(Map.of(SftpStorageProviderFactory.PASSWORD, SftpTestServer.PASSWORD));
    }

    @Test
    void isDiscoveredThroughServiceLoader() {
        Providers providers = Providers.discover();
        assertTrue(providers.ids().contains("sftp"), providers.ids().toString());
    }

    @Test
    void configurationIsValidated() {
        var factory = new SftpStorageProviderFactory();
        StorageException missing =
                assertThrows(StorageException.class, () -> factory.open(Map.of(), Credentials.none()));
        assertEquals(FailureKind.INVALID_CONFIGURATION, missing.kind());
        Map<String, String> relative = new HashMap<>(server.config("repo"));
        StorageException notAbsolute = assertThrows(StorageException.class, () -> factory.open(relative, password()));
        assertEquals(FailureKind.INVALID_CONFIGURATION, notAbsolute.kind());
        Map<String, String> badPort = new HashMap<>(server.config("/repo"));
        badPort.put(SftpStorageProviderFactory.PORT, "ssh");
        assertEquals(
                FailureKind.INVALID_CONFIGURATION,
                assertThrows(StorageException.class, () -> factory.open(badPort, password()))
                        .kind());
    }

    @Test
    void anUnknownHostKeyIsRejected() throws IOException {
        Map<String, String> config = new HashMap<>(server.config("/repo"));
        Path empty = Files.writeString(dir.resolve("empty_known_hosts"), "");
        config.put(SftpStorageProviderFactory.KNOWN_HOSTS, empty.toString());
        StorageException e =
                assertThrows(StorageException.class, () -> new SftpStorageProviderFactory().open(config, password()));
        assertEquals(FailureKind.INVALID_CONFIGURATION, e.kind(), e.getMessage());
        assertTrue(e.getMessage().contains("host key"), e.getMessage());
    }

    @Test
    void aKnownHostsFileWithOneOfSeveralHostKeyTypesIsEnough() throws IOException {
        // OpenSSH records only the key type it negotiated; the client must ask for that type, not its own favourite.
        for (String algorithm : List.of("RSA", "EC")) {
            Map<String, String> config = new HashMap<>(server.config("/one-" + algorithm));
            config.put(
                    SftpStorageProviderFactory.KNOWN_HOSTS,
                    server.knownHostsWithOnly(algorithm).toString());
            try (StorageProvider p = new SftpStorageProviderFactory().open(config, password())) {
                p.put(new ObjectKey("meta", "bootstrap"), algorithm.getBytes(StandardCharsets.UTF_8));
                assertEquals(
                        List.of("bootstrap"), p.list("meta", Optional.empty()).names(), algorithm);
            }
        }
    }

    @Test
    void aProviderWhoseSessionDiedKeepsWorkingWhenTheServerComesBack() throws IOException {
        // A provider outlives its connection: the daemon holds one for as long as it hosts the
        // folder, and an SSH session dies whenever the network or the server says so. Before this,
        // every later call answered "client is closed" and the folder's owed commits waited for a
        // daemon restart nobody knew to perform.
        ObjectKey before = new ObjectKey("meta", "before");
        ObjectKey after = new ObjectKey("meta", "after");
        try (StorageProvider p = new SftpStorageProviderFactory().open(server.config("/dropped"), password())) {
            p.put(before, "written before the drop".getBytes(StandardCharsets.UTF_8));

            server.dropConnections();

            p.put(after, "written after the drop".getBytes(StandardCharsets.UTF_8));
            assertEquals(
                    List.of("after", "before"), p.list("meta", Optional.empty()).names());
            var out = new java.io.ByteArrayOutputStream();
            p.get(before, out, 1024);
            assertEquals(
                    "written before the drop",
                    out.toString(StandardCharsets.UTF_8),
                    "the reconnected session reads what the dead one wrote");
        }
    }

    @Test
    void everyOneOfManyDropsIsSurvived() throws IOException {
        // The client notices a dead socket at a moment nobody controls: before the call, while it
        // sends, or while it waits. Many drops meet all of them.
        try (StorageProvider p = new SftpStorageProviderFactory().open(server.config("/many-drops"), password())) {
            for (int i = 0; i < 100; i++) {
                server.dropConnections();
                p.put(new ObjectKey("meta", "object-" + i), "bytes".getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    @Test
    void aClosedProviderDoesNotReconnect() throws IOException {
        // Reconnecting on demand must not resurrect a provider the engine let go of, or a closed
        // folder would keep a session open against a server it no longer belongs to.
        StorageProvider p = new SftpStorageProviderFactory().open(server.config("/closed"), password());
        p.put(new ObjectKey("meta", "bootstrap"), "x".getBytes(StandardCharsets.UTF_8));
        p.close();
        StorageException refused = assertThrows(StorageException.class, () -> p.list("meta", Optional.empty()));
        assertEquals(FailureKind.RETRYABLE_TRANSPORT, refused.kind(), refused.getMessage());
    }

    @Test
    void aWrongPasswordIsAnAuthenticationFailure() {
        StorageException e = assertThrows(
                StorageException.class,
                () -> new SftpStorageProviderFactory()
                        .open(
                                server.config("/repo"),
                                Credentials.of(Map.of(SftpStorageProviderFactory.PASSWORD, "nope"))));
        assertEquals(FailureKind.AUTH_REQUIRED, e.kind(), e.getMessage());
        assertFalse(e.getMessage().contains("nope"), "the secret is not echoed");
    }

    @Test
    void aPrivateKeyFileAuthenticates() throws IOException {
        Map<String, String> config = new HashMap<>(server.config("/keyed"));
        config.put(SftpStorageProviderFactory.IDENTITY, identityFile.toString());
        try (StorageProvider p = new SftpStorageProviderFactory().open(config, Credentials.none())) {
            p.put(new ObjectKey("meta", "bootstrap"), "hi".getBytes(StandardCharsets.UTF_8));
            assertEquals(List.of("bootstrap"), p.list("meta", Optional.empty()).names());
        }
    }

    @Test
    void objectsAreFilesUnderNamespaceDirectoriesAndTempFilesAreNeverListed() throws IOException {
        try (StorageProvider p = new SftpStorageProviderFactory().open(server.config("/layout"), password())) {
            p.put(new ObjectKey("commits/actor/0", "c1"), "hello".getBytes(StandardCharsets.UTF_8));
            Path stored = server.root().resolve("layout/commits/actor/0/c1");
            assertEquals("hello", Files.readString(stored));
            Files.writeString(stored.resolveSibling(SftpStorageProvider.TEMP_PREFIX + "c2-abc"), "partial");
            assertEquals(
                    List.of("c1"), p.list("commits/actor/0", Optional.empty()).names());
            assertEquals(List.of("actor"), p.list("commits", Optional.empty()).childNamespaces());
        }
    }

    /** The provider remembers directories it has seen; one removed behind its back must not wedge it. */
    @Test
    void aDirectoryRemovedBehindTheSessionIsCreatedAgain() throws IOException {
        try (StorageProvider provider =
                new SftpStorageProviderFactory().open(server.config("/forgotten"), password())) {
            provider.put(new ObjectKey("objects/aa", "first"), new byte[] {1});
            Path namespace = server.root().resolve("forgotten/objects/aa");
            Files.delete(namespace.resolve("first"));
            Files.delete(namespace);
            Files.delete(namespace.getParent());
            provider.put(new ObjectKey("objects/aa", "second"), new byte[] {2});
            assertEquals(1, Files.size(namespace.resolve("second")));
        }
    }
}
