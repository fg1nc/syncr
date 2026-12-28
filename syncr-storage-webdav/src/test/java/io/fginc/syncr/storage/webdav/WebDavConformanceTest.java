package io.fginc.syncr.storage.webdav;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.testkit.ProviderConformance;
import java.io.IOException;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

/** The shared suite against the in-process WebDAV server, a fresh collection per test, small pages. */
class WebDavConformanceTest extends ProviderConformance {

    private static WebDavTestServer server;
    private static int repositories;

    @BeforeAll
    static void startServer() throws IOException {
        server = WebDavTestServer.start();
    }

    @AfterAll
    static void stopServer() {
        server.close();
    }

    @Override
    protected StorageProvider open() {
        repositories++;
        return openPeer();
    }

    @Override
    protected StorageProvider openPeer() {
        return new WebDavStorageProviderFactory()
                .open(
                        Map.of(
                                WebDavStorageProviderFactory.URL,
                                server.url() + "/repo-" + repositories,
                                WebDavStorageProviderFactory.USER,
                                WebDavTestServer.USER,
                                WebDavStorageProviderFactory.ALLOW_HTTP,
                                "true",
                                WebDavStorageProviderFactory.PAGE_SIZE,
                                "4"),
                        Credentials.of(Map.of(WebDavStorageProviderFactory.PASSWORD, WebDavTestServer.PASSWORD)));
    }

    /** Like {@code mod_dav}, the test server evaluates {@code If-None-Match} before it receives the body. */
    @Override
    protected RacingWriters racingWriters() {
        return RacingWriters.NOT_GUARANTEED;
    }
}
