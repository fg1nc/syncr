package io.fginc.syncr.testkit;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.storage.spi.StorageProviderFactory;
import java.util.Map;

/**
 * Provider id {@code memory}: a {@link FaultyProvider} over a named in-memory
 * store, so several engine workspaces in one JVM can share a repository with
 * seeded faults. Configuration: {@code store} (required name), {@code faults}
 * ({@code none}, {@code partition} or {@code hostile}), {@code seed}. See {@link MemoryStores}.
 */
public final class MemoryStorageProviderFactory implements StorageProviderFactory {

    public static final String ID = "memory";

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
        String name = config.get("store");
        if (name == null || name.isBlank()) {
            throw new StorageException(FailureKind.INVALID_CONFIGURATION, "memory provider needs 'store'");
        }
        FaultConfig faults = switch (config.getOrDefault("faults", "none")) {
            case "hostile" -> FaultConfig.hostile().withCrash(0);
            case "partition" -> new FaultConfig(1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 4);
            default -> FaultConfig.none();
        };
        long seed = Long.parseLong(config.getOrDefault("seed", "0"));
        FaultyProvider provider = MemoryStores.open(name, faults, seed);
        if (Boolean.parseBoolean(config.getOrDefault("longPoll", "false"))) {
            provider.enableLongPoll();
        }
        return provider;
    }
}
