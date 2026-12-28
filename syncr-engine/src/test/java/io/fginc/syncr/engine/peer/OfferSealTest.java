package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.crypto.SecretBytes;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * An offer is published to anyone who asks, so the only thing standing between a stranger and an
 * invite is this. What must hold: the right passphrase opens it, anything else does not, and a
 * sealed offer cannot be lifted out of the announcement it belongs to.
 */
class OfferSealTest {
    private static final String DEVICE = "ab".repeat(32);
    private static final String OTHER_DEVICE = "cd".repeat(32);
    private static final String INVITE = "syncrp1:cj03NDBjZWIzYzIxNDZlMGYy";
    private static final RandomSource RANDOM = RandomSource.seeded(42);

    @Test
    void theRightPassphraseOpensItAndNothingElseDoes() {
        byte[] salt = OfferSeal.salt(RANDOM);
        try (SecretBytes key = OfferSeal.key("open sesame".toCharArray(), salt)) {
            byte[] sealed = OfferSeal.seal(key, DEVICE, "Notes", INVITE, RANDOM);
            assertEquals(INVITE, OfferSeal.open(key, DEVICE, "Notes", sealed).orElseThrow());
        }
        try (SecretBytes wrong = OfferSeal.key("open sesamf".toCharArray(), salt)) {
            byte[] sealed;
            try (SecretBytes key = OfferSeal.key("open sesame".toCharArray(), salt)) {
                sealed = OfferSeal.seal(key, DEVICE, "Notes", INVITE, RANDOM);
            }
            assertTrue(OfferSeal.open(wrong, DEVICE, "Notes", sealed).isEmpty(), "one character apart opens it");
        }
    }

    /**
     * The device and the label are authenticated, so an offer cannot be replayed under another
     * device's announcement or relabelled to look like a folder it is not.
     */
    @Test
    void aSealedOfferBelongsToTheAnnouncementItWasMadeIn() {
        byte[] salt = OfferSeal.salt(RANDOM);
        try (SecretBytes key = OfferSeal.key("open sesame".toCharArray(), salt)) {
            byte[] sealed = OfferSeal.seal(key, DEVICE, "Notes", INVITE, RANDOM);
            assertTrue(OfferSeal.open(key, OTHER_DEVICE, "Notes", sealed).isEmpty(), "replayed under another device");
            assertTrue(OfferSeal.open(key, DEVICE, "Photos", sealed).isEmpty(), "relabelled");
            assertTrue(OfferSeal.open(key, DEVICE, "Notes", new byte[8]).isEmpty(), "shorter than a nonce");
            byte[] flipped = sealed.clone();
            flipped[flipped.length - 1] ^= 0x01;
            assertTrue(OfferSeal.open(key, DEVICE, "Notes", flipped).isEmpty(), "one bit of the tag");
        }
    }

    @Test
    void everyDatagramSealsItsOwnInviteUnderItsOwnNonce() {
        byte[] salt = OfferSeal.salt(RANDOM);
        try (SecretBytes key = OfferSeal.key("open sesame".toCharArray(), salt)) {
            byte[] first = OfferSeal.seal(key, DEVICE, "Notes", "syncrp1:at=192.168.0.2", RANDOM);
            byte[] second = OfferSeal.seal(key, DEVICE, "Notes", "syncrp1:at=100.79.1.2", RANDOM);
            assertFalse(java.util.Arrays.equals(first, second), "two askers must not share a nonce");
            assertEquals(
                    "syncrp1:at=100.79.1.2",
                    OfferSeal.open(key, DEVICE, "Notes", second).orElseThrow());
        }
    }

    /**
     * {@code Argon2.deriveKek} wipes the array it is handed. A browse opens one offer after another
     * with the same passphrase, so a key derivation that consumed the caller's characters would
     * open the first offer and report every later one as belonging to somebody else.
     */
    @Test
    void derivingAKeyLeavesThePassphraseUsableForTheNextOffer() {
        char[] passphrase = "open sesame".toCharArray();
        byte[] first = OfferSeal.salt(RANDOM);
        byte[] second = OfferSeal.salt(RANDOM);
        byte[] sealed;
        try (SecretBytes key = OfferSeal.key(passphrase, first)) {
            sealed = OfferSeal.seal(key, DEVICE, "Notes", INVITE, RANDOM);
        }
        try (SecretBytes again = OfferSeal.key(passphrase, first);
                SecretBytes other = OfferSeal.key(passphrase, second)) {
            assertEquals(INVITE, OfferSeal.open(again, DEVICE, "Notes", sealed).orElseThrow());
            assertTrue(OfferSeal.open(other, DEVICE, "Notes", sealed).isEmpty(), "a different salt is a different key");
        }
        assertEquals("open sesame", new String(passphrase));
    }

    @Test
    void theSaltIsTheSizeTheFormatSaysAndAnythingElseIsRefused() {
        assertEquals(16, OfferSeal.salt(RANDOM).length);
        assertThrows(IllegalArgumentException.class, () -> OfferSeal.key("x".toCharArray(), new byte[15]));
    }

    @Test
    void theSealedBytesCarryNoneOfTheInviteInTheClear() {
        byte[] salt = OfferSeal.salt(RANDOM);
        try (SecretBytes key = OfferSeal.key("open sesame".toCharArray(), salt)) {
            byte[] sealed = OfferSeal.seal(key, DEVICE, "Notes", INVITE, RANDOM);
            String raw = new String(sealed, StandardCharsets.ISO_8859_1);
            assertFalse(raw.contains("syncrp1"), "the prefix leaked");
            assertFalse(raw.contains(INVITE.substring(8, 20)), "the body leaked");
        }
    }
}
