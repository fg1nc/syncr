package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.Applier;
import io.fginc.syncr.engine.Indexer;
import io.fginc.syncr.engine.Publisher;
import io.fginc.syncr.engine.Verifier;
import io.fginc.syncr.engine.Workspace;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.Providers;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Explicitly invoked external-service smoke. No credentials are printed or copied to test output. */
@Tag("provider-live")
class ProviderLiveSmokeIT {
    @Test
    void twoClientsRoundTripAndReopenAgainstConfiguredService(@TempDir Path dir) throws Exception {
        String file = System.getenv("SYNCR_LIVE_PROVIDER_CONFIG");
        assertNotNull(file, "Set SYNCR_LIVE_PROVIDER_CONFIG to an owner-only disposable provider properties file.");
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(file))) {
            properties.load(in);
        }
        assertEquals(
                "true",
                properties.getProperty("disposable"),
                "The smoke configuration must explicitly set disposable=true.");
        String id = properties.getProperty("backend");
        assertNotNull(id, "The smoke configuration needs backend=filesystem|sftp|webdav|ftp|dropbox|s3|gdrive.");
        Map<String, String> config = new LinkedHashMap<>();
        Map<String, String> secretValues = new LinkedHashMap<>();
        for (String key : properties.stringPropertyNames()) {
            if (key.startsWith("provider.")) config.put(key.substring(9), properties.getProperty(key));
            if (key.startsWith("credential.")) secretValues.put(key.substring(11), properties.getProperty(key));
        }
        Credentials credentials = Credentials.of(secretValues);
        assertTrue(
                !id.equals("dropbox") || !config.containsKey("endpoint"),
                "Live Dropbox evidence must use the real Dropbox API, not a fake endpoint.");
        Providers providers = Providers.discover();
        assertTrue(providers.ids().contains(id), "Unknown backend in live-smoke configuration.");
        WireSize size = new WireSize(WireSize.MIN);
        String passphrase = "disposable live-smoke passphrase";
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Files.createDirectories(a.resolve("nested/empty-directory"));
        Files.write(a.resolve("empty.txt"), new byte[0]);
        Files.writeString(a.resolve("café.txt"), "provider smoke unicode");
        byte[] bytes = new byte[size.payloadCapacity() * 2 + 17];
        new Random(24).nextBytes(bytes);
        Files.write(a.resolve("nested/binary.dat"), bytes);
        String repository;
        try (Workspace author = Workspace.init(a, id, config, passphrase.toCharArray(), size, providers, credentials)) {
            repository = author.config().repoId().encoded();
            assertTrue(new Publisher(author).publish().published(), "initial publication");
            try (Workspace reader = Workspace.connect(
                    b, id, config, author.config().repoId(), passphrase.toCharArray(), providers, credentials)) {
                receive(reader);
                assertEquals(0, Files.size(b.resolve("empty.txt")));
                assertEquals("provider smoke unicode", Files.readString(b.resolve("café.txt")));
                assertTrue(Files.isDirectory(b.resolve("nested/empty-directory")));
                assertArrayEquals(bytes, Files.readAllBytes(b.resolve("nested/binary.dat")));
                Files.writeString(b.resolve("from-peer.txt"), "the second client can publish too");
                assertTrue(new Publisher(reader).publish().published());
                receive(author);
                assertEquals("the second client can publish too", Files.readString(a.resolve("from-peer.txt")));
                assertTrue(new Verifier(author).verify().ok());
                assertTrue(new Verifier(reader).verify().ok());
            }
        }
        try (Workspace reopened = Workspace.open(b, passphrase.toCharArray(), providers, credentials)) {
            assertTrue(new Verifier(reopened).verify().ok(), "fresh session reopens durable repository state");
        }
        // Random repository id helps operators remove this test's own namespace. No endpoint or credential is logged.
        System.out.println("LIVE_SMOKE backend=" + id + " protocol=" + config.getOrDefault("protocol", id)
                + " repository=" + repository + " status=passed");
    }

    private static void receive(Workspace workspace) throws Exception {
        for (int attempt = 0; attempt < 5; attempt++) {
            Indexer.PollReport indexed = new Indexer(workspace).poll();
            Applier.Report applied = new Applier(workspace).apply();
            assertEquals(0, indexed.invalid(), "live repository contains an invalid publication");
            if (indexed.pending() == 0 && applied.notes().isEmpty()) return;
            Thread.sleep(200);
        }
        throw new AssertionError("Provider smoke still has pending work after bounded retries.");
    }
}
