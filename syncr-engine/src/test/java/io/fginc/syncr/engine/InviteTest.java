package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.WireSize;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class InviteTest {
    // A real identifier: the encoding has structure, so a hand-written string is not one.
    private static final String REPO =
            Identifier.random(io.fginc.syncr.crypto.RandomSource.secure()).toString();

    private static Invite dropbox(Optional<String> passphrase) {
        return new Invite("dropbox", Map.of("root", "/Apps/syncr/notes"), REPO, passphrase);
    }

    @Test
    void anInviteRoundTripsThroughItsEncodedForm() {
        Invite original = new Invite(
                "sftp",
                Map.of("host", "files.example", "port", "2222", "user", "vincent", "root", "/srv/syncr"),
                REPO,
                Optional.of("a passphrase with spaces & an ampersand"));
        Invite decoded = Invite.decode(original.encode());
        assertEquals(original, decoded);
        assertEquals(
                "a passphrase with spaces & an ampersand", decoded.passphrase().orElseThrow());
    }

    @Test
    void separatorsAndUnicodeInAValueSurviveTheRoundTrip() {
        Invite original = new Invite(
                "dropbox", Map.of("root", "/Dossier partagé/été=hiver&suite"), REPO, Optional.of("mot=de&passe"));
        assertEquals(original, Invite.decode(original.encode()));
    }

    @Test
    void theEncodedFormIsOneTokenSafeForAQrCode() {
        String encoded = dropbox(Optional.of("secret")).encode();
        assertTrue(encoded.startsWith(Invite.PREFIX), encoded);
        String token = encoded.substring(Invite.PREFIX.length());
        assertTrue(token.matches("[A-Za-z0-9_-]+"), token);
    }

    @Test
    void anInviteBuiltFromARootKeepsOnlyTheFieldsThatLocateIt() {
        Map<String, String> provider = new LinkedHashMap<>();
        provider.put("host", "files.example");
        provider.put("port", "2222");
        provider.put("user", "vincent");
        provider.put("root", "/srv/syncr");
        // Local paths and operator credentials must never travel.
        provider.put("identity", "/Users/vincent/.ssh/id_ed25519");
        provider.put("knownHosts", "/Users/vincent/.ssh/known_hosts");
        Config config = new Config(Identifier.parse(REPO), new WireSize(WireSize.MIN), "sftp", provider);
        assertEquals(REPO, config.repoId().toString());

        Invite invite = Invite.of(config, Optional.empty());
        assertEquals(
                Map.of("host", "files.example", "port", "2222", "user", "vincent", "root", "/srv/syncr"),
                invite.location());
        assertFalse(invite.encode().contains("id_ed25519"));
        assertFalse(invite.encode().contains("known"));
    }

    @Test
    void theInviteCarriesTheParentBecauseConnectAppendsTheRepositoryIdItself() {
        // A root stores where its own repository lives, so its recorded path already ends
        // with the id. Passing that straight through would look one level too deep.
        Identifier id = Identifier.random(io.fginc.syncr.crypto.RandomSource.secure());
        Config config = new Config(id, new WireSize(WireSize.MIN), "filesystem", Map.of("root", "/srv/backups/" + id));
        assertEquals(
                "/srv/backups", Invite.of(config, Optional.empty()).location().get("root"));
    }

    @Test
    void filesystemInvitesKeepWindowsParentsOnEveryPlatform() {
        Map<String, String> parents = Map.of(
                "C:\\shared files\\été\\" + REPO, "C:\\shared files\\été",
                "\\\\server\\share\\" + REPO + "\\", "\\\\server\\share",
                "C:\\" + REPO, "C:\\",
                "C:/" + REPO, "C:/",
                "C:\\archive\\prefix-" + REPO, "C:\\archive\\prefix-" + REPO);
        parents.forEach((scoped, parent) -> {
            Config config = new Config(
                    Identifier.parse(REPO), new WireSize(WireSize.MIN), "filesystem", Map.of("root", scoped));
            Invite invite = Invite.of(config, Optional.empty());
            assertEquals(parent, Invite.decode(invite.encode()).location().get("root"), scoped);
        });
    }

    @Test
    void backslashesAreLiteralInRemoteRoots() {
        String remote = "/srv/archive\\" + REPO;
        Config config = new Config(Identifier.parse(REPO), new WireSize(WireSize.MIN), "sftp", Map.of("root", remote));
        assertEquals(remote, Invite.of(config, Optional.empty()).location().get("root"));
    }

    @Test
    void aRootThatDoesNotEndWithTheRepositoryIdIsLeftAlone() {
        Identifier id = Identifier.random(io.fginc.syncr.crypto.RandomSource.secure());
        Config config = new Config(id, new WireSize(WireSize.MIN), "filesystem", Map.of("root", "/srv/backups"));
        assertEquals(
                "/srv/backups", Invite.of(config, Optional.empty()).location().get("root"));
    }

    @Test
    void theDropboxAppThatOwnsTheFolderTravelsBecauseNoOtherAppSeesIt() {
        Identifier id = Identifier.random(io.fginc.syncr.crypto.RandomSource.secure());
        Config config =
                new Config(id, new WireSize(WireSize.MIN), "dropbox", Map.of("root", "/notes/" + id, "appKey", "mine"));
        assertEquals(
                Map.of("root", "/notes", "appKey", "mine"),
                Invite.of(config, Optional.empty()).location());
    }

    @Test
    void aProviderConfigKeyNobodyHasClassifiedIsRefusedRatherThanShared() {
        // The allowlist fails closed: a new key is excluded until someone decides it belongs.
        assertThrows(
                IllegalArgumentException.class,
                () -> new Invite("dropbox", Map.of("root", "/x", "refreshToken", "secret"), REPO, Optional.empty()));
    }

    @Test
    void anInviteWithoutThePassphraseSaysSoAndCarriesNone() {
        Invite full = dropbox(Optional.of("the passphrase"));
        assertTrue(full.carriesPassphrase());
        Invite stripped = full.withoutPassphrase();
        assertFalse(stripped.carriesPassphrase());
        assertFalse(stripped.encode().contains("the"));
        assertEquals(full.location(), stripped.location());
        assertEquals(full.repoId(), stripped.repoId());
    }

    @Test
    void theDescriptionNeverRevealsThePassphrase() {
        String described = dropbox(Optional.of("do-not-print-me")).toString();
        assertFalse(described.contains("do-not-print-me"), described);
        assertTrue(described.contains(REPO));
        assertTrue(described.contains("+passphrase"));
    }

    @Test
    void anUnknownPrefixIsRefusedByName() {
        IllegalArgumentException refused =
                assertThrows(IllegalArgumentException.class, () -> Invite.decode("syncr9:AAAA"));
        assertTrue(refused.getMessage().contains(Invite.PREFIX), refused.getMessage());
    }

    @Test
    void aTruncatedInviteIsRefusedAsDamagedRatherThanDecodingToAShorterPassphrase() {
        String encoded =
                dropbox(Optional.of("a long passphrase nobody should guess")).encode();
        for (int missing = 1; missing <= 8; missing++) {
            String truncated = encoded.substring(0, encoded.length() - missing);
            IllegalArgumentException refused =
                    assertThrows(IllegalArgumentException.class, () -> Invite.decode(truncated), truncated);
            assertTrue(refused.getMessage().contains("damaged"), refused.getMessage());
        }
    }

    @Test
    void oneAlteredCharacterIsRefusedRatherThanSilentlyChangingAValue() {
        String encoded = dropbox(Optional.of("secret")).encode();
        int index = encoded.length() - 12;
        char original = encoded.charAt(index);
        String altered = encoded.substring(0, index) + (original == 'A' ? 'B' : 'A') + encoded.substring(index + 1);
        assertThrows(IllegalArgumentException.class, () -> Invite.decode(altered));
    }

    @Test
    void anInviteWithoutARepositoryIsRefused() throws Exception {
        String payload =
                java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(framed("p=dropbox&l.root=%2Fx"));
        assertThrows(IllegalArgumentException.class, () -> Invite.decode(Invite.PREFIX + payload));
    }

    /** A well-formed frame for a payload, so a test can target parsing rather than the checksum. */
    private static byte[] framed(String payload) throws Exception {
        byte[] bytes = payload.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        byte[] out = new byte[bytes.length + 4];
        System.arraycopy(bytes, 0, out, 0, bytes.length);
        System.arraycopy(digest, 0, out, bytes.length, 4);
        return out;
    }

    @Test
    void aRepositoryIdThatIsNotInTheAcceptedFormIsRefused() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new Invite("dropbox", Map.of("root", "/x"), "not-a-repository", Optional.empty()));
    }

    @Test
    void anUnsupportedProviderIsRefusedByName() {
        IllegalArgumentException refused = assertThrows(
                IllegalArgumentException.class, () -> new Invite("carrier-pigeon", Map.of(), REPO, Optional.empty()));
        assertTrue(refused.getMessage().contains("carrier-pigeon"), refused.getMessage());
    }
}
