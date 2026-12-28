package io.fginc.syncr.storage.webdav;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Shared sync and reconnect scenarios against both live WebDAV servers.
 * Faults the real servers cannot inject (207 per-resource, 423, 507, truncated
 * PUT, untrusted TLS) stay on {@link WebDavStorageProviderTest}.
 */
@Tag("live")
@EnabledIfEnvironmentVariable(named = LiveWebDavServers.ENV, matches = "1")
class WebDavLiveIT {

    @BeforeAll
    static void waitForServers() {
        LiveWebDavServers.waitUntilReady(LiveWebDavServers.Server.NEXTCLOUD);
        LiveWebDavServers.waitUntilReady(LiveWebDavServers.Server.APACHE);
    }

    @ParameterizedTest
    @EnumSource(LiveWebDavServers.Server.class)
    void aWrongPasswordIsAuthRequiredAndIsNotEchoed(LiveWebDavServers.Server server) {
        String url = LiveWebDavServers.baseUrl(server) + "/" + LiveWebDavServers.uniqueRepo("auth");
        StorageException e = assertThrows(
                StorageException.class,
                () -> new WebDavStorageProviderFactory()
                        .open(
                                Map.of(
                                        WebDavStorageProviderFactory.URL,
                                        url,
                                        WebDavStorageProviderFactory.USER,
                                        LiveWebDavServers.USER,
                                        WebDavStorageProviderFactory.ALLOW_HTTP,
                                        "true"),
                                Credentials.of(Map.of(WebDavStorageProviderFactory.PASSWORD, "nope"))));
        assertEquals(FailureKind.AUTH_REQUIRED, e.kind(), e.getMessage());
        assertFalse(e.getMessage().contains("nope"), e.getMessage());
    }

    @ParameterizedTest
    @EnumSource(LiveWebDavServers.Server.class)
    void closeAndReopenSeesWhatWasWritten(LiveWebDavServers.Server server) {
        String repo = LiveWebDavServers.uniqueRepo("reopen");
        ObjectKey key = new ObjectKey("objects", "blob");
        byte[] bytes = "reconnect-me".getBytes(StandardCharsets.UTF_8);
        try (StorageProvider p = LiveWebDavServers.open(server, repo)) {
            assertEquals(PutOutcome.CONFIRMED, p.put(key, bytes));
        }
        try (StorageProvider p = LiveWebDavServers.open(server, repo)) {
            assertArrayEquals(bytes, p.getBytes(key, 100));
            assertEquals(PutOutcome.CONFIRMED, p.put(key, bytes), "identical retry after reconnect");
        }
    }

    @ParameterizedTest
    @EnumSource(LiveWebDavServers.Server.class)
    void namesWithSpacesAndUnicodeRoundTrip(LiveWebDavServers.Server server) {
        try (StorageProvider p = LiveWebDavServers.open(server, LiveWebDavServers.uniqueRepo("names"))) {
            ObjectKey key = new ObjectKey("commits/act or/0", "café #1");
            p.put(key, "z".getBytes(StandardCharsets.UTF_8));
            assertArrayEquals("z".getBytes(StandardCharsets.UTF_8), p.getBytes(key, 10));
            assertEquals(
                    java.util.List.of("café #1"),
                    p.list("commits/act or/0", java.util.Optional.empty()).names());
            assertEquals(
                    java.util.List.of("act or"),
                    p.list("commits", java.util.Optional.empty()).childNamespaces());
        }
    }

    @ParameterizedTest
    @EnumSource(LiveWebDavServers.Server.class)
    void productDoesNotNeedLocksOrMove(LiveWebDavServers.Server server) {
        try (StorageProvider p = LiveWebDavServers.open(server, LiveWebDavServers.uniqueRepo("caps"))) {
            assertFalse(p.capabilities().atomicMove());
            assertFalse(p.capabilities().longPoll());
            assertTrue(p.capabilities().conditionalCreate());
            StorageException e =
                    assertThrows(StorageException.class, () -> p.awaitChange("cursor", java.time.Duration.ofMillis(1)));
            assertEquals(FailureKind.UNSUPPORTED, e.kind(), e.getMessage());
        }
    }
}
