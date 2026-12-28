package io.fginc.syncr.storage.online;

import io.fginc.syncr.storage.spi.*;
import io.fginc.syncr.storage.spi.ProviderForm;
import io.fginc.syncr.storage.spi.ProviderForm.Control;
import io.fginc.syncr.storage.spi.ProviderForm.Field;
import java.util.List;
import java.util.Map;

public final class S3Factory implements StorageProviderFactory {
    @Override
    public ProviderForm form() {
        return new ProviderForm(
                "Amazon S3 (experimental)",
                "Not yet tested on a live account. Use an existing bucket in the configured region.",
                List.of(
                        new Field("root", "Bucket and optional prefix", Control.TEXT, true, "my-bucket/syncr")
                                .matching("[a-z0-9][a-z0-9.\\-]{1,61}[a-z0-9](?:/.*)?"),
                        new Field(
                                "region",
                                "AWS region",
                                Control.TEXT,
                                true,
                                false,
                                "us-east-1",
                                "[a-z0-9\\-]+",
                                0,
                                List.of()),
                        new Field("accessKeyId", "Access key ID", Control.PASSWORD, true, "AWS access key"),
                        new Field("secretAccessKey", "Secret access key", Control.PASSWORD, true, "AWS secret"),
                        new Field(
                                "sessionToken",
                                "Session token",
                                Control.PASSWORD,
                                false,
                                "For temporary credentials")));
    }

    @Override
    public String id() {
        return "s3";
    }

    @Override
    public int spiMajorVersion() {
        return Providers.SPI_MAJOR_VERSION;
    }

    @Override
    public StorageProvider open(Map<String, String> config, Credentials credentials) {
        return new S3Store(config.getOrDefault("root", ""), credentials);
    }
}
