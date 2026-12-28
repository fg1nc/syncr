package io.fginc.syncr.crypto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** FORMAT.md section 6. Argon2 runs at a small memory setting here to keep the suite fast; parameters are recorded either way. */
class BootstrapTest {

    private static final WireSize SIZE = new WireSize(WireSize.MIN);
    private static final Argon2.Params FAST = new Argon2.Params(1024, 1, 1);

    private final RandomSource random = RandomSource.seeded(3);
    private final Identifier repoId = Identifier.random(random);
    private final SecretBytes rootSecret = SecretBytes.adopt(random.bytes(32));
    private final SecretBytes epochRoot = SecretBytes.adopt(random.bytes(32));
    private final SecretBytes recovery = SecretBytes.adopt(random.bytes(32));
    private final Bootstrap.Descriptor descriptor = Bootstrap.Descriptor.initial(Identifier.random(random));

    private byte[] create(Optional<SecretBytes> recoverySecret) {
        return Bootstrap.create(
                SIZE,
                repoId,
                rootSecret,
                epochRoot,
                descriptor,
                "correct horse".toCharArray(),
                FAST,
                recoverySecret,
                random);
    }

    @Test
    void isExactlyBBytesAndUnlocksWithEitherSecret() {
        byte[] object = create(Optional.of(recovery));
        assertEquals(SIZE.b(), object.length);

        Bootstrap.Header header = Bootstrap.header(object);
        assertEquals(repoId, header.repoId());
        assertEquals(FAST, header.params());
        assertTrue(header.hasRecoverySlot());

        try (Bootstrap.Unlocked byPassphrase = Bootstrap.unlockWithPassphrase(object, "correct horse".toCharArray());
                Bootstrap.Unlocked byRecovery = Bootstrap.unlockWithRecovery(object, recovery)) {
            assertTrue(byPassphrase.rootSecret().matches(rootSecret));
            assertTrue(byPassphrase.epochRoot().matches(epochRoot));
            assertTrue(byRecovery.rootSecret().matches(rootSecret));
            assertEquals(descriptor, byPassphrase.descriptor());
            assertEquals(descriptor, byRecovery.descriptor());
            assertEquals(SIZE, byPassphrase.size());
        }
    }

    @Test
    void passphraseArrayIsWipedAfterUse() {
        char[] passphrase = "correct horse".toCharArray();
        byte[] object = Bootstrap.create(
                SIZE, repoId, rootSecret, epochRoot, descriptor, passphrase, FAST, Optional.empty(), random);
        assertTrue(Arrays.equals(passphrase, new char[passphrase.length]));
        assertFalse(Bootstrap.header(object).hasRecoverySlot());
        assertThrows(FormatException.class, () -> Bootstrap.unlockWithRecovery(object, recovery));
    }

    @Test
    void wrongPassphraseAndWrongRecoverySecretFail() {
        byte[] object = create(Optional.of(recovery));
        assertThrows(FormatException.class, () -> Bootstrap.unlockWithPassphrase(object, "wrong".toCharArray()));
        try (SecretBytes other = SecretBytes.adopt(random.bytes(32))) {
            assertThrows(FormatException.class, () -> Bootstrap.unlockWithRecovery(object, other));
        }
    }

    @Test
    void publicParametersAreBoundedBeforeTheKdfRuns() {
        byte[] object = create(Optional.empty());
        byte[] huge = object.clone();
        ByteBuffer.wrap(huge).putInt(33, Argon2.Params.MAX_MEMORY_KIB + 1);
        long start = System.nanoTime();
        assertThrows(FormatException.class, () -> Bootstrap.unlockWithPassphrase(huge, "correct horse".toCharArray()));
        assertTrue(System.nanoTime() - start < 200_000_000L, "refused without deriving");

        byte[] wrongB = object.clone();
        ByteBuffer.wrap(wrongB).putInt(12, WireSize.MIN * 2);
        assertThrows(FormatException.class, () -> Bootstrap.header(wrongB));
    }

    @Test
    void anyHeaderChangeBreaksEveryUnlock() {
        byte[] object = create(Optional.of(recovery));
        for (int pos : new int[] {0, 9, 11, 12, 16, 31, 32, 33, 41, 42, 57}) {
            byte[] tampered = object.clone();
            tampered[pos] ^= 0x40;
            assertThrows(
                    FormatException.class,
                    () -> Bootstrap.unlockWithPassphrase(tampered, "correct horse".toCharArray()),
                    "byte " + pos);
            assertThrows(FormatException.class, () -> Bootstrap.unlockWithRecovery(tampered, recovery), "byte " + pos);
        }
    }

    @Test
    void descriptorTamperingFailsAfterASuccessfulSlot() {
        byte[] object = create(Optional.empty());
        byte[] tampered = object.clone();
        tampered[object.length - 1] ^= 0x01;
        assertThrows(
                FormatException.class, () -> Bootstrap.unlockWithPassphrase(tampered, "correct horse".toCharArray()));
    }

    @Test
    void creationIsReproducibleFromASeededSource() {
        RandomSource a = RandomSource.seeded(9);
        RandomSource b = RandomSource.seeded(9);
        byte[] first = Bootstrap.create(
                SIZE, repoId, rootSecret, epochRoot, descriptor, "p".toCharArray(), FAST, Optional.empty(), a);
        byte[] second = Bootstrap.create(
                SIZE, repoId, rootSecret, epochRoot, descriptor, "p".toCharArray(), FAST, Optional.empty(), b);
        assertArrayEquals(first, second, "fixtures can be regenerated byte for byte");
    }

    @Test
    void recommendedParametersAreTheRfcSecondOption() {
        assertEquals(new Argon2.Params(65_536, 3, 4), Argon2.Params.recommended());
        assertThrows(FormatException.class, () -> new Argon2.Params(Argon2.Params.MAX_MEMORY_KIB + 1, 1, 1));
        assertThrows(FormatException.class, () -> new Argon2.Params(1024, 17, 1));
    }
}
