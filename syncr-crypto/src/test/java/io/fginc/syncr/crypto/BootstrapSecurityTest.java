package io.fginc.syncr.crypto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Adversarial public KDF parameters and authenticated future descriptor policies. */
class BootstrapSecurityTest {

    private static final WireSize SIZE = new WireSize(WireSize.MIN);
    private static final Argon2.Params FAST = new Argon2.Params(1024, 1, 1);
    private final RandomSource random = RandomSource.seeded(301);
    private final SecretBytes root = SecretBytes.adopt(random.bytes(32));
    private final SecretBytes epoch = SecretBytes.adopt(random.bytes(32));

    private byte[] create() {
        return Bootstrap.create(
                SIZE,
                Identifier.random(random),
                root,
                epoch,
                Bootstrap.Descriptor.initial(Identifier.random(random)),
                "secret".toCharArray(),
                FAST,
                Optional.empty(),
                random);
    }

    @Test
    void malformedPublicHeadersRejectWithoutLeavingThePassphraseArrayLive() {
        byte[] original = create();
        for (int flag = 2; flag <= 255; flag++) {
            byte[] mutated = original.clone();
            mutated[150] = (byte) flag;
            assertThrows(FormatException.class, () -> Bootstrap.header(mutated));
        }
        for (byte[] malformed :
                new byte[][] {new byte[0], new byte[271], Arrays.copyOf(original, original.length - 1)}) {
            char[] passphrase = "secret".toCharArray();
            assertThrows(FormatException.class, () -> Bootstrap.unlockWithPassphrase(malformed, passphrase));
            assertArrayEquals(new char[passphrase.length], passphrase);
        }
    }

    @Test
    void allKdfWorkFactorsAreBoundedBeforeDerivation() {
        byte[] original = create();
        int[][] parameters = {
            {0, 1, 1},
            {7, 1, 1},
            {Argon2.Params.MAX_MEMORY_KIB + 1, 1, 1},
            {1024, 0, 1},
            {1024, Argon2.Params.MAX_ITERATIONS + 1, 1},
            {1024, 1, 0},
            {1024, 1, Argon2.Params.MAX_PARALLELISM + 1},
            {Integer.MIN_VALUE, 1, 1},
            {1024, Integer.MAX_VALUE, 1}
        };
        for (int[] params : parameters) {
            byte[] mutated = original.clone();
            ByteBuffer.wrap(mutated).putInt(33, params[0]).putInt(37, params[1]).put(41, (byte) params[2]);
            assertThrows(FormatException.class, () -> Bootstrap.header(mutated));
            char[] passphrase = "secret".toCharArray();
            assertThrows(FormatException.class, () -> Bootstrap.unlockWithPassphrase(mutated, passphrase));
            assertArrayEquals(new char[passphrase.length], passphrase);
        }
        byte[] boundary = original.clone();
        ByteBuffer.wrap(boundary)
                .putInt(33, Argon2.Params.MAX_MEMORY_KIB)
                .putInt(37, Argon2.Params.MAX_ITERATIONS)
                .put(41, (byte) Argon2.Params.MAX_PARALLELISM);
        assertDoesNotThrow(
                () -> Bootstrap.header(boundary), "valid maxima are inspected without allocating Argon memory");
    }

    private byte[] authenticatedDescriptorMutation(byte[] original, Consumer<ByteBuffer> mutate) {
        byte[] aad = Arrays.copyOf(original, Bootstrap.HEADER_END);
        byte[] nonce = Arrays.copyOfRange(original, 243, 255);
        byte[] descriptor = Arrays.copyOfRange(original, 255, original.length);
        try (SecretBytes key = KeyHierarchy.deriveWith(root, KeyHierarchy.INFO_DESCRIPTOR)) {
            byte[] plaintext = Aead.open(key, nonce, aad, descriptor);
            try {
                mutate.accept(ByteBuffer.wrap(plaintext));
                byte[] sealed = Aead.seal(key, nonce, aad, plaintext);
                byte[] mutated = original.clone();
                System.arraycopy(sealed, 0, mutated, 255, sealed.length);
                return mutated;
            } finally {
                SecretBytes.wipe(plaintext);
            }
        }
    }

    @Test
    void authenticatedButUnsupportedDescriptorPoliciesAreNotSilentlyAccepted() {
        byte[] original = create();
        for (int field = 0; field < 4; field++) {
            final int selected = field;
            byte[] mutated = authenticatedDescriptorMutation(original, bytes -> {
                switch (selected) {
                    case 0 -> bytes.putShort(0, (short) 2);
                    case 1 -> bytes.putInt(2, 0);
                    case 2 -> bytes.putShort(6, (short) 2);
                    case 3 -> bytes.put(8, (byte) 2);
                    default -> throw new AssertionError();
                }
            });
            assertThrows(FormatException.class, () -> Bootstrap.unlockWithPassphrase(mutated, "secret".toCharArray()));
        }
        try (Bootstrap.Unlocked ignored = Bootstrap.unlockWithPassphrase(original, "secret".toCharArray())) {
            assertEquals(1, ignored.descriptor().version());
        }
    }
}
