package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.Applier;
import io.fginc.syncr.engine.Indexer;
import io.fginc.syncr.engine.Publisher;
import io.fginc.syncr.engine.Verifier;
import io.fginc.syncr.engine.Workspace;
import io.fginc.syncr.storage.dropbox.DropboxStorageProviderFactory;
import io.fginc.syncr.storage.dropbox.FakeDropbox;
import io.fginc.syncr.storage.ftp.FtpStorageProviderFactory;
import io.fginc.syncr.storage.ftp.FtpTestServer;
import io.fginc.syncr.storage.local.LocalStorageProviderFactory;
import io.fginc.syncr.storage.sftp.SftpStorageProviderFactory;
import io.fginc.syncr.storage.sftp.SftpTestServer;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProviderFactory;
import io.fginc.syncr.storage.webdav.WebDavStorageProviderFactory;
import io.fginc.syncr.storage.webdav.WebDavTestServer;
import io.fginc.syncr.testkit.ProviderFaults;
import io.fginc.syncr.testkit.ProviderFaults.Fault;
import io.fginc.syncr.testkit.ProviderFaults.Operation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** SYN-024: the same engine/state/restart assertions around every actual provider adapter. */
class ProviderReleaseMatrixTest {
    enum Family {
        FILESYSTEM,
        SFTP,
        WEBDAV,
        FTP,
        FTPS,
        DROPBOX
    }

    record Backend(StorageProviderFactory factory, Map<String, String> config, Credentials credentials) {}

    private static final String PASSPHRASE = "provider matrix disposable passphrase";
    private static final WireSize SIZE = new WireSize(WireSize.MIN);

    @TempDir
    static Path servers;

    private static SftpTestServer sftp;
    private static WebDavTestServer webdav;
    private static FtpTestServer ftp;
    private static FakeDropbox dropbox;
    private static Path certificate;

    @BeforeAll
    static void start() throws Exception {
        certificate = servers.resolve("server.p12");
        Process keytool = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "keytool")
                                .toString(),
                        "-genkeypair",
                        "-alias",
                        "matrix",
                        "-keyalg",
                        "EC",
                        "-groupname",
                        "secp256r1",
                        "-dname",
                        "CN=localhost",
                        "-ext",
                        "SAN=ip:127.0.0.1,dns:localhost",
                        "-validity",
                        "2",
                        "-storetype",
                        "PKCS12",
                        "-keystore",
                        certificate.toString(),
                        "-storepass",
                        "changeit")
                .redirectErrorStream(true)
                .start();
        keytool.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
        assertEquals(0, keytool.waitFor(), "test certificate generation");
        sftp = SftpTestServer.start(servers.resolve("sftp"), null);
        webdav = WebDavTestServer.start();
        ftp = FtpTestServer.start(servers.resolve("ftp"), certificate, "changeit");
        dropbox = FakeDropbox.start(servers.resolve("dropbox"));
    }

    @AfterAll
    static void stop() {
        if (sftp != null) sftp.close();
        if (webdav != null) webdav.close();
        if (ftp != null) ftp.close();
        if (dropbox != null) dropbox.close();
    }

    private static Backend backend(Family family, Path dir) {
        String repo = "/matrix-" + UUID.randomUUID();
        return switch (family) {
            case FILESYSTEM ->
                new Backend(
                        new LocalStorageProviderFactory(),
                        Map.of("root", dir.resolve("store").toString()),
                        Credentials.none());
            case SFTP ->
                new Backend(
                        new SftpStorageProviderFactory(),
                        sftp.config(repo),
                        Credentials.of(Map.of("password", SftpTestServer.PASSWORD)));
            case WEBDAV ->
                new Backend(
                        new WebDavStorageProviderFactory(),
                        Map.of("url", webdav.url() + repo, "user", WebDavTestServer.USER, "allowHttp", "true"),
                        Credentials.of(Map.of("password", WebDavTestServer.PASSWORD)));
            case FTP, FTPS ->
                new Backend(
                        new FtpStorageProviderFactory(),
                        ftp.config(repo, family == Family.FTPS, certificate),
                        Credentials.of(Map.of("password", FtpTestServer.PASSWORD, "trustStorePassword", "changeit")));
            case DROPBOX ->
                new Backend(
                        new DropboxStorageProviderFactory(),
                        dropbox.config(repo),
                        Credentials.of(Map.of(
                                "refreshToken",
                                FakeDropbox.REFRESH_TOKEN,
                                "trustStorePassword",
                                FakeDropbox.STORE_PASSWORD)));
        };
    }

    static Stream<Arguments> cases() {
        return Stream.of(Family.values())
                .flatMap(family -> Stream.of(Fault.values())
                        .filter(fault -> fault != Fault.NONE)
                        .map(fault -> Arguments.of(family, fault)));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("cases")
    void retainedWorkConvergesAfterTheSameFault(Family family, Fault fault, @TempDir Path dir) throws Exception {
        Backend backend = backend(family, dir);
        ProviderFaults authorFaults = new ProviderFaults();
        ProviderFaults readerFaults = new ProviderFaults();
        Providers authorProviders = Providers.of(List.of(authorFaults.wrap(backend.factory())));
        Providers readerProviders = Providers.of(List.of(readerFaults.wrap(backend.factory())));
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Files.writeString(a.resolve("changed.txt"), "before");
        Files.writeString(a.resolve("survivor.txt"), "must never disappear");
        try (Workspace author = Workspace.init(
                a,
                backend.factory().id(),
                backend.config(),
                PASSPHRASE.toCharArray(),
                SIZE,
                authorProviders,
                backend.credentials())) {
            assertTrue(new Publisher(author).publish().published());
            try (Workspace reader = Workspace.connect(
                    b,
                    backend.factory().id(),
                    backend.config(),
                    author.config().repoId(),
                    PASSPHRASE.toCharArray(),
                    readerProviders,
                    backend.credentials())) {
                receive(reader);
                assertEquals("before", Files.readString(b.resolve("changed.txt")));
                byte[] changed = new byte[SIZE.payloadCapacity() + 123];
                new Random(24).nextBytes(changed);
                Files.write(a.resolve("changed.txt"), changed);
                boolean receivingFault = fault == Fault.CORRUPTION || fault == Fault.DELAYED_LISTING;
                if (!receivingFault) {
                    authorFaults.arm(fault, Operation.PUT);
                    if (fault == Fault.UNKNOWN_WRITE) {
                        assertTrue(
                                new Publisher(author).publish().published(),
                                "unknown writes are read back before success");
                    } else if (fault == Fault.PARTITION) {
                        Publisher.Outcome pending = new Publisher(author).publish();
                        assertFalse(pending.published());
                        assertTrue(
                                pending.notes().stream().anyMatch(note -> note.contains("Check connectivity")),
                                "a retryable pending outcome explains the failure");
                        assertFalse(author.state()
                                .transaction(tx -> tx.outbox().unfinished())
                                .isEmpty());
                    } else {
                        StorageException error =
                                assertThrows(StorageException.class, () -> new Publisher(author).publish());
                        assertTrue(error.getMessage().contains(error.kind().recoveryAdvice()), error.getMessage());
                        if (fault == Fault.THROTTLE) {
                            assertEquals(
                                    Duration.ofSeconds(7), error.retryAfter().orElseThrow());
                        }
                        assertFalse(
                                author.state()
                                        .transaction(tx -> tx.outbox().unfinished())
                                        .isEmpty(),
                                "failed upload stays durable");
                    }
                    assertTrue(authorFaults.hits() > 0, "the selected failure was reached");
                    receive(reader);
                    if (fault != Fault.UNKNOWN_WRITE) {
                        assertEquals(
                                "before",
                                Files.readString(b.resolve("changed.txt")),
                                "unpublished content must not apply");
                    }
                    authorFaults.heal();
                } else {
                    assertTrue(new Publisher(author).publish().published());
                    if (fault == Fault.CORRUPTION) {
                        assertTrue(
                                new Indexer(reader).poll().indexed() > 0, "metadata is indexed before data corruption");
                        // Start a new pass so apply must actually fetch the damaged content.
                        // The first pass can hand already verified bytes to its own apply.
                        assertEquals(0, new Indexer(reader).poll().indexed(), "no additional publication");
                        readerFaults.arm(fault, Operation.GET);
                        Applier.Report report = new Applier(reader).apply();
                        assertFalse(
                                report.notes().isEmpty(), "damaged authenticated bytes produce a visible diagnostic");
                    } else {
                        readerFaults.arm(fault, Operation.LIST);
                        receive(reader);
                    }
                    assertTrue(readerFaults.hits() > 0, "the selected failure was reached");
                    assertEquals(
                            "before",
                            Files.readString(b.resolve("changed.txt")),
                            "failure cannot replace good local bytes");
                    readerFaults.heal();
                }
                assertEquals("must never disappear", Files.readString(b.resolve("survivor.txt")));
            }
        }
        // Reopen real H2 state and provider sessions: healing cannot rely on in-memory engine state.
        try (Workspace author = Workspace.open(a, PASSPHRASE.toCharArray(), authorProviders, backend.credentials());
                Workspace reader =
                        Workspace.open(b, PASSPHRASE.toCharArray(), readerProviders, backend.credentials())) {
            for (int attempt = 0; attempt < 3; attempt++) {
                new Publisher(author).publish();
                receive(reader);
            }
            assertArrayEquals(
                    Files.readAllBytes(a.resolve("changed.txt")), Files.readAllBytes(b.resolve("changed.txt")));
            assertEquals("must never disappear", Files.readString(b.resolve("survivor.txt")));
            assertTrue(
                    author.state().transaction(tx -> tx.outbox().unfinished()).isEmpty());
            assertEquals(
                    new Indexer(author).snapshot().headsByPath(),
                    new Indexer(reader).snapshot().headsByPath());
            assertTrue(new Verifier(author).verify().ok());
            assertTrue(new Verifier(reader).verify().ok());
            if (fault != Fault.CORRUPTION && fault != Fault.DELAYED_LISTING && fault != Fault.UNKNOWN_WRITE) {
                assertTrue(authorFaults.identicalRetries() > 0, "restart retried the frozen object bytes");
            }
        }
    }

    private static void receive(Workspace workspace) throws Exception {
        new Indexer(workspace).poll();
        new Applier(workspace).apply();
    }
}
