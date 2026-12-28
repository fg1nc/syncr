package io.fginc.syncr.storage.local;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;

/** The shared suite against a fresh temporary directory, with a small page size so pagination is real. */
class LocalConformanceTest extends io.fginc.syncr.testkit.ProviderConformance {

    @TempDir
    Path dir;

    @Override
    protected StorageProvider open() {
        return openPeer();
    }

    @Override
    protected StorageProvider openPeer() {
        return new LocalStorageProviderFactory()
                .open(
                        Map.of(
                                LocalStorageProviderFactory.ROOT,
                                dir.toString(),
                                LocalStorageProviderFactory.PAGE_SIZE,
                                "4"),
                        Credentials.none());
    }
}
