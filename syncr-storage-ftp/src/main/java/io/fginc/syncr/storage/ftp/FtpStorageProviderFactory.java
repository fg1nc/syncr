package io.fginc.syncr.storage.ftp;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ProviderForm;
import io.fginc.syncr.storage.spi.ProviderForm.Control;
import io.fginc.syncr.storage.spi.ProviderForm.Field;
import io.fginc.syncr.storage.spi.Providers;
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
 * {@code user}, {@code root} (required); {@code port} (21);
 * {@code protocol} ({@code ftps}, the default, or {@code ftp});
 * {@code allowInsecure=true} is required for plain ftp; {@code trustStore}
 * (PKCS12/JKS with the server's CA); {@code pageSize};
 * {@code timeoutSeconds}. Credentials: {@code password},
 * {@code trustStorePassword}.
 */
public final class FtpStorageProviderFactory implements StorageProviderFactory {

    public static final String ID = "ftp";
    public static final String HOST = "host";
    public static final String PORT = "port";
    public static final String USER = "user";
    public static final String ROOT = "root";
    public static final String PROTOCOL = "protocol";
    public static final String ALLOW_INSECURE = "allowInsecure";
    public static final String TRUST_STORE = "trustStore";
    public static final String PAGE_SIZE = "pageSize";
    public static final String TIMEOUT_SECONDS = "timeoutSeconds";
    public static final String PASSWORD = "password";
    public static final String TRUST_STORE_PASSWORD = "trustStorePassword";
    static final int DEFAULT_PAGE_SIZE = 1000;

    record Settings(
            String host,
            int port,
            String user,
            String root,
            boolean tls,
            Optional<Path> trustStore,
            int pageSize,
            Duration timeout) {}

    @Override
    public ProviderForm form() {
        return new ProviderForm(
                "FTPS / FTP",
                "Explicit TLS with certificate checks by default. Plain FTP sends the password in clear and must be allowed explicitly.",
                List.of(
                        new Field(HOST, "Host", Control.TEXT, true, "ftp.example").matching("[^\\s\\/@]+"),
                        Field.number(PORT, "Port", 65535, 21),
                        new Field(USER, "User", Control.TEXT, true, "alice"),
                        new Field(ROOT, "Remote directory", Control.TEXT, true, "/syncr").matching("/.*"),
                        Field.choice(PROTOCOL, "Protocol", "ftps", ID),
                        new Field(
                                ALLOW_INSECURE,
                                "Allow plain FTP",
                                Control.CHECKBOX,
                                false,
                                "true to accept clear-text passwords"),
                        new Field(
                                TRUST_STORE,
                                "Trust store (.p12/.jks)",
                                Control.PATH,
                                false,
                                "for a private CA (optional)"),
                        new Field(PASSWORD, "Password", Control.PASSWORD, false, ""),
                        new Field(TRUST_STORE_PASSWORD, "Trust store password", Control.PASSWORD, false, ""),
                        Field.number(PAGE_SIZE, "Objects per page", Integer.MAX_VALUE, DEFAULT_PAGE_SIZE),
                        Field.number(TIMEOUT_SECONDS, "Timeout in seconds", Integer.MAX_VALUE, 60)));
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
        return FtpStorageProvider.connect(settings(config), credentials);
    }

    static Settings settings(Map<String, String> config) {
        String host = required(config, HOST);
        String user = required(config, USER);
        String root = required(config, ROOT);
        String protocol = config.getOrDefault(PROTOCOL, "ftps").toLowerCase(java.util.Locale.ROOT);
        boolean tls;
        switch (protocol) {
            case "ftps" -> tls = true;
            case "ftp" -> {
                if (!Boolean.parseBoolean(config.getOrDefault(ALLOW_INSECURE, "false"))) {
                    throw new StorageException(
                            FailureKind.INVALID_CONFIGURATION,
                            "plain ftp sends the password in clear; set " + ALLOW_INSECURE
                                    + "=true to accept that, or use ftps");
                }
                tls = false;
            }
            default -> throw new StorageException(FailureKind.INVALID_CONFIGURATION, PROTOCOL + " must be ftps or ftp");
        }
        Optional<Path> trustStore = Optional.ofNullable(config.get(TRUST_STORE))
                .filter(s -> !s.isBlank())
                .map(Path::of);
        if (trustStore.isPresent() && !Files.isRegularFile(trustStore.get())) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION, "trust store " + trustStore.get() + " does not exist");
        }
        if (!root.startsWith("/")) {
            throw new StorageException(FailureKind.INVALID_CONFIGURATION, ROOT + " must be an absolute remote path");
        }
        return new Settings(
                host,
                positive(config, PORT, 21),
                user,
                root.endsWith("/") && root.length() > 1 ? root.substring(0, root.length() - 1) : root,
                tls,
                trustStore,
                positive(config, PAGE_SIZE, DEFAULT_PAGE_SIZE),
                Duration.ofSeconds(positive(config, TIMEOUT_SECONDS, 60)));
    }

    private static String required(Map<String, String> config, String key) {
        String value = config.get(key);
        if (value == null || value.isBlank()) {
            throw new StorageException(FailureKind.INVALID_CONFIGURATION, "ftp provider needs '" + key + "'");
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
