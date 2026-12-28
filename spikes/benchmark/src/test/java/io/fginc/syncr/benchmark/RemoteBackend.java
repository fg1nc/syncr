package io.fginc.syncr.benchmark;

import io.fginc.syncr.storage.ftp.FtpStorageProviderFactory;
import io.fginc.syncr.storage.ftp.FtpTestServer;
import io.fginc.syncr.storage.sftp.SftpStorageProviderFactory;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.StorageProviderFactory;
import io.fginc.syncr.storage.webdav.WebDavStorageProviderFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A repository location on a server reached over a socket, behind a {@link DelayedLink}. WebDAV is
 * Apache httpd and SFTP is OpenSSH, both from {@code docker/compose.yaml}; FTP is the in-process
 * Apache FtpServer the provider's own tests use.
 */
record RemoteBackend(
        String label,
        StorageProviderFactory factory,
        Map<String, String> config,
        Credentials credentials,
        List<AutoCloseable> held)
        implements AutoCloseable {

    enum Kind {
        WEBDAV,
        SFTP,
        FTP
    }

    private static final String COMPOSE_USER = "syncr";
    private static final String COMPOSE_PASSWORD = "syncr-test";
    private static final int COMPOSE_WEBDAV_PORT = 8081;
    private static final int COMPOSE_SSH_PORT = 2222;

    static RemoteBackend open(Kind kind, int roundTripMillis, Path scratch) throws IOException {
        return switch (kind) {
            case WEBDAV -> webdav(roundTripMillis);
            case SFTP -> sftp(roundTripMillis, scratch);
            case FTP -> ftp(roundTripMillis, scratch);
        };
    }

    private static RemoteBackend webdav(int roundTripMillis) throws IOException {
        DelayedLink link = DelayedLink.start(loopback(), 0, COMPOSE_WEBDAV_PORT, roundTripMillis);
        return new RemoteBackend(
                "webdav (Apache httpd 2.4 mod_dav)",
                new WebDavStorageProviderFactory(),
                Map.of(
                        WebDavStorageProviderFactory.URL,
                        "http://127.0.0.1:" + link.port() + "/dav/benchmark-" + UUID.randomUUID(),
                        WebDavStorageProviderFactory.USER,
                        COMPOSE_USER,
                        WebDavStorageProviderFactory.ALLOW_HTTP,
                        "true"),
                Credentials.of(Map.of(WebDavStorageProviderFactory.PASSWORD, COMPOSE_PASSWORD)),
                List.of(link));
    }

    private static RemoteBackend sftp(int roundTripMillis, Path scratch) throws IOException {
        DelayedLink link = DelayedLink.start(loopback(), 0, COMPOSE_SSH_PORT, roundTripMillis);
        Path knownHosts = scratch.resolve("known_hosts-" + link.port());
        Files.createFile(knownHosts);
        Map<String, String> config = Map.of(
                SftpStorageProviderFactory.HOST,
                "127.0.0.1",
                SftpStorageProviderFactory.PORT,
                Integer.toString(link.port()),
                SftpStorageProviderFactory.USER,
                COMPOSE_USER,
                SftpStorageProviderFactory.ROOT,
                "/config/benchmark-" + UUID.randomUUID(),
                SftpStorageProviderFactory.KNOWN_HOSTS,
                knownHosts.toString());
        SftpStorageProviderFactory factory = new SftpStorageProviderFactory();
        factory.trust(config, factory.probe(config).fingerprint());
        return new RemoteBackend(
                "sftp (OpenSSH)",
                factory,
                config,
                Credentials.of(Map.of(SftpStorageProviderFactory.PASSWORD, COMPOSE_PASSWORD)),
                List.of(link));
    }

    /**
     * An FTP data connection goes to whatever port the server names, on the host the control
     * connection used. The server listens on 127.0.0.1 and the relays on ::1 under the same port
     * numbers, so a client that connects to ::1 stays behind the delay for its data as well.
     */
    private static RemoteBackend ftp(int roundTripMillis, Path scratch) throws IOException {
        List<Integer> passive = freePorts(8);
        FtpTestServer server =
                FtpTestServer.start(Files.createDirectories(scratch.resolve("ftp-" + UUID.randomUUID())), passive);
        List<AutoCloseable> held = new ArrayList<>();
        InetAddress far = InetAddress.getByName("::1");
        DelayedLink control = DelayedLink.start(far, 0, server.port(), roundTripMillis);
        held.add(control);
        for (int port : passive) {
            held.add(DelayedLink.start(far, port, port, roundTripMillis));
        }
        held.add(server);
        Map<String, String> config = new HashMap<>(server.config("/benchmark", false, null));
        config.put(FtpStorageProviderFactory.HOST, "::1");
        config.put(FtpStorageProviderFactory.PORT, Integer.toString(control.port()));
        return new RemoteBackend(
                "ftp (Apache FtpServer, in process)",
                new FtpStorageProviderFactory(),
                config,
                Credentials.of(Map.of(FtpStorageProviderFactory.PASSWORD, FtpTestServer.PASSWORD)),
                held);
    }

    private static InetAddress loopback() throws IOException {
        return InetAddress.getByName("127.0.0.1");
    }

    private static List<Integer> freePorts(int count) throws IOException {
        List<ServerSocket> probes = new ArrayList<>();
        try {
            for (int i = 0; i < count; i++) {
                probes.add(new ServerSocket(0));
            }
            return probes.stream().map(ServerSocket::getLocalPort).toList();
        } finally {
            for (ServerSocket probe : probes) {
                probe.close();
            }
        }
    }

    @Override
    public void close() throws IOException {
        for (AutoCloseable resource : held) {
            try {
                resource.close();
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("cannot stop " + label, e);
            }
        }
    }
}
