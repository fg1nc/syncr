package io.fginc.syncr.storage.ftp;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.ftpserver.DataConnectionConfigurationFactory;
import org.apache.ftpserver.FtpServer;
import org.apache.ftpserver.FtpServerFactory;
import org.apache.ftpserver.ftplet.Authority;
import org.apache.ftpserver.ftplet.FtpException;
import org.apache.ftpserver.listener.ListenerFactory;
import org.apache.ftpserver.ssl.SslConfigurationFactory;
import org.apache.ftpserver.usermanager.PropertiesUserManagerFactory;
import org.apache.ftpserver.usermanager.impl.BaseUser;
import org.apache.ftpserver.usermanager.impl.WritePermission;

/**
 * An in-process Apache MINA FtpServer for the tests: one user with a home
 * directory on the local disk, plain FTP or explicit FTPS from a PKCS12
 * keystore (which then also serves as the client's trust store).
 */
public final class FtpTestServer implements AutoCloseable {

    public static final String USER = "ftpuser";
    public static final String PASSWORD = "correct-horse";

    private final FtpServer server;
    private final int port;
    private final Path home;

    private FtpTestServer(FtpServer server, int port, Path home) {
        this.server = server;
        this.port = port;
        this.home = home;
    }

    public static FtpTestServer start(Path dir) throws IOException {
        return start(dir, null, null);
    }

    /** Plain FTP whose data connections use only the given ports, for a test that relays them. */
    public static FtpTestServer start(Path dir, List<Integer> passivePorts) throws IOException {
        return start(dir, freePort(), null, null, passivePorts);
    }

    /** {@code keystore} null means plain FTP; otherwise explicit FTPS (AUTH TLS) on the same port. */
    public static FtpTestServer start(Path dir, Path keystore, String storePassword) throws IOException {
        return start(dir, freePort(), keystore, storePassword, List.of());
    }

    /** Plain FTP on a given port, for a server that comes back where a closed one was. */
    public static FtpTestServer start(Path dir, int port) throws IOException {
        return start(dir, port, null, null, List.of());
    }

    private static int freePort() throws IOException {
        try (ServerSocket probe = new ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    private static FtpTestServer start(
            Path dir, int port, Path keystore, String storePassword, List<Integer> passivePorts) throws IOException {
        Path home = Files.createDirectories(dir.resolve("ftp-home"));
        FtpServerFactory factory = new FtpServerFactory();
        ListenerFactory listener = new ListenerFactory();
        listener.setServerAddress("127.0.0.1");
        listener.setPort(port);
        if (!passivePorts.isEmpty()) {
            DataConnectionConfigurationFactory data = new DataConnectionConfigurationFactory();
            data.setPassivePorts(passivePorts.stream().map(String::valueOf).collect(Collectors.joining(",")));
            listener.setDataConnectionConfiguration(data.createDataConnectionConfiguration());
        }
        if (keystore != null) {
            SslConfigurationFactory ssl = new SslConfigurationFactory();
            ssl.setKeystoreFile(keystore.toFile());
            ssl.setKeystorePassword(storePassword);
            ssl.setKeystoreType("PKCS12");
            listener.setSslConfiguration(ssl.createSslConfiguration());
            listener.setImplicitSsl(false);
        }
        factory.addListener("default", listener.createListener());
        PropertiesUserManagerFactory users = new PropertiesUserManagerFactory();
        factory.setUserManager(users.createUserManager());
        BaseUser user = new BaseUser();
        user.setName(USER);
        user.setPassword(PASSWORD);
        user.setHomeDirectory(home.toString());
        user.setAuthorities(List.<Authority>of(new WritePermission()));
        try {
            factory.getUserManager().save(user);
        } catch (FtpException e) {
            throw new IOException(e);
        }
        FtpServer server = factory.createServer();
        try {
            server.start();
        } catch (FtpException e) {
            throw new IOException(e);
        }
        return new FtpTestServer(server, port, home);
    }

    public int port() {
        return port;
    }

    /** Where the remote root {@code /} lives on the local disk. */
    public Path home() {
        return home;
    }

    /** Provider configuration for a repository location beneath the remote root. */
    public Map<String, String> config(String remoteDir, boolean tls, Path trustStore) {
        Map<String, String> m = new java.util.HashMap<>();
        m.put(FtpStorageProviderFactory.HOST, "127.0.0.1");
        m.put(FtpStorageProviderFactory.PORT, Integer.toString(port));
        m.put(FtpStorageProviderFactory.USER, USER);
        m.put(FtpStorageProviderFactory.ROOT, remoteDir);
        m.put(FtpStorageProviderFactory.PROTOCOL, tls ? "ftps" : "ftp");
        if (!tls) {
            m.put(FtpStorageProviderFactory.ALLOW_INSECURE, "true");
        }
        if (trustStore != null) {
            m.put(FtpStorageProviderFactory.TRUST_STORE, trustStore.toString());
        }
        return m;
    }

    @Override
    public void close() {
        server.stop();
    }
}
