package io.fginc.syncr.storage.local;

import io.fginc.syncr.storage.spi.StorageProvider;
import java.nio.file.FileSystemException;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** The shared suite as it runs on a volume that has no hard links. */
class LocalClaimConformanceTest extends io.fginc.syncr.testkit.ProviderConformance {

    static final LocalStorageProvider.HardLinks NONE = (link, existing) -> {
        throw new FileSystemException(link.toString(), existing.toString(), "Operation not supported");
    };

    @TempDir
    Path dir;

    @Override
    protected StorageProvider open() {
        return openPeer();
    }

    @Override
    protected StorageProvider openPeer() {
        return new LocalStorageProvider(dir, 4, NONE);
    }
}
