package io.fginc.syncr.storage.dropbox;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.testkit.ProviderConformance;
import java.nio.file.Files;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

/** The shared suite against the fake Dropbox API, a fresh folder per test, small pages so cursors are real. */
class DropboxConformanceTest extends ProviderConformance {

    private static FakeDropbox fake;
    private static int repositories;

    @BeforeAll
    static void startServer() throws Exception {
        fake = FakeDropbox.start(Files.createTempDirectory("syncr-dropbox-conformance"));
    }

    @AfterAll
    static void stopServer() {
        fake.close();
    }

    @Override
    protected StorageProvider open() {
        repositories++;
        return openPeer();
    }

    @Override
    protected StorageProvider openPeer() {
        Map<String, String> config = fake.config("/Apps/syncr/repo-" + repositories);
        config.put(DropboxStorageProviderFactory.PAGE_SIZE, "4");
        return new DropboxStorageProviderFactory()
                .open(
                        config,
                        Credentials.of(Map.of(
                                DropboxStorageProviderFactory.REFRESH_TOKEN, FakeDropbox.REFRESH_TOKEN,
                                DropboxStorageProviderFactory.TRUST_STORE_PASSWORD, FakeDropbox.STORE_PASSWORD)));
    }
}
