package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class PeerConfigurationTest {
    @Test
    void roundTripsOwnerOnlyNonSecretPeerConfiguration(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path root = Files.createDirectories(dir.resolve("notes"));
        PeerConfiguration.Entry entry = new PeerConfiguration.Entry(
                root, "ab".repeat(32), "cd".repeat(16), "ef".repeat(16), "mini.local", 42_424, true);
        PeerConfiguration original =
                new PeerConfiguration(new PeerConfiguration.Listener("0.0.0.0", 42_425), List.of(entry));
        original.save(dir);

        PeerConfiguration loaded = PeerConfiguration.load(dir);
        assertEquals(original.listener(), loaded.listener());
        assertEquals(original.entries(), loaded.entries());
        assertFalse(Files.readString(PeerConfiguration.file(dir)).contains("passphrase"));
    }

    @Test
    void roundTripsDiscoverySettingsAndDefaultsToNotAnswering(@org.junit.jupiter.api.io.TempDir Path dir)
            throws Exception {
        PeerConfiguration silent = new PeerConfiguration(new PeerConfiguration.Listener("0.0.0.0", 42_425), List.of());
        assertFalse(silent.discovery().enabled(), "a daemon does not announce itself until it is asked to");
        silent.save(dir);
        assertFalse(PeerConfiguration.load(dir).discovery().enabled());

        PeerConfiguration.Discovering answering = new PeerConfiguration.Discovering(
                true, 4243, "239.255.42.43", "ff02::42:43", "mini", true, List.of("book.example.ts.net"));
        silent.withDiscovery(answering).save(dir);
        assertEquals(answering, PeerConfiguration.load(dir).discovery());

        assertThrows(
                IllegalArgumentException.class,
                () -> new PeerConfiguration.Discovering(
                        true, 4243, "239.255.42.43", "ff02::42:43", "x".repeat(65), true, List.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new PeerConfiguration.Discovering(true, 0, "239.255.42.43", "ff02::42:43", "", true, List.of()));
    }

    @Test
    void rejectsDuplicateRepositoriesAndInvalidAddresses(@org.junit.jupiter.api.io.TempDir Path dir) {
        Path first = dir.resolve("first");
        Path second = dir.resolve("second");
        String device = "ab".repeat(32);
        String repo = "cd".repeat(16);
        String actor = "ef".repeat(16);
        PeerConfiguration.Entry one = new PeerConfiguration.Entry(first, device, repo, actor, "", 0, true);
        PeerConfiguration.Entry two = new PeerConfiguration.Entry(second, "12".repeat(32), repo, actor, "", 0, true);
        assertThrows(
                IllegalArgumentException.class,
                () -> new PeerConfiguration(new PeerConfiguration.Listener("127.0.0.1", 0), List.of(one, two)));
        assertThrows(IllegalArgumentException.class, () -> new PeerConfiguration.Listener("127.0.0.1", 65_536));
    }
}
