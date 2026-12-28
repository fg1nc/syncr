package io.fginc.syncr.crypto;

import java.security.SecureRandom;
import java.util.Random;

/**
 * Where identifiers, salts, nonces and secrets come from. Production uses
 * {@link #secure()}; fixtures and tests use {@link #seeded(long)} so that
 * generated objects are byte-for-byte reproducible.
 */
@FunctionalInterface
public interface RandomSource {

    void nextBytes(byte[] into);

    default byte[] bytes(int length) {
        byte[] out = new byte[length];
        nextBytes(out);
        return out;
    }

    static RandomSource secure() {
        SecureRandom random = new SecureRandom();
        return random::nextBytes;
    }

    /** Deterministic; never for real repositories. */
    static RandomSource seeded(long seed) {
        Random random = new Random(seed);
        return random::nextBytes;
    }
}
