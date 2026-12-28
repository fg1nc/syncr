package io.fginc.syncr.storage.ftp;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.testkit.ProviderConformance;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

/** The shared suite over explicit FTPS with a protected data channel, trusting the test certificate. */
class FtpsConformanceTest extends ProviderConformance {

    private static Path dir;
    private static Path keystore;
    private static FtpTestServer server;
    private static int repositories;

    @BeforeAll
    static void startServer() throws Exception {
        dir = Files.createTempDirectory("syncr-ftps-conformance");
        keystore = Certificates.selfSigned(dir);
        server = FtpTestServer.start(dir, keystore, Certificates.PASSWORD);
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
        Map<String, String> config = server.config("/repo-" + repositories, true, keystore);
        config.put(FtpStorageProviderFactory.PAGE_SIZE, "4");
        return new FtpStorageProviderFactory()
                .open(
                        config,
                        Credentials.of(Map.of(
                                FtpStorageProviderFactory.PASSWORD, FtpTestServer.PASSWORD,
                                FtpStorageProviderFactory.TRUST_STORE_PASSWORD, Certificates.PASSWORD)));
    }

    /** FTP has no exclusive rename: the server replaces the name, or refuses with the 553 of a permission problem. */
    @Override
    protected RacingWriters racingWriters() {
        return RacingWriters.NOT_GUARANTEED;
    }
}
