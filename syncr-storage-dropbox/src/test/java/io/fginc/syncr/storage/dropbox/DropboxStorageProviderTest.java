package io.fginc.syncr.storage.dropbox;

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
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** What Dropbox adds beyond the shared contract: token refresh, long polling, rate limits, atomic conflicts. */
class DropboxStorageProviderTest {

    private static FakeDropbox fake;

    @BeforeAll
    static void startServer() throws Exception {
        fake = FakeDropbox.start(Files.createTempDirectory("syncr-dropbox"));
    }

    @AfterAll
    static void stopServer() {
        fake.close();
    }

    private static Credentials credentials(String refreshToken) {
        return Credentials.of(Map.of(
                DropboxStorageProviderFactory.REFRESH_TOKEN,
                refreshToken,
                DropboxStorageProviderFactory.TRUST_STORE_PASSWORD,
                FakeDropbox.STORE_PASSWORD));
    }

    private static StorageProvider open(String root) {
        return new DropboxStorageProviderFactory().open(fake.config(root), credentials(FakeDropbox.REFRESH_TOKEN));
    }

    @Test
    void isDiscoveredAndValidatesConfiguration() {
        assertTrue(Providers.discover().ids().contains("dropbox"));
        var factory = new DropboxStorageProviderFactory();
        assertEquals(
                FailureKind.INVALID_CONFIGURATION,
                assertThrows(StorageException.class, () -> factory.open(Map.of(), credentials("x")))
                        .kind());
        Map<String, String> noKey = fake.config("/x");
        noKey.remove(DropboxStorageProviderFactory.APP_KEY);
        assertEquals(
                FailureKind.AUTH_REQUIRED,
                assertThrows(StorageException.class, () -> factory.open(noKey, credentials(FakeDropbox.REFRESH_TOKEN)))
                        .kind(),
                "syncr's own app key is used, and the token belongs to another");
        assertEquals(
                FailureKind.AUTH_REQUIRED,
                assertThrows(StorageException.class, () -> factory.open(fake.config("/x"), Credentials.none()))
                        .kind(),
                "no refresh token");
    }

    @Test
    void theRefreshTokenIsExchangedAtOpenAndARevokedOneIsAuthRequired() {
        int before = fake.refreshes.get();
        try (StorageProvider p = open("/Apps/syncr/auth")) {
            assertTrue(fake.refreshes.get() > before, "an access token was minted from the refresh token");
            p.put(new ObjectKey("meta", "bootstrap"), "hi".getBytes(StandardCharsets.UTF_8));
        }
        StorageException e = assertThrows(
                StorageException.class,
                () -> new DropboxStorageProviderFactory().open(fake.config("/x"), credentials("stale")));
        assertEquals(FailureKind.AUTH_REQUIRED, e.kind(), e.getMessage());
        assertFalse(e.getMessage().contains("stale"));
    }

    @Test
    void aRateLimitIsRetriedByTheSdkAndAnUnknownFailureIsTransient() {
        try (StorageProvider p = open("/Apps/syncr/limits")) {
            ObjectKey key = new ObjectKey("objects", "k");
            assertEquals(PutOutcome.CONFIRMED, p.put(key, "x".getBytes(StandardCharsets.UTF_8)));
            fake.failNext.set(429);
            assertEquals(
                    List.of("k"),
                    p.list("objects", Optional.empty()).names(),
                    "a 429 on a plain call is retried by the SDK after Retry-After");
            fake.failNext.set(429);
            StorageException limited = assertThrows(
                    StorageException.class,
                    () -> p.put(new ObjectKey("objects", "later"), "y".getBytes(StandardCharsets.UTF_8)));
            assertEquals(
                    FailureKind.RATE_LIMITED,
                    limited.kind(),
                    "an upload body cannot be replayed by the SDK, so the caller retries later: "
                            + limited.getMessage());
            assertTrue(limited.getMessage().contains("retry after"), limited.getMessage());
            assertEquals(Duration.ofSeconds(1), limited.retryAfter().orElseThrow());
            fake.failNext.set(503);
            assertArrayEquals("x".getBytes(StandardCharsets.UTF_8), p.getBytes(key, 10), "a 503 is retried");
        }
    }

    @Test
    void anExistingNameIsNeverOverwritten() {
        try (StorageProvider p = open("/Apps/syncr/atomic")) {
            ObjectKey key = new ObjectKey("objects", "fixed");
            assertEquals(PutOutcome.CONFIRMED, p.put(key, "first".getBytes(StandardCharsets.UTF_8)));
            assertEquals(PutOutcome.CONFIRMED, p.put(key, "first".getBytes(StandardCharsets.UTF_8)), "identical retry");
            assertEquals(
                    FailureKind.INTEGRITY_FAILURE,
                    assertThrows(StorageException.class, () -> p.put(key, "second".getBytes(StandardCharsets.UTF_8)))
                            .kind());
            assertArrayEquals("first".getBytes(StandardCharsets.UTF_8), p.getBytes(key, 10));
        }
    }

    @Test
    void longPollingReportsAChangeBeneathTheCursor() throws Exception {
        try (StorageProvider p = open("/Apps/syncr/watch")) {
            assertTrue(p.capabilities().longPoll());
            assertTrue(p.changeCursor("commits").isEmpty(), "nothing to watch before the folder exists");
            p.put(new ObjectKey("commits/actor/0", "00000000000000000001"), "c".getBytes(StandardCharsets.UTF_8));
            String cursor = p.changeCursor("commits").orElseThrow();
            long t0 = System.currentTimeMillis();
            assertFalse(p.awaitChange(cursor, Duration.ofSeconds(1)), "quiet: the wait times out");
            assertTrue(System.currentTimeMillis() - t0 >= 900, "it really waited");
            Thread writer = new Thread(() -> {
                try {
                    Thread.sleep(300);
                    p.put(
                            new ObjectKey("commits/actor/0", "00000000000000000002"),
                            "c".getBytes(StandardCharsets.UTF_8));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            writer.start();
            assertTrue(p.awaitChange(cursor, Duration.ofSeconds(5)), "a commit beneath the cursor wakes the wait");
            writer.join();
            assertEquals(
                    List.of("00000000000000000001", "00000000000000000002"),
                    p.list("commits/actor/0", Optional.empty()).names());
            assertTrue(fake.longpolls.get() >= 2);
        }
    }
}
