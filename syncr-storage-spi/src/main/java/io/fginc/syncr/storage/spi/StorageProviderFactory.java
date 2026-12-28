package io.fginc.syncr.storage.spi;

import java.util.Map;

/**
 * Discovered through {@link java.util.ServiceLoader}. A factory declares a
 * stable id, the SPI major version it was built against, and opens sessions.
 * Installation is deliberate and trusted: same-process plugins are not a
 * sandbox (ADR-010).
 */
public interface StorageProviderFactory {

    /** Stable identifier such as {@code filesystem} or {@code webdav}; unique per installation. */
    String id();

    /** Setup controls in display order. Older plugins may continue to supply raw configuration. */
    default ProviderForm form() {
        return new ProviderForm(id(), "Keys as the provider documents them.", java.util.List.of());
    }

    /** The {@link Providers#SPI_MAJOR_VERSION} this plugin targets; mismatches are rejected at startup. */
    int spiMajorVersion();

    /**
     * Opens a bounded-resource session. Configuration is validated here and
     * never logged together with credentials.
     *
     * @throws StorageException with {@link FailureKind#INVALID_CONFIGURATION} for a rejected configuration
     */
    StorageProvider open(Map<String, String> config, Credentials credentials);
}
