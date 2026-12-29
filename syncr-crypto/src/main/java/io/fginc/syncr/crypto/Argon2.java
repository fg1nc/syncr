package io.fginc.syncr.crypto;

import java.nio.charset.StandardCharsets;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

/** Argon2id passphrase wrapping, RFC 9106, through Bouncy Castle (ADR-009). */
public final class Argon2 {

    /** Memory in KiB, iterations, parallelism. Bounds are enforced before any work (FORMAT.md section 9). */
    public record Params(int memoryKib, int iterations, int parallelism) {

        public static final int MAX_MEMORY_KIB = 1_048_576;
        public static final int MAX_ITERATIONS = 16;
        public static final int MAX_PARALLELISM = 16;

        /** RFC 9106 second recommended option: 64 MiB, 3 passes, 4 lanes. */
        public static Params recommended() {
            return new Params(65_536, 3, 4);
        }

        public Params {
            if (memoryKib < 8 * parallelism || memoryKib > MAX_MEMORY_KIB) {
                throw new FormatException("Argon2 memory out of bounds");
            }
            if (iterations < 1 || iterations > MAX_ITERATIONS) {
                throw new FormatException("Argon2 iterations out of bounds");
            }
            if (parallelism < 1 || parallelism > MAX_PARALLELISM) {
                throw new FormatException("Argon2 parallelism out of bounds");
            }
        }
    }

    public static final int SALT_LENGTH = 16;
    public static final int OUTPUT_LENGTH = 32;

    private Argon2() {}

    /**
     * This process does not have the memory the derivation needs right now. Nothing is wrong with
     * the passphrase or the repository, so the same call can succeed once memory is released.
     */
    public static final class NotEnoughMemory extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public NotEnoughMemory(int memoryKib, OutOfMemoryError cause) {
            super(
                    "not enough memory to check the passphrase, which takes " + (memoryKib + 1023) / 1024 + " MiB",
                    cause);
        }
    }

    /**
     * Derives a 32-byte key-encryption key from a passphrase. The passphrase array is wiped.
     *
     * @throws NotEnoughMemory when the heap has no room for {@link Params#memoryKib()}
     */
    public static SecretBytes deriveKek(char[] passphrase, byte[] salt, Params params) {
        java.nio.ByteBuffer encoded = StandardCharsets.UTF_8.encode(java.nio.CharBuffer.wrap(passphrase));
        byte[] password = new byte[encoded.remaining()];
        encoded.get(password);
        SecretBytes.wipe(encoded.array());
        try {
            return SecretBytes.adopt(derive(password, salt, params, new byte[0], new byte[0]));
        } finally {
            SecretBytes.wipe(password);
            java.util.Arrays.fill(passphrase, '\0');
        }
    }

    /** Full form with secret and associated data, used by the RFC 9106 known-answer test. */
    static byte[] derive(byte[] password, byte[] salt, Params params, byte[] secret, byte[] additional) {
        if (salt.length != SALT_LENGTH) {
            throw new FormatException("Argon2 salt must be " + SALT_LENGTH + " bytes");
        }
        Argon2Parameters.Builder builder = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(params.memoryKib())
                .withIterations(params.iterations())
                .withParallelism(params.parallelism())
                .withSalt(salt);
        if (secret.length > 0) {
            builder.withSecret(secret);
        }
        if (additional.length > 0) {
            builder.withAdditional(additional);
        }
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(builder.build());
        byte[] out = new byte[OUTPUT_LENGTH];
        try {
            generator.generateBytes(password, out);
        } catch (OutOfMemoryError e) {
            throw new NotEnoughMemory(params.memoryKib(), e);
        }
        return out;
    }
}
