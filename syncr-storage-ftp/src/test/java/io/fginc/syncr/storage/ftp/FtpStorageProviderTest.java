package io.fginc.syncr.storage.ftp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** What the FTP family adds beyond the shared contract: TLS policy, reconnect, partial uploads, reply codes. */
class FtpStorageProviderTest {

    private static Path dir;
    private static Path keystore;
    private static FtpTestServer plain;
    private static FtpTestServer tls;

    @BeforeAll
    static void startServers() throws Exception {
        dir = Files.createTempDirectory("syncr-ftp");
        keystore = Certificates.selfSigned(dir);
        plain = FtpTestServer.start(dir.resolve("plain"));
        tls = FtpTestServer.start(dir.resolve("tls"), keystore, Certificates.PASSWORD);
    }

    @AfterAll
    static void stopServers() {
        plain.close();
        tls.close();
    }

    private static Credentials password() {
        return Credentials.of(Map.of(
                FtpStorageProviderFactory.PASSWORD, FtpTestServer.PASSWORD,
                FtpStorageProviderFactory.TRUST_STORE_PASSWORD, Certificates.PASSWORD));
    }

    @Test
    void isDiscoveredAndPlainFtpMustBeAskedFor() {
        assertTrue(Providers.discover().ids().contains("ftp"));
        var factory = new FtpStorageProviderFactory();
        Map<String, String> config = plain.config("/x", false, null);
        config.remove(FtpStorageProviderFactory.ALLOW_INSECURE);
        StorageException e = assertThrows(StorageException.class, () -> factory.open(config, password()));
        assertEquals(FailureKind.INVALID_CONFIGURATION, e.kind());
        assertTrue(e.getMessage().contains("allowInsecure"), e.getMessage());
        Map<String, String> odd = plain.config("/x", false, null);
        odd.put(FtpStorageProviderFactory.PROTOCOL, "gopher");
        assertEquals(
                FailureKind.INVALID_CONFIGURATION,
                assertThrows(StorageException.class, () -> factory.open(odd, password()))
                        .kind());
    }

    @Test
    void ftpsIsNeverSilentlyDowngradedAndUnknownCertificatesAreRefused() {
        var factory = new FtpStorageProviderFactory();
        StorageException noTls =
                assertThrows(StorageException.class, () -> factory.open(plain.config("/x", true, null), password()));
        assertEquals(FailureKind.INVALID_CONFIGURATION, noTls.kind(), noTls.getMessage());
        StorageException untrusted =
                assertThrows(StorageException.class, () -> factory.open(tls.config("/x", true, null), password()));
        assertEquals(FailureKind.INVALID_CONFIGURATION, untrusted.kind(), untrusted.getMessage());
        assertTrue(untrusted.getMessage().contains("TLS"), untrusted.getMessage());
        try (StorageProvider p = factory.open(tls.config("/trusted", true, keystore), password())) {
            ObjectKey key = new ObjectKey("meta", "bootstrap");
            assertEquals(PutOutcome.CONFIRMED, p.put(key, "over ftps".getBytes(StandardCharsets.UTF_8)));
            assertEquals("over ftps", new String(p.getBytes(key, 100), StandardCharsets.UTF_8));
        }
    }

    @Test
    void aWrongPasswordIsAuthRequiredWithoutEchoingIt() {
        StorageException e = assertThrows(
                StorageException.class,
                () -> new FtpStorageProviderFactory()
                        .open(
                                plain.config("/x", false, null),
                                Credentials.of(Map.of(FtpStorageProviderFactory.PASSWORD, "nope"))));
        assertEquals(FailureKind.AUTH_REQUIRED, e.kind(), e.getMessage());
        assertFalse(e.getMessage().contains("nope"));
    }

    @Test
    void replyCodesMapToFailureKinds() {
        assertEquals(
                FailureKind.AUTH_REQUIRED, FtpStorageProvider.classify(530, "x").kind());
        assertEquals(
                FailureKind.NOT_FOUND, FtpStorageProvider.classify(550, "x").kind());
        assertEquals(
                FailureKind.QUOTA_EXCEEDED,
                FtpStorageProvider.classify(552, "x").kind());
        assertEquals(
                FailureKind.FORBIDDEN, FtpStorageProvider.classify(553, "x").kind());
        assertEquals(
                FailureKind.INVALID_CONFIGURATION,
                FtpStorageProvider.classify(522, "x").kind());
        assertEquals(
                FailureKind.RETRYABLE_TRANSPORT,
                FtpStorageProvider.classify(421, "x").kind());
        assertEquals(
                FailureKind.RETRYABLE_TRANSPORT,
                FtpStorageProvider.classify(426, "x").kind());
    }

    @Test
    void aPartialUploadLeavesNoObjectAndTheRetryCompletesIt() throws IOException {
        try (StorageProvider p =
                new FtpStorageProviderFactory().open(plain.config("/partial", false, null), password())) {
            ObjectKey key = new ObjectKey("objects", "cut");
            ReplayableSource failing = () -> new InputStream() {
                private int n;

                @Override
                public int read() throws IOException {
                    if (++n > 1000) {
                        throw new IOException("network went away");
                    }
                    return 'x';
                }
            };
            assertThrows(StorageException.class, () -> p.put(key, failing, 5000));
            assertFalse(p.list("objects", Optional.empty()).names().contains("cut"), "nothing under the final name");
            try (Stream<Path> leftovers = Files.list(plain.home().resolve("partial/objects"))) {
                assertEquals(0, leftovers.count(), "the temporary upload is cleaned up");
            }
            byte[] bytes = "0123456789abcdef".getBytes(StandardCharsets.UTF_8);
            assertEquals(PutOutcome.CONFIRMED, p.put(key, bytes));
            // A truncated object under the final name (a crashed server-side rename) is completed by the retry.
            Files.write(plain.home().resolve("partial/objects/cut"), "01234567".getBytes(StandardCharsets.UTF_8));
            assertEquals(PutOutcome.CONFIRMED, p.put(key, bytes));
            assertArrayEquals(bytes, p.getBytes(key, 100));
            assertEquals(
                    FailureKind.INTEGRITY_FAILURE,
                    assertThrows(
                                    StorageException.class,
                                    () -> p.put(key, "0123456789ABCDEF".getBytes(StandardCharsets.UTF_8)))
                            .kind());
        }
    }

    @Test
    void aDroppedControlConnectionIsReopened() throws Exception {
        try (StorageProvider p =
                new FtpStorageProviderFactory().open(plain.config("/reconnect", false, null), password())) {
            p.put(new ObjectKey("commits", "c1"), "before".getBytes(StandardCharsets.UTF_8));
            int port = plain.port();
            plain.close();
            plain = FtpTestServer.start(dir.resolve("plain"), port);
            assertEquals(List.of("c1"), p.list("commits", Optional.empty()).names());
        }
    }

    @Test
    void aProviderThatFailedDuringAnOutageWorksOnceTheServerIsBack() throws Exception {
        try (StorageProvider p =
                new FtpStorageProviderFactory().open(plain.config("/outage", false, null), password())) {
            p.put(new ObjectKey("commits", "c1"), "before".getBytes(StandardCharsets.UTF_8));
            int port = plain.port();
            plain.close();
            for (int i = 0; i < 2; i++) {
                assertEquals(
                        FailureKind.RETRYABLE_TRANSPORT,
                        assertThrows(StorageException.class, () -> p.list("commits", Optional.empty()))
                                .kind());
            }
            plain = FtpTestServer.start(dir.resolve("plain"), port);
            assertEquals(List.of("c1"), p.list("commits", Optional.empty()).names());
            p.put(new ObjectKey("commits", "c2"), "after".getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void namesWithSpacesAndUnicodeRoundTrip() {
        try (StorageProvider p =
                new FtpStorageProviderFactory().open(plain.config("/names", false, null), password())) {
            ObjectKey key = new ObjectKey("commits/act or/0", "café #1");
            p.put(key, "z".getBytes(StandardCharsets.UTF_8));
            assertArrayEquals("z".getBytes(StandardCharsets.UTF_8), p.getBytes(key, 10));
            assertEquals(
                    List.of("café #1"),
                    p.list("commits/act or/0", Optional.empty()).names());
            assertEquals(List.of("act or"), p.list("commits", Optional.empty()).childNamespaces());
        }
    }
}
