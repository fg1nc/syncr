package io.fginc.syncr.storage.spi;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;

/**
 * The installed provider factories. Startup rejects duplicate ids and
 * incompatible SPI versions instead of picking one silently.
 */
public final class Providers {

    public static final int SPI_MAJOR_VERSION = 1;

    private final Map<String, StorageProviderFactory> byId;

    private Providers(Map<String, StorageProviderFactory> byId) {
        this.byId = Map.copyOf(byId);
    }

    private static volatile Providers installed;

    /** Install the application's compiled registry once, before starting any command or daemon. */
    public static synchronized void install(Providers registry) {
        if (installed != null && installed != registry)
            throw new IllegalStateException("Storage registry already installed");
        installed = java.util.Objects.requireNonNull(registry);
    }

    /** Standalone library users and module tests retain service discovery. */
    public static Providers discover() {
        Providers registry = installed;
        if (registry != null) return registry;
        return of(ServiceLoader.load(StorageProviderFactory.class).stream()
                .map(ServiceLoader.Provider::get)
                .toList());
    }

    public static Providers of(Collection<? extends StorageProviderFactory> factories) {
        Map<String, StorageProviderFactory> byId = new LinkedHashMap<>();
        for (StorageProviderFactory factory : factories) {
            if (factory.spiMajorVersion() != SPI_MAJOR_VERSION) {
                throw new StorageException(
                        FailureKind.UNSUPPORTED,
                        "provider " + factory.id() + " targets SPI " + factory.spiMajorVersion()
                                + ", this build speaks " + SPI_MAJOR_VERSION);
            }
            if (byId.putIfAbsent(factory.id(), factory) != null) {
                throw new StorageException(
                        FailureKind.INVALID_CONFIGURATION,
                        "two providers claim the id " + factory.id() + ": "
                                + byId.get(factory.id()).getClass().getName() + " and "
                                + factory.getClass().getName());
            }
        }
        return new Providers(byId);
    }

    public Optional<StorageProviderFactory> factory(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    public Set<String> ids() {
        return byId.keySet();
    }
}
