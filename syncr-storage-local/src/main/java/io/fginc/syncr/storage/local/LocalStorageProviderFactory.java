package io.fginc.syncr.storage.local;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ProviderForm;
import io.fginc.syncr.storage.spi.ProviderForm.Control;
import io.fginc.syncr.storage.spi.ProviderForm.Field;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.storage.spi.StorageProviderFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Registered through {@code META-INF/services}; configuration: {@code root} (required), {@code pageSize} (optional). */
public final class LocalStorageProviderFactory implements StorageProviderFactory {

    public static final String ID = "filesystem";
    public static final String ROOT = "root";
    public static final String PAGE_SIZE = "pageSize";
    static final int DEFAULT_PAGE_SIZE = 1000;

    @Override
    public ProviderForm form() {
        return new ProviderForm(
                "Folder on this machine or a mounted drive",
                "The repository is a directory of encrypted 1 MiB objects; any disk, USB stick or mounted share works.",
                List.of(
                        new Field(ROOT, "Directory", Control.DIRECTORY, true, "/Volumes/backup/syncr"),
                        Field.number(PAGE_SIZE, "Objects per page", Integer.MAX_VALUE, DEFAULT_PAGE_SIZE)));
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
        if (root == null || root.isBlank()) {
            throw new StorageException(FailureKind.INVALID_CONFIGURATION, "filesystem provider needs '" + ROOT + "'");
        }
        int pageSize = DEFAULT_PAGE_SIZE;
        String configured = config.get(PAGE_SIZE);
        if (configured != null) {
            try {
                pageSize = Integer.parseInt(configured);
            } catch (NumberFormatException e) {
                throw new StorageException(FailureKind.INVALID_CONFIGURATION, PAGE_SIZE + " must be a number");
            }
            if (pageSize < 1) {
                throw new StorageException(FailureKind.INVALID_CONFIGURATION, PAGE_SIZE + " must be positive");
            }
        }
        Path dir = Path.of(root);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new StorageException(FailureKind.INVALID_CONFIGURATION, "cannot create " + dir, null, e);
        }
        return new LocalStorageProvider(dir, pageSize);
    }
}
