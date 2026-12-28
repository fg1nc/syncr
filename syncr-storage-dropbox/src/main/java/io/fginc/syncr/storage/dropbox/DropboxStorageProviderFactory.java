package io.fginc.syncr.storage.dropbox;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ProviderForm;
import io.fginc.syncr.storage.spi.ProviderForm.Control;
import io.fginc.syncr.storage.spi.ProviderForm.Field;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.storage.spi.StorageProviderFactory;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Registered through {@code META-INF/services}. Configuration: {@code root}
 * (a folder path in Dropbox, required), {@code appKey} (may also come with
 * the credentials; {@link DropboxLogin#APP_KEY} when absent), {@code pageSize}, {@code timeoutSeconds}, and
 * {@code endpoint} (tests only: one base URL standing in for the API,
 * content and notify hosts). Credentials: {@code refreshToken} (required;
 * from {@code syncr dropbox login}), {@code appKey}, the key the token was
 * granted to.
 */
public final class DropboxStorageProviderFactory implements StorageProviderFactory {

    public static final String ID = "dropbox";
    public static final String ROOT = "root";
    public static final String APP_KEY = "appKey";
    public static final String REFRESH_TOKEN = "refreshToken";
    public static final String PAGE_SIZE = "pageSize";
    public static final String TIMEOUT_SECONDS = "timeoutSeconds";
    public static final String ENDPOINT = "endpoint";
    public static final String TRUST_STORE = "trustStore";
    public static final String TRUST_STORE_PASSWORD = "trustStorePassword";

    record Settings(
            String root,
            String appKey,
            Optional<String> endpoint,
            Optional<java.nio.file.Path> trustStore,
            Optional<String> trustStorePassword,
            int pageSize,
            Duration timeout) {}

    @Override
    public ProviderForm form() {
        return new ProviderForm(
                "Dropbox",
                "Sign in once with 'syncr dropbox login'; the refresh token goes into the credentials.",
                List.of(
                        new Field(APP_KEY, "App key", Control.TEXT, false, "only to use a Dropbox app of your own"),
                        new Field(ROOT, "Folder in Dropbox", Control.TEXT, true, DropboxLogin.DEFAULT_ROOT)
                                .matching("/.*"),
                        new Field(REFRESH_TOKEN, "Refresh token", Control.PASSWORD, true, "from 'syncr dropbox login'"),
                        Field.number(PAGE_SIZE, "Objects per page", Integer.MAX_VALUE, 1000),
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
        String root = config.get(ROOT);
        if (root == null || root.isBlank() || !root.startsWith("/")) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION,
                    "dropbox provider needs '" + ROOT + "', a folder path starting with /");
        }
        String appKey = Optional.ofNullable(config.get(APP_KEY))
                .filter(s -> !s.isBlank())
                .or(() -> credentials.get(APP_KEY))
                .orElse(DropboxLogin.APP_KEY);
        String refreshToken = credentials
                .get(REFRESH_TOKEN)
                .orElseThrow(() -> new StorageException(
                        FailureKind.AUTH_REQUIRED,
                        "dropbox needs a '" + REFRESH_TOKEN + "' credential; run 'syncr dropbox login'"));
        Optional<String> endpoint = Optional.ofNullable(config.get(ENDPOINT)).filter(s -> !s.isBlank());
        Optional<java.nio.file.Path> trustStore = Optional.ofNullable(config.get(TRUST_STORE))
                .filter(s -> !s.isBlank())
                .map(java.nio.file.Path::of);
        if (trustStore.isPresent() && !java.nio.file.Files.isRegularFile(trustStore.get())) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION, "trust store " + trustStore.get() + " does not exist");
        }
        Settings settings = new Settings(
                root.endsWith("/") && root.length() > 1 ? root.substring(0, root.length() - 1) : root,
                appKey,
                endpoint,
                trustStore,
                credentials.get(TRUST_STORE_PASSWORD),
                positive(config, PAGE_SIZE, 1000),
                Duration.ofSeconds(positive(config, TIMEOUT_SECONDS, 60)));
        return DropboxStorageProvider.open(settings, refreshToken);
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
