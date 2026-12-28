package io.fginc.syncr.storage.webdav;

import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.testkit.ProviderConformance;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The shared suite against Apache httpd {@code mod_dav}, the second
 * implementation chosen for SYN-021. Off unless {@code SYNCR_LIVE_WEBDAV=1}.
 */
@Tag("live")
@EnabledIfEnvironmentVariable(named = LiveWebDavServers.ENV, matches = "1")
class ApacheDavConformanceTest extends ProviderConformance {

    @BeforeAll
    static void waitForServer() {
        LiveWebDavServers.waitUntilReady(LiveWebDavServers.Server.APACHE);
    }

    private String repository;

    @Override
    protected StorageProvider open() {
        repository = LiveWebDavServers.uniqueRepo("httpd");
        return openPeer();
    }

    @Override
    protected StorageProvider openPeer() {
        return LiveWebDavServers.open(LiveWebDavServers.Server.APACHE, repository);
    }

    /** {@code mod_dav} evaluates {@code If-None-Match} before it receives the body, and replaces what arrived since. */
    @Override
    protected RacingWriters racingWriters() {
        return RacingWriters.NOT_GUARANTEED;
    }
}
