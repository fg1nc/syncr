package io.fginc.syncr.storage.webdav;

import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.testkit.ProviderConformance;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The shared suite against Nextcloud (SabreDAV) as started by
 * {@code docker/compose.yaml}. Off unless {@code SYNCR_LIVE_WEBDAV=1}.
 */
@Tag("live")
@EnabledIfEnvironmentVariable(named = LiveWebDavServers.ENV, matches = "1")
class NextcloudConformanceTest extends ProviderConformance {

    @BeforeAll
    static void waitForServer() {
        LiveWebDavServers.waitUntilReady(LiveWebDavServers.Server.NEXTCLOUD);
    }

    private String repository;

    @Override
    protected StorageProvider open() {
        repository = LiveWebDavServers.uniqueRepo("nc");
        return openPeer();
    }

    @Override
    protected StorageProvider openPeer() {
        return LiveWebDavServers.open(LiveWebDavServers.Server.NEXTCLOUD, repository);
    }

    /** Nextcloud locks the name during an upload and answers 423 to the others, which is a retry, not a conflict. */
    @Override
    protected RacingWriters racingWriters() {
        return RacingWriters.NOT_GUARANTEED;
    }
}
