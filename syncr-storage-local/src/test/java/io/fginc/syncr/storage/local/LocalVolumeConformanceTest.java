package io.fginc.syncr.storage.local;

import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The shared suite on a volume of your choice: set {@code SYNCR_TEST_VOLUME} to a writable directory
 * on it. Every test leaves one directory there.
 */
@EnabledIfEnvironmentVariable(named = LocalVolumeConformanceTest.ENV, matches = ".+")
class LocalVolumeConformanceTest extends io.fginc.syncr.testkit.ProviderConformance {

    static final String ENV = "SYNCR_TEST_VOLUME";

    private Path repository;

    @Override
    protected StorageProvider open() {
        try {
            repository = Files.createTempDirectory(Path.of(System.getenv(ENV)), "conformance");
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return openPeer();
    }

    @Override
    protected StorageProvider openPeer() {
        return new LocalStorageProvider(repository, 4);
    }
}
