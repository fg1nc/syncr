package io.fginc.syncr.storage.sftp;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.testkit.ProviderConformance;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

/** The shared suite against an embedded SFTP server, one fresh remote directory per test, small pages. */
class SftpConformanceTest extends ProviderConformance {

    private static Path dir;
    private static SftpTestServer server;
    private static int repositories;

    @BeforeAll
    static void startServer() throws IOException {
        dir = Files.createTempDirectory("syncr-sftp-conformance");
        server = SftpTestServer.start(dir, null);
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
        Map<String, String> config = new HashMap<>(server.config("/repo-" + repositories));
        config.put(SftpStorageProviderFactory.PAGE_SIZE, "4");
        return new SftpStorageProviderFactory()
                .open(config, Credentials.of(Map.of(SftpStorageProviderFactory.PASSWORD, SftpTestServer.PASSWORD)));
    }

    /** The embedded server looks for the new name and then renames, in two steps; OpenSSH does it in one. */
    @Override
    protected RacingWriters racingWriters() {
        return RacingWriters.DETECTED;
    }
}
