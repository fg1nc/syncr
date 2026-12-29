package io.fginc.syncr.crypto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** Published vectors for every primitive: RFC 5869, RFC 9106, and the GCM specification. */
class KnownAnswerTest {

    private static final HexFormat HEX = HexFormat.of();

    private static byte[] repeat(int value, int length) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    @Test
    void hkdfSha256Rfc5869TestCase1() {
        byte[] ikm = repeat(0x0b, 22);
        byte[] salt = HEX.parseHex("000102030405060708090a0b0c");
        byte[] info = HEX.parseHex("f0f1f2f3f4f5f6f7f8f9");
        byte[] okm = Hkdf.derive(ikm, salt, info, 42);
        assertEquals(
                "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
                HEX.formatHex(okm));
        assertEquals(
                "077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5",
                HEX.formatHex(Hkdf.extract(salt, ikm)));
    }

    @Test
    void hkdfEmptySaltEqualsZeroSalt() {
        byte[] ikm = repeat(0x0b, 22);
        assertArrayEquals(
                Hkdf.derive(ikm, new byte[0], new byte[0], 32), Hkdf.derive(ikm, new byte[32], new byte[0], 32));
    }

    @Test
    void argon2idRfc9106Vector() {
        byte[] tag = Argon2.derive(
                repeat(0x01, 32), repeat(0x02, 16), new Argon2.Params(32, 3, 4), repeat(0x03, 8), repeat(0x04, 12));
        assertEquals("0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659", HEX.formatHex(tag));
    }

    @Test
    void aesGcmSpecificationTestCase14() {
        // AES-256, zero key, zero IV, one zero block.
        try (SecretBytes key = SecretBytes.adopt(new byte[32])) {
            byte[] sealed = Aead.seal(key, new byte[12], new byte[0], new byte[16]);
            assertEquals("cea7403d4d606b6e074ec5d3baf39d18", HEX.formatHex(Arrays.copyOf(sealed, 16)));
            assertEquals("d0d1c8a799996bf0265b98b5d48ab919", HEX.formatHex(Arrays.copyOfRange(sealed, 16, 32)));
            assertArrayEquals(new byte[16], Aead.open(key, new byte[12], new byte[0], sealed));
        }
    }

    /** Not an {@link OutOfMemoryError}, which callers that release what they opened do not catch. */
    @Test
    void aDerivationThatDoesNotFitInMemorySaysSo() {
        Argon2.Params params = new Argon2.Params(Argon2.Params.MAX_MEMORY_KIB, 1, 1);
        Assumptions.assumeTrue(Runtime.getRuntime().maxMemory() < Argon2.Params.MAX_MEMORY_KIB * 1024L);
        var e = assertThrows(
                Argon2.NotEnoughMemory.class,
                () -> Argon2.deriveKek("passphrase".toCharArray(), new byte[Argon2.SALT_LENGTH], params));
        assertTrue(e.getMessage().contains("1024 MiB"), e.getMessage());
    }
}
