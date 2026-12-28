package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PeerInviteTest {
    private static final String REPO = "536f9fd59c36bcf6005eb8f8c7d8cae8";
    private static final String ACTOR = "357a45d3f7091468833b4d9c067c7315";
    private static final String BOOTSTRAP = "8fd50820e9117bb915968af0656facdd2e1385e1c1459d1bc36ce8c8de1d588f";
    private static final String DEVICE = "11".repeat(32);

    private static PeerInvite invite(String address) {
        return new PeerInvite(REPO, 1_048_576, 1, BOOTSTRAP, DEVICE, ACTOR, address);
    }

    @Test
    void anInviteRoundTripsThroughItsEncodedForm() {
        PeerInvite original = invite("mac-mini.local:4242");
        assertEquals(original, PeerInvite.decode(original.encode()));
    }

    @Test
    void anIpv6AddressSurvivesTheRoundTrip() {
        PeerInvite original = invite("[fe80::1%en0]:4242");
        assertEquals("[fe80::1%en0]:4242", PeerInvite.decode(original.encode()).address());
    }

    @Test
    void theEncodedFormIsOneTokenSafeForAQrCode() {
        String encoded = invite("mac-mini.local:4242").encode();
        assertTrue(encoded.startsWith(PeerInvite.PREFIX), encoded);
        assertTrue(encoded.substring(PeerInvite.PREFIX.length()).matches("[A-Za-z0-9_-]+"), encoded);
    }

    @Test
    void aBackendInviteIsRefusedByNameRatherThanHalfUnderstood() {
        String backend = new Invite(
                        "dropbox",
                        java.util.Map.of("root", "/notes"),
                        "abcdefghijklmnopqrstuv2345".substring(0, 26),
                        java.util.Optional.empty())
                .encode();
        IllegalArgumentException refused =
                assertThrows(IllegalArgumentException.class, () -> PeerInvite.decode(backend));
        assertTrue(refused.getMessage().contains(PeerInvite.PREFIX), refused.getMessage());
    }

    @Test
    void aPeerInviteIsRefusedByTheBackendCommandToo() {
        String peer = invite("mac-mini.local:4242").encode();
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> Invite.decode(peer));
        assertTrue(refused.getMessage().contains(Invite.PREFIX), refused.getMessage());
    }

    @Test
    void aTruncatedInviteIsRefusedAsDamagedAtEveryLength() {
        String encoded = invite("mac-mini.local:4242").encode();
        for (int missing = 1; missing <= 8; missing++) {
            String truncated = encoded.substring(0, encoded.length() - missing);
            IllegalArgumentException refused =
                    assertThrows(IllegalArgumentException.class, () -> PeerInvite.decode(truncated), truncated);
            assertTrue(refused.getMessage().contains("damaged"), refused.getMessage());
        }
    }

    @Test
    void oneAlteredCharacterIsRefusedRatherThanChangingAnIdentity() {
        String encoded = invite("mac-mini.local:4242").encode();
        int index = encoded.length() - 10;
        char original = encoded.charAt(index);
        String altered = encoded.substring(0, index) + (original == 'A' ? 'B' : 'A') + encoded.substring(index + 1);
        assertThrows(IllegalArgumentException.class, () -> PeerInvite.decode(altered));
    }

    @Test
    void anIdentityOfTheWrongShapeIsRefusedRatherThanCarried() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new PeerInvite(REPO, 1_048_576, 1, BOOTSTRAP, "not-a-fingerprint", ACTOR, "host:1"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new PeerInvite("short", 1_048_576, 1, BOOTSTRAP, DEVICE, ACTOR, "host:1"));
        assertThrows(
                IllegalArgumentException.class, () -> new PeerInvite(REPO, 0, 1, BOOTSTRAP, DEVICE, ACTOR, "host:1"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new PeerInvite(REPO, 1_048_576, 0, BOOTSTRAP, DEVICE, ACTOR, "h:1"));
    }

    @Test
    void theDescriptionShortensIdentitiesSoAStatusLineStaysReadable() {
        String described = invite("mac-mini.local:4242").toString();
        assertTrue(described.contains(REPO), described);
        assertFalse(described.contains(DEVICE), described);
    }

    @Test
    void itCarriesNoPassphraseField() {
        // Losing a peer invite costs nothing on its own. That holds only while the passphrase
        // travels separately, so there is deliberately nowhere to put one.
        String encoded = invite("mac-mini.local:4242").encode();
        String payload = new String(
                java.util.Base64.getUrlDecoder().decode(encoded.substring(PeerInvite.PREFIX.length())),
                java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(payload.contains("s="), payload);
    }
}
