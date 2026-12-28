package io.fginc.syncr.storage.webdav;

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
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What the WebDAV backend adds beyond the shared contract: HTTP failure classes, per-entry status, TLS, interrupted uploads. */
class WebDavStorageProviderTest {

    private static WebDavTestServer server;

    @BeforeAll
    static void startServer() throws Exception {
        server = WebDavTestServer.start();
    }

    @AfterAll
    static void stopServer() {
        server.close();
    }

    private static Map<String, String> config(String repo) {
        Map<String, String> m = new HashMap<>();
        m.put(WebDavStorageProviderFactory.URL, server.url() + "/" + repo);
        m.put(WebDavStorageProviderFactory.USER, WebDavTestServer.USER);
        m.put(WebDavStorageProviderFactory.ALLOW_HTTP, "true");
        return m;
    }

    private static Credentials password() {
        return Credentials.of(Map.of(WebDavStorageProviderFactory.PASSWORD, WebDavTestServer.PASSWORD));
    }

    private static StorageProvider open(String repo) {
        return new WebDavStorageProviderFactory().open(config(repo), password());
    }

    @Test
    void unadvertisedCapabilitiesFailClearly() {
        try (StorageProvider p = open("caps")) {
            assertFalse(p.capabilities().longPoll());
            assertFalse(p.capabilities().atomicMove());
            assertFalse(p.capabilities().rangeRead());
            assertFalse(p.capabilities().uploadSessions());
            assertFalse(p.capabilities().batchWrites());
            assertFalse(p.capabilities().changeCursor());
            StorageException e =
                    assertThrows(StorageException.class, () -> p.awaitChange("cursor", java.time.Duration.ofMillis(1)));
            assertEquals(FailureKind.UNSUPPORTED, e.kind(), e.getMessage());
            assertTrue(e.getMessage().contains("not supported"), e.getMessage());
        }
    }

    @Test
    void isDiscoveredAndValidatesConfiguration() {
        assertTrue(Providers.discover().ids().contains("webdav"));
        var factory = new WebDavStorageProviderFactory();
        assertEquals(
                FailureKind.INVALID_CONFIGURATION,
                assertThrows(StorageException.class, () -> factory.open(Map.of(), password()))
                        .kind());
        Map<String, String> http = config("x");
        http.remove(WebDavStorageProviderFactory.ALLOW_HTTP);
        StorageException plain = assertThrows(StorageException.class, () -> factory.open(http, password()));
        assertEquals(FailureKind.INVALID_CONFIGURATION, plain.kind());
        assertTrue(plain.getMessage().contains("https"), plain.getMessage());
        Map<String, String> inline = config("x");
        inline.put(WebDavStorageProviderFactory.URL, server.url().replace("http://", "http://u:p@") + "/x");
        assertEquals(
                FailureKind.INVALID_CONFIGURATION,
                assertThrows(StorageException.class, () -> factory.open(inline, password()))
                        .kind());
        Map<String, String> proxy = config("x");
        proxy.put(WebDavStorageProviderFactory.PROXY, "nope");
        assertEquals(
                FailureKind.INVALID_CONFIGURATION,
                assertThrows(StorageException.class, () -> factory.open(proxy, password()))
                        .kind());
    }

    @Test
    void aWrongPasswordIsAuthRequiredAndIsNotEchoed() {
        StorageException e = assertThrows(
                StorageException.class,
                () -> new WebDavStorageProviderFactory()
                        .open(config("auth"), Credentials.of(Map.of(WebDavStorageProviderFactory.PASSWORD, "nope"))));
        assertEquals(FailureKind.AUTH_REQUIRED, e.kind(), e.getMessage());
        assertFalse(e.getMessage().contains("nope"));
    }

    /** Apache's answer when another client creates the collection between its check and its mkdir. */
    @Test
    void losingTheRaceToCreateACollectionIsNotARefusal() {
        try (StorageProvider p = open("race")) {
            server.loseRaceFor.set("race/objects");
            assertEquals(PutOutcome.CONFIRMED, p.put(new ObjectKey("objects", "k"), new byte[] {1}));
            assertEquals(null, server.loseRaceFor.get(), "the race happened");
        }
    }

    @Test
    void httpStatusesMapToFailureKinds() {
        try (StorageProvider p = open("kinds")) {
            ObjectKey key = new ObjectKey("objects", "k");
            p.put(key, "x".getBytes(StandardCharsets.UTF_8));
            server.failNext.set(507);
            assertEquals(
                    FailureKind.QUOTA_EXCEEDED,
                    assertThrows(
                                    StorageException.class,
                                    () -> p.put(new ObjectKey("objects", "q"), "y".getBytes(StandardCharsets.UTF_8)))
                            .kind());
            server.failNext.set(423);
            StorageException locked = assertThrows(StorageException.class, () -> p.getBytes(key, 100));
            assertEquals(FailureKind.RETRYABLE_TRANSPORT, locked.kind());
            assertTrue(locked.getMessage().contains("423"), locked.getMessage());
            server.failNext.set(429);
            StorageException busy = assertThrows(StorageException.class, () -> p.list("objects", Optional.empty()));
            assertEquals(FailureKind.RATE_LIMITED, busy.kind());
            assertEquals(java.time.Duration.ofSeconds(7), busy.retryAfter().orElseThrow());
            assertTrue(busy.getMessage().contains("retry after 7"), busy.getMessage());
            server.failNext.set(403);
            assertEquals(
                    FailureKind.FORBIDDEN,
                    assertThrows(StorageException.class, () -> p.getBytes(key, 100))
                            .kind());
            assertArrayEquals("x".getBytes(StandardCharsets.UTF_8), p.getBytes(key, 100), "the fault was one request");
        }
    }

    @Test
    void retryAfterAcceptsHttpDatesAndIgnoresInvalidHints() {
        java.time.Instant target = java.time.Instant.now().plusSeconds(60);
        String date =
                java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(target.atZone(java.time.ZoneOffset.UTC));
        java.time.Duration delay = WebDavStorageProvider.retryDelay(date);
        assertTrue(delay.toSeconds() >= 58 && delay.toSeconds() <= 60);
        assertEquals(null, WebDavStorageProvider.retryDelay("-7"));
        assertEquals(null, WebDavStorageProvider.retryDelay("not a retry time"));
    }

    @Test
    void anExtremeRetryAfterPreservesTheClassifiedFailure() {
        try (StorageProvider p = open("extreme-retry")) {
            server.retryAfter = Long.toString(Long.MAX_VALUE);
            try {
                for (int status : List.of(429, 503)) {
                    server.failNext.set(status);
                    StorageException error =
                            assertThrows(StorageException.class, () -> p.list("objects", Optional.empty()));
                    assertEquals(FailureKind.RATE_LIMITED, error.kind());
                    assertEquals(
                            java.time.Duration.ofSeconds(Long.MAX_VALUE),
                            error.retryAfter().orElseThrow());
                    assertTrue(error.getMessage().contains(FailureKind.RATE_LIMITED.recoveryAdvice()));
                    assertTrue(error.getMessage().contains("Retry after at least "));
                }
            } finally {
                server.retryAfter = "7";
            }
        }
    }

    @Test
    void aRedirectIsReportedAsConfigurationNotFollowedBlindly() {
        try (StorageProvider p = open("redir")) {
            server.redirectFrom.set("/dav/redir/objects");
            try {
                StorageException e = assertThrows(
                        StorageException.class,
                        () -> p.put(new ObjectKey("objects", "r"), "x".getBytes(StandardCharsets.UTF_8)));
                assertEquals(FailureKind.INVALID_CONFIGURATION, e.kind(), e.getMessage());
                assertTrue(e.getMessage().contains("/moved"), e.getMessage());
            } finally {
                server.redirectFrom.set(null);
            }
        }
    }

    @Test
    void aPerResourceErrorInsideAMultistatusHidesOnlyThatEntry() {
        try (StorageProvider p = open("multi")) {
            p.put(new ObjectKey("commits", "a"), "1".getBytes(StandardCharsets.UTF_8));
            p.put(new ObjectKey("commits", "b"), "2".getBytes(StandardCharsets.UTF_8));
            server.forbiddenInListing = "multi/commits/b";
            try {
                assertEquals(
                        List.of("a"),
                        p.list("commits", Optional.empty()).names(),
                        "b is neither listed nor mistaken for absent");
            } finally {
                server.forbiddenInListing = null;
            }
            assertEquals(List.of("a", "b"), p.list("commits", Optional.empty()).names());
        }
    }

    @Test
    void anInterruptedUploadIsCompletedByTheRetryAndDifferentBytesAreStillRefused() {
        try (StorageProvider p = open("partial")) {
            ObjectKey key = new ObjectKey("objects", "cut");
            byte[] bytes = "0123456789abcdef".getBytes(StandardCharsets.UTF_8);
            server.truncateNextPut = true;
            p.put(key, bytes);
            assertEquals(8, server.files.get("partial/objects/cut").length, "the server kept half");
            assertEquals(PutOutcome.CONFIRMED, p.put(key, bytes), "the retry completes the object");
            assertArrayEquals(bytes, p.getBytes(key, 100));
            StorageException e = assertThrows(
                    StorageException.class, () -> p.put(key, "0123456789ABCDEF".getBytes(StandardCharsets.UTF_8)));
            assertEquals(FailureKind.INTEGRITY_FAILURE, e.kind());
        }
    }

    @Test
    void namesWithSpacesAndUnicodeRoundTripThroughEncoding() {
        try (StorageProvider p = open("names")) {
            ObjectKey key = new ObjectKey("commits/act or/0", "café #1");
            p.put(key, "z".getBytes(StandardCharsets.UTF_8));
            assertArrayEquals("z".getBytes(StandardCharsets.UTF_8), p.getBytes(key, 10));
            assertEquals(
                    List.of("café #1"),
                    p.list("commits/act or/0", Optional.empty()).names());
            assertEquals(List.of("act or"), p.list("commits", Optional.empty()).childNamespaces());
        }
    }

    @Test
    void tlsIsVerifiedAgainstTheTrustStoreAndRefusedWithoutIt(@TempDir Path dir) throws Exception {
        Path keystore = dir.resolve("server.p12");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        Process kt = new ProcessBuilder(
                        keytool.toString(),
                        "-genkeypair",
                        "-alias",
                        "dav",
                        "-keyalg",
                        "EC",
                        "-groupname",
                        "secp256r1",
                        "-dname",
                        "CN=127.0.0.1",
                        "-ext",
                        "SAN=ip:127.0.0.1",
                        "-validity",
                        "2",
                        "-storetype",
                        "PKCS12",
                        "-keystore",
                        keystore.toString(),
                        "-storepass",
                        "changeit",
                        "-keypass",
                        "changeit")
                .redirectErrorStream(true)
                .start();
        String out = new String(kt.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, kt.waitFor(), out);
        try (WebDavTestServer tls = WebDavTestServer.startTls(keystore, "changeit")) {
            Map<String, String> untrusted = new HashMap<>();
            untrusted.put(WebDavStorageProviderFactory.URL, tls.url() + "/secure");
            untrusted.put(WebDavStorageProviderFactory.USER, WebDavTestServer.USER);
            StorageException e = assertThrows(
                    StorageException.class, () -> new WebDavStorageProviderFactory().open(untrusted, password()));
            assertEquals(FailureKind.INVALID_CONFIGURATION, e.kind(), e.getMessage());
            assertTrue(e.getMessage().contains("TLS"), e.getMessage());

            Map<String, String> trusted = new HashMap<>(untrusted);
            trusted.put(WebDavStorageProviderFactory.TRUST_STORE, keystore.toString());
            Credentials creds = Credentials.of(Map.of(
                    WebDavStorageProviderFactory.PASSWORD,
                    WebDavTestServer.PASSWORD,
                    WebDavStorageProviderFactory.TRUST_STORE_PASSWORD,
                    "changeit"));
            try (StorageProvider p = new WebDavStorageProviderFactory().open(trusted, creds)) {
                ObjectKey key = new ObjectKey("meta", "bootstrap");
                assertEquals(PutOutcome.CONFIRMED, p.put(key, "hello over tls".getBytes(StandardCharsets.UTF_8)));
                assertEquals("hello over tls", new String(p.getBytes(key, 100), StandardCharsets.UTF_8));
            }
        }
        Files.deleteIfExists(keystore);
    }
}
