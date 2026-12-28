package io.fginc.syncr.ui;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.ServerTrust;
import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.storage.spi.StorageProviderFactory;
import java.util.Map;

/**
 * A backend that fails with an {@link Error} rather than an exception, which is
 * how a native image short of reflection metadata reports itself: opening
 * an SFTP session there throws {@code MissingReflectionRegistrationError} from
 * inside SSHD, and nothing along the way is a {@code RuntimeException}.
 *
 * <p>Registered through {@code META-INF/services} in this module's test resources
 * only, so it exists for {@code Providers.discover()} while the web UI's tests run
 * and nowhere else.
 */
public final class ExplodingProviderFactory implements StorageProviderFactory, ServerTrust {

    public static final String ID = "exploding";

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
        throw new NoClassDefFoundError("this backend cannot be opened in this image");
    }

    @Override
    public Offer probe(Map<String, String> config) {
        throw new NoClassDefFoundError("this backend cannot be opened in this image");
    }

    @Override
    public Offer trust(Map<String, String> config, String fingerprint) {
        throw new NoClassDefFoundError("this backend cannot be opened in this image");
    }
}
