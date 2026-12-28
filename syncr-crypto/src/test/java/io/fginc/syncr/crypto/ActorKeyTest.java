package io.fginc.syncr.crypto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** The actor key signs as RFC 8032 says, survives storage, and names exactly one actor. */
class ActorKeyTest {

    private static byte[] hex(String s) {
        return HexFormat.of().parseHex(s);
    }

    @Test
    void reproducesTheSecondVectorOfRfc8032() {
        ActorKey key = ActorKey.fromSeed(hex("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb"));
        assertArrayEquals(hex("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"), key.publicKey());
        byte[] signature = key.sign(new byte[] {0x72});
        assertArrayEquals(
                hex("92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da"
                        + "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"),
                signature);
        assertTrue(ActorKey.verify(key.publicKey(), new byte[] {0x72}, signature));
    }

    @Test
    void theStoredSeedGivesBackTheSameActor() {
        ActorKey key = ActorKey.generate(RandomSource.secure());
        ActorKey reopened = ActorKey.fromSeed(key.seed());
        assertEquals(key.actor(), reopened.actor());
        assertEquals(key.actor(), ActorKey.actorOf(reopened.publicKey()));
        assertTrue(ActorKey.verify(key.publicKey(), new byte[] {1}, reopened.sign(new byte[] {1})));
        assertNotEquals(key.actor(), ActorKey.generate(RandomSource.secure()).actor());
    }

    @Test
    void refusesAnotherMessageKeyOrSignature() {
        ActorKey key = ActorKey.generate(RandomSource.secure());
        ActorKey other = ActorKey.generate(RandomSource.secure());
        byte[] message = {1, 2, 3};
        byte[] signature = key.sign(message);
        assertFalse(ActorKey.verify(key.publicKey(), new byte[] {1, 2, 4}, signature));
        assertFalse(ActorKey.verify(other.publicKey(), message, signature));
        byte[] damaged = signature.clone();
        damaged[10] ^= 1;
        assertFalse(ActorKey.verify(key.publicKey(), message, damaged));
        assertFalse(ActorKey.verify(key.publicKey(), message, new byte[63]));
        assertFalse(ActorKey.verify(new byte[31], message, signature));
        assertFalse(ActorKey.verify(new byte[32], message, signature), "not a usable public key");
        assertThrows(IllegalArgumentException.class, () -> ActorKey.fromSeed(new byte[31]));
        assertThrows(FormatException.class, () -> ActorKey.actorOf(new byte[31]));
    }

    @Test
    void neverPrintsItsSeed() {
        ActorKey key = ActorKey.generate(RandomSource.secure());
        assertFalse(key.toString().contains(HexFormat.of().formatHex(key.seed())));
    }
}
