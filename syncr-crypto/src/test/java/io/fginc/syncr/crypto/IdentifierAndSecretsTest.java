package io.fginc.syncr.crypto;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class IdentifierAndSecretsTest {

    @Test
    void identifiersRoundTripAsTwentySixLowercaseCharacters() {
        RandomSource random = RandomSource.seeded(5);
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            Identifier id = Identifier.random(random);
            String encoded = id.encoded();
            assertEquals(26, encoded.length());
            assertTrue(encoded.chars().allMatch(c -> (c >= 'a' && c <= 'z') || (c >= '2' && c <= '7')), encoded);
            assertEquals(id, Identifier.parse(encoded));
            assertEquals(2, id.prefix().length());
            assertTrue(seen.add(encoded));
        }
    }

    @Test
    void identifierParsingIsStrict() {
        String valid = Identifier.random(RandomSource.seeded(1)).encoded();
        assertThrows(FormatException.class, () -> Identifier.parse(valid.substring(1)));
        assertThrows(FormatException.class, () -> Identifier.parse(valid.toUpperCase()));
        assertThrows(FormatException.class, () -> Identifier.parse(valid.substring(0, 25) + "1"));
        String nonZeroTail = valid.substring(0, 25) + "z";
        assertThrows(FormatException.class, () -> Identifier.parse(nonZeroTail), "trailing bits must be zero");
        assertThrows(IllegalArgumentException.class, () -> new Identifier(new byte[15]));
    }

    @Test
    void secretsNeverRenderAndCanBeWiped() {
        SecretBytes secret = SecretBytes.copyOf(new byte[] {1, 2, 3});
        assertFalse(secret.toString().contains("1"));
        assertEquals("SecretBytes[3 bytes, redacted]", secret.toString());
        assertTrue(secret.matches(SecretBytes.copyOf(new byte[] {1, 2, 3})));
        assertFalse(secret.matches(SecretBytes.copyOf(new byte[] {1, 2, 4})));
        assertFalse(
                secret.equals(SecretBytes.copyOf(new byte[] {1, 2, 3})),
                "equality is identity, comparison is matches()");
        byte[] copy = secret.reveal();
        assertEquals(3, copy.length);
        secret.close();
        assertThrows(IllegalStateException.class, secret::reveal);
    }

    @Test
    void wireSizeIsBounded() {
        assertEquals(1_048_576, WireSize.defaults().b());
        assertEquals(1_048_576 - 48, WireSize.defaults().payloadCapacity());
        assertThrows(FormatException.class, () -> new WireSize(WireSize.MIN - 1));
        assertThrows(FormatException.class, () -> new WireSize(WireSize.MIN + 1));
        assertThrows(FormatException.class, () -> new WireSize(WireSize.MAX * 2));
        assertEquals(WireSize.MAX, new WireSize(WireSize.MAX).b());
    }

    @Test
    void objectKindsRoundTripAndUnknownCodesAreRefused() {
        for (ObjectKind kind : ObjectKind.values()) {
            assertEquals(kind, ObjectKind.fromCode(kind.code()));
        }
        assertThrows(FormatException.class, () -> ObjectKind.fromCode(9));
    }
}
