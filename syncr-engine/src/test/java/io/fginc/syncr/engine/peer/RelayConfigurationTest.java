package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Protected relay configuration: pinned operator keys on disk, credential bytes elsewhere. */
class RelayConfigurationTest {
    @TempDir
    Path dir;

    private static final String REPO = "44".repeat(16);

    @Test
    void configurationRoundTripsAndStaysOwnerOnlyWithoutCredentialBytes() throws Exception {
        RelayFixture fixture = new RelayFixture(dir.resolve("operator"));
        Path configDir = dir.resolve("config");
        RelayCredential credential = fixture.credential(REPO, "55".repeat(32), "66".repeat(32));
        var address = new java.net.InetSocketAddress("relay.example.org", 9443);
        RelayConfiguration.Entry entry = fixture.install(configDir, credential, address);

        RelayConfiguration loaded = RelayConfiguration.load(configDir);
        assertEquals(List.of(entry), loaded.entries());
        assertEquals(entry, loaded.find(REPO).orElseThrow());
        assertTrue(loaded.find("00".repeat(16)).isEmpty());
        assertEquals("relay.example.org:9443", entry.address());
        assertEquals(credential, RelayConfiguration.credential(configDir, entry));

        Path file = RelayConfiguration.file(configDir);
        String text = Files.readString(file);
        assertFalse(text.contains(java.util.HexFormat.of().formatHex(credential.signature())));
        assertFalse(text.contains(credential.claims().credentialId()));
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertEquals(
                    "rw-------",
                    java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
            assertEquals(
                    "rwx------",
                    java.nio.file.attribute.PosixFilePermissions.toString(
                            Files.getPosixFilePermissions(RelayConfiguration.directory(configDir))));
        }
        assertTrue(RelayConfiguration.exists(configDir));
        assertTrue(RelayConfiguration.load(dir.resolve("empty")).entries().isEmpty());

        RelayConfiguration without = loaded.without(REPO);
        without.save(configDir);
        assertTrue(RelayConfiguration.load(configDir).entries().isEmpty());
    }

    @Test
    void entriesRejectUnusableRoutesAndAnyCredentialPathOutsideTheRelayDirectory() throws Exception {
        RelayFixture fixture = new RelayFixture(dir.resolve("operator"));
        var address = new java.net.InetSocketAddress("relay.example.org", 9443);
        assertThrows(IllegalArgumentException.class, () -> fixture.entry(REPO, address, "../../peer/identity"));
        assertThrows(IllegalArgumentException.class, () -> fixture.entry(REPO, address, "sub/dir.credential"));
        assertThrows(IllegalArgumentException.class, () -> fixture.entry(REPO, address, ""));
        assertThrows(IllegalArgumentException.class, () -> fixture.entry("44", address, "a.credential"));
        assertThrows(
                IllegalArgumentException.class, () -> fixture.entry(REPO, address, "a.credential", "not-a-relay-id"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new RelayConfiguration.Entry(
                        REPO, "", 9443, fixture.relayId, fixture.issuer.getPublic(), "a.credential", true));
        assertThrows(
                IllegalArgumentException.class,
                () -> new RelayConfiguration.Entry(
                        REPO, "relay", 0, fixture.relayId, fixture.issuer.getPublic(), "a.credential", true));
        assertThrows(
                IllegalArgumentException.class,
                () -> new RelayConfiguration.Entry(
                        REPO,
                        "relay",
                        9443,
                        fixture.relayId,
                        KeyPairGenerator.getInstance("RSA").generateKeyPair().getPublic(),
                        "a.credential",
                        true));
        assertThrows(
                IllegalArgumentException.class,
                () -> new RelayConfiguration(
                        List.of(fixture.entry(REPO, address, "a.credential"), fixture.entry(REPO, address, "b"))));
    }

    @Test
    void anUnsupportedOrRewrittenFileIsPreservedRatherThanGuessed() throws Exception {
        RelayFixture fixture = new RelayFixture(dir.resolve("operator"));
        Path configDir = dir.resolve("config");
        var address = new java.net.InetSocketAddress("relay.example.org", 9443);
        new RelayConfiguration(List.of(fixture.entry(REPO, address, "a.credential"))).save(configDir);
        Path file = RelayConfiguration.file(configDir);

        Files.writeString(file, Files.readString(file).replace("version=1", "version=2"));
        assertThrows(java.io.IOException.class, () -> RelayConfiguration.load(configDir));

        Files.writeString(
                file, Files.readString(file).replace("version=2", "version=1").replace("count=1", "count=2"));
        assertThrows(java.io.IOException.class, () -> RelayConfiguration.load(configDir));
    }
}
