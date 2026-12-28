package io.fginc.syncr.storage.webdav;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ProviderForm;
import io.fginc.syncr.storage.spi.ProviderForm.Control;
import io.fginc.syncr.storage.spi.ProviderForm.Field;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.storage.spi.StorageProviderFactory;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Registered through {@code META-INF/services}. Configuration: {@code url}
 * (required, https); {@code user}; {@code proxy} ({@code host:port});
 * {@code trustStore} (PKCS12 or JKS file with the server's CA);
 * {@code allowHttp} (plain http, loopback tests only); {@code pageSize};
 * {@code timeoutSeconds}. Credentials: {@code password},
 * {@code trustStorePassword}.
 */
public final class WebDavStorageProviderFactory implements StorageProviderFactory {

    public static final String ID = "webdav";
    public static final String URL = "url";
    public static final String USER = "user";
    public static final String PROXY = "proxy";
    public static final String TRUST_STORE = "trustStore";
    public static final String ALLOW_HTTP = "allowHttp";
    public static final String PAGE_SIZE = "pageSize";
    public static final String TIMEOUT_SECONDS = "timeoutSeconds";
    public static final String PASSWORD = "password";
    public static final String TRUST_STORE_PASSWORD = "trustStorePassword";
    static final int DEFAULT_PAGE_SIZE = 1000;

    record Settings(
            URI url,
            Optional<String> user,
            Optional<String> proxy,
            Optional<Path> trustStore,
            int pageSize,
            Duration timeout) {}

    @Override
    public ProviderForm form() {
        return new ProviderForm(
                "WebDAV (Nextcloud, ownCloud, Apache, nginx)",
                "HTTPS only. A private CA is trusted through a trust store file.",
                List.of(
                        new Field(
                                URL,
                                "URL",
                                Control.HTTPS_URL,
                                true,
                                "https://cloud.example/remote.php/dav/files/alice/syncr"),
                        new Field(USER, "User", Control.TEXT, false, "alice"),
                        new Field(
                                TRUST_STORE,
                                "Trust store (.p12/.jks)",
                                Control.PATH,
                                false,
                                "for a private CA (optional)"),
                        new Field(PROXY, "Proxy", Control.TEXT, false, "host:port (optional)")
                                .matching("[^:\\s]+:[0-9]{1,5}"),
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
        return WebDavStorageProvider.open(settings(config), credentials);
    }

    static Settings settings(Map<String, String> config) {
        String raw = config.get(URL);
        if (raw == null || raw.isBlank()) {
            throw new StorageException(FailureKind.INVALID_CONFIGURATION, "webdav provider needs '" + URL + "'");
        }
        URI url;
        try {
            url = new URI(raw.endsWith("/") ? raw : raw + "/");
        } catch (URISyntaxException e) {
            throw new StorageException(FailureKind.INVALID_CONFIGURATION, "not a URL: " + raw);
        }
        boolean allowHttp = Boolean.parseBoolean(config.getOrDefault(ALLOW_HTTP, "false"));
        if (url.getHost() == null || url.getScheme() == null) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION, "the webdav url needs a scheme and a host: " + raw);
        }
        if (!url.getScheme().equals("https") && !(url.getScheme().equals("http") && allowHttp)) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION,
                    "webdav needs https (" + raw + "); plain http is only for a local test server with " + ALLOW_HTTP
                            + "=true");
        }
        if (url.getUserInfo() != null) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION,
                    "put the user in '" + USER + "' and the password in credentials, not in the url");
        }
        Optional<Path> trustStore = Optional.ofNullable(config.get(TRUST_STORE))
                .filter(s -> !s.isBlank())
                .map(Path::of);
        if (trustStore.isPresent() && !Files.isRegularFile(trustStore.get())) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION, "trust store " + trustStore.get() + " does not exist");
        }
        Optional<String> proxy = Optional.ofNullable(config.get(PROXY)).filter(s -> !s.isBlank());
        if (proxy.isPresent() && !proxy.get().matches("[^:]+:\\d+")) {
            throw new StorageException(FailureKind.INVALID_CONFIGURATION, PROXY + " must be host:port");
        }
        return new Settings(
                url,
                Optional.ofNullable(config.get(USER)).filter(s -> !s.isBlank()),
                proxy,
                trustStore,
                positive(config, PAGE_SIZE, DEFAULT_PAGE_SIZE),
                Duration.ofSeconds(positive(config, TIMEOUT_SECONDS, 60)));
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
