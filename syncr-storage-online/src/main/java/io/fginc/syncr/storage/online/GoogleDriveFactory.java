package io.fginc.syncr.storage.online;

import io.fginc.syncr.storage.spi.*;
import io.fginc.syncr.storage.spi.ProviderForm;
import io.fginc.syncr.storage.spi.ProviderForm.Control;
import io.fginc.syncr.storage.spi.ProviderForm.Field;
import java.util.List;
import java.util.Map;

public final class GoogleDriveFactory implements StorageProviderFactory {
    @Override
    public ProviderForm form() {
        return new ProviderForm(
                "Google Drive (experimental)",
                "Not yet tested on a live account. Use an existing folder and OAuth credentials with read and write access.",
                List.of(
                        new Field("root", "Folder ID", Control.TEXT, true, "ID after /folders/ in the URL")
                                .matching("[A-Za-z0-9_\\-]+"),
                        new Field("clientId", "Client ID", Control.PASSWORD, true, "Google OAuth client"),
                        new Field("clientSecret", "Client secret", Control.PASSWORD, true, "Google OAuth secret"),
                        new Field("refreshToken", "Refresh token", Control.PASSWORD, true, "Offline access")));
    }

    @Override
    public String id() {
        return "gdrive";
    }

    @Override
    public int spiMajorVersion() {
        return Providers.SPI_MAJOR_VERSION;
    }

    @Override
    public StorageProvider open(Map<String, String> config, Credentials credentials) {
        return new GoogleDriveStore(config.getOrDefault("root", ""), credentials);
    }
}
