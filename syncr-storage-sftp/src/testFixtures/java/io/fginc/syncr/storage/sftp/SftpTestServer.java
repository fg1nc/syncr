package io.fginc.syncr.storage.sftp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.List;
import java.util.Map;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.sftp.server.SftpEventListener;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;

/**
 * An in-process SFTP server on a free port with a virtual root, a password
 * user and an optional authorized key; writes a known-hosts file for its
 * own host key so tests exercise the strict verifier.
 */
public final class SftpTestServer implements AutoCloseable {

    public static final String USER = "tester";
    public static final String PASSWORD = "correct-horse";

    private final SshServer server;
    private final Path knownHosts;
    private final Path root;

    private final List<KeyPair> hostKeys;

    private SftpTestServer(SshServer server, Path knownHosts, Path root, List<KeyPair> hostKeys) {
        this.server = server;
        this.knownHosts = knownHosts;
        this.root = root;
        this.hostKeys = hostKeys;
    }

    /** A known-hosts file holding only the host key of the given JCA algorithm ("EC" or "RSA"), as OpenSSH would after one login. */
    public Path knownHostsWithOnly(String algorithm) throws IOException {
        Path file = knownHosts.resolveSibling("known_hosts_" + algorithm.toLowerCase(java.util.Locale.ROOT));
        StringBuilder lines = new StringBuilder();
        for (KeyPair pair : hostKeys) {
            if (pair.getPublic().getAlgorithm().equals(algorithm)) {
                lines.append("[127.0.0.1]:")
                        .append(server.getPort())
                        .append(' ')
                        .append(PublicKeyEntry.toString(pair.getPublic()))
                        .append('\n');
            }
        }
        Files.writeString(file, lines.toString(), StandardCharsets.UTF_8);
        return file;
    }

    /** Starts a server whose virtual root is {@code dir}; {@code authorized} may be null. */
    public static SftpTestServer start(Path dir, PublicKey authorized) throws IOException {
        return start(dir, authorized, null);
    }

    /** Starts a server with a listener for deterministic protocol-boundary fault injection. */
    public static SftpTestServer start(Path dir, PublicKey authorized, SftpEventListener listener) throws IOException {
        Path root = Files.createDirectories(dir.resolve("remote"));
        SshServer server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(0);
        // Two host keys, like a stock OpenSSH server: whichever the client asks for is offered.
        List<KeyPair> hostKeys;
        try {
            java.security.KeyPairGenerator ec = java.security.KeyPairGenerator.getInstance("EC");
            ec.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            java.security.KeyPairGenerator rsa = java.security.KeyPairGenerator.getInstance("RSA");
            rsa.initialize(2048);
            hostKeys = List.of(ec.generateKeyPair(), rsa.generateKeyPair());
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException(e);
        }
        server.setKeyPairProvider(new org.apache.sshd.common.keyprovider.MappedKeyPairProvider(hostKeys));
        server.setPasswordAuthenticator((user, password, session) -> USER.equals(user) && PASSWORD.equals(password));
        server.setPublickeyAuthenticator((user, key, session) ->
                authorized != null && USER.equals(user) && KeyUtils.compareKeys(authorized, key));
        SftpSubsystemFactory subsystem = new SftpSubsystemFactory();
        if (listener != null) {
            subsystem.addSftpEventListener(listener);
        }
        server.setSubsystemFactories(List.of(subsystem));
        server.setFileSystemFactory(new VirtualFileSystemFactory(root));
        server.start();
        Path knownHosts = dir.resolve("known_hosts");
        StringBuilder lines = new StringBuilder();
        for (KeyPair pair : hostKeys) {
            lines.append("[127.0.0.1]:")
                    .append(server.getPort())
                    .append(' ')
                    .append(PublicKeyEntry.toString(pair.getPublic()))
                    .append('\n');
        }
        Files.writeString(knownHosts, lines.toString(), StandardCharsets.UTF_8);
        return new SftpTestServer(server, knownHosts, root, hostKeys);
    }

    public int port() {
        return server.getPort();
    }

    /**
     * Drops every live connection while the server keeps listening.
     *
     * <p>What a network blip, a server restart or a laptop waking up looks like to a client that
     * is holding a session: the next call on it fails, and the next connection succeeds.
     */
    public void dropConnections() {
        for (var live : server.getActiveSessions()) {
            live.close(true);
        }
    }

    public Path knownHosts() {
        return knownHosts;
    }

    /** Where the remote root {@code /} lives on the local disk. */
    public Path root() {
        return root;
    }

    /** Provider configuration for a repository location beneath the remote root. */
    public Map<String, String> config(String remoteDir) {
        return Map.of(
                SftpStorageProviderFactory.HOST,
                "127.0.0.1",
                SftpStorageProviderFactory.PORT,
                Integer.toString(port()),
                SftpStorageProviderFactory.USER,
                USER,
                SftpStorageProviderFactory.ROOT,
                remoteDir,
                SftpStorageProviderFactory.KNOWN_HOSTS,
                knownHosts.toString());
    }

    /** {@code sftp://user@host:port/path}, the form the CLI takes as {@code --location}. */
    public String url(String remoteDir) {
        return "sftp://" + USER + "@127.0.0.1:" + port() + remoteDir;
    }

    @Override
    public void close() {
        try {
            server.stop(true);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
