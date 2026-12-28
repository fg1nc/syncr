package io.fginc.syncr.storage.sftp;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ProviderForm;
import io.fginc.syncr.storage.spi.ProviderForm.Control;
import io.fginc.syncr.storage.spi.ProviderForm.Field;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.ServerTrust;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.storage.spi.StorageProviderFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Registered through {@code META-INF/services}. Configuration: {@code host},
 * {@code user}, {@code root} (required); {@code port} (22), {@code knownHosts}
 * ({@code ~/.ssh/known_hosts}), {@code identity} (a private key file; without
 * it the usual {@code ~/.ssh/id_*} keys are tried), {@code pageSize},
 * {@code timeoutSeconds}. Credentials: {@code password}, {@code keyPassphrase}.
 */
public final class SftpStorageProviderFactory implements StorageProviderFactory, ServerTrust {

    public static final String ID = "sftp";
    public static final String HOST = "host";
    public static final String PORT = "port";
    public static final String USER = "user";
    public static final String ROOT = "root";
    public static final String KNOWN_HOSTS = "knownHosts";
    public static final String IDENTITY = "identity";
    public static final String PAGE_SIZE = "pageSize";
    public static final String TIMEOUT_SECONDS = "timeoutSeconds";
    public static final String PASSWORD = "password";
    public static final String KEY_PASSPHRASE = "keyPassphrase";
    static final int DEFAULT_PAGE_SIZE = 1000;

    static {
        // SSHD adopts BouncyCastle as a JCE provider whenever it is on the class path, and it is:
        // syncr's own crypto uses bcprov's lightweight API for Argon2 and SHA-256. Registering a
        // security provider in a native image is a build-time act, so the image refuses at run time
        // the provider the JVM build accepts, and SSHD dies building its key exchanges before it
        // opens a socket. Telling both runtimes to leave it alone is what keeps them the
        // same program: the JDK's own providers cover every algorithm SSHD needs on Java 25, and
        // syncr's repository crypto never goes through the JCE at all, so nothing it writes or
        // reads changes. This runs before any SshClient exists, because nothing reaches SSHD
        // without coming through this factory first.
        org.apache.sshd.common.util.security.SecurityUtils.setAPrioriDisabledProvider(
                org.apache.sshd.common.util.security.SecurityUtils.BOUNCY_CASTLE, true);
    }

    /** What a session connects with; secrets stay in {@link Credentials}. */
    record Settings(
            String host,
            int port,
            String user,
            String root,
            Path knownHosts,
            Optional<Path> identity,
            int pageSize,
            Duration timeout) {}

    @Override
    public ProviderForm form() {
        return new ProviderForm(
                "SSH server (SFTP)",
                "A server syncr has not seen before is refused until you confirm its host key; keys in ~/.ssh are tried, or give a password.",
                List.of(
                        new Field(HOST, "Host", Control.TEXT, true, "myserver.example").matching("[^\\s\\/@]+"),
                        Field.number(PORT, "Port", 65535, 22),
                        new Field(USER, "User", Control.TEXT, true, "alice"),
                        new Field(ROOT, "Remote directory", Control.TEXT, true, "/home/alice/syncr").matching("/.*"),
                        new Field(IDENTITY, "Private key file", Control.PATH, false, "~/.ssh/id_ed25519 (optional)"),
                        new Field(KNOWN_HOSTS, "Known-hosts file", Control.PATH, false, "~/.ssh/known_hosts"),
                        new Field(PASSWORD, "Password", Control.PASSWORD, false, "if not using a key"),
                        new Field(KEY_PASSPHRASE, "Key passphrase", Control.PASSWORD, false, "if the key is encrypted"),
                        Field.number(PAGE_SIZE, "Objects per page", Integer.MAX_VALUE, DEFAULT_PAGE_SIZE),
                        Field.number(TIMEOUT_SECONDS, "Timeout in seconds", Integer.MAX_VALUE, 30)));
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public int spiMajorVersion() {
        return Providers.SPI_MAJOR_VERSION;
    }

    @Override
    public StorageProvider open(Map<String, String> config, Credentials credentials) {
        Settings settings = settings(config);
        return SftpStorageProvider.connect(settings, credentials);
    }

    @Override
    public Offer probe(Map<String, String> config) {
        return HostKeys.probe(settings(config, false));
    }

    @Override
    public Offer trust(Map<String, String> config, String fingerprint) {
        return HostKeys.trust(settings(config, false), fingerprint);
    }

    static Settings settings(Map<String, String> config) {
        return settings(config, true);
    }

    /**
     * @param knownHostsMustExist true when a session is about to be opened. Asking what a server
     *     offers is the one thing that still makes sense on a machine whose known-hosts file has
     *     never been written, and answering "add the key first" to someone who is trying to do
     *     exactly that helps nobody.
     */
    static Settings settings(Map<String, String> config, boolean knownHostsMustExist) {
        String host = required(config, HOST);
        String user = required(config, USER);
        String root = required(config, ROOT);
        int port = positive(config, PORT, 22);
        int pageSize = positive(config, PAGE_SIZE, DEFAULT_PAGE_SIZE);
        int timeout = positive(config, TIMEOUT_SECONDS, 30);
        Path knownHosts = Optional.ofNullable(config.get(KNOWN_HOSTS))
                .filter(s -> !s.isBlank())
                .map(Path::of)
                .orElseGet(() -> Path.of(System.getProperty("user.home"), ".ssh", "known_hosts"));
        if (knownHostsMustExist && !Files.isRegularFile(knownHosts)) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION,
                    "known-hosts file " + knownHosts + " does not exist; add the server's host key first");
        }
        Optional<Path> identity = Optional.ofNullable(config.get(IDENTITY))
                .filter(s -> !s.isBlank())
                .map(Path::of);
        if (identity.isPresent() && !Files.isRegularFile(identity.get())) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION, "identity file " + identity.get() + " does not exist");
        }
        if (!root.startsWith("/")) {
            throw new StorageException(FailureKind.INVALID_CONFIGURATION, ROOT + " must be an absolute remote path");
        }
        return new Settings(host, port, user, root, knownHosts, identity, pageSize, Duration.ofSeconds(timeout));
    }

    private static String required(Map<String, String> config, String key) {
        String value = config.get(key);
        if (value == null || value.isBlank()) {
            throw new StorageException(FailureKind.INVALID_CONFIGURATION, "sftp provider needs '" + key + "'");
        }
        return value;
    }

    private static int positive(Map<String, String> config, String key, int fallback) {
        String configured = config.get(key);
        if (configured == null || configured.isBlank()) {
            return fallback;
        }
        int value;
        try {
            value = Integer.parseInt(configured);
        } catch (NumberFormatException e) {
            throw new StorageException(FailureKind.INVALID_CONFIGURATION, key + " must be a number");
        }
        if (value < 1) {
            throw new StorageException(FailureKind.INVALID_CONFIGURATION, key + " must be positive");
        }
        return value;
    }
}
