package io.fginc.syncr.ui;

import io.fginc.syncr.crypto.Argon2;
import io.fginc.syncr.crypto.SecretBytes;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;

/**
 * The password that guards the published entrance. Held as an Argon2id verifier and never
 * as the password, checked in constant time, and deliberately slow: this is the one syncr
 * credential offered to a network rather than to a file only its owner can read. The cost
 * of a guess is one Argon2id derivation, and {@link #throttled()} bounds how many guesses
 * a minute can hold.
 */
final class Password {

    /** Short enough to type on a phone, long enough that the throttle is not the only defence. */
    static final int MINIMUM_LENGTH = 8;

    private static final int ATTEMPTS = 5;
    private static final Duration WINDOW = Duration.ofMinutes(1);

    private final byte[] salt = new byte[Argon2.SALT_LENGTH];
    private final SecretBytes verifier;
    private final Deque<Instant> failures = new ArrayDeque<>();
    private final Clock clock;

    /** Wipes {@code value}. */
    Password(char[] value) {
        this(value, Clock.systemUTC());
    }

    /** Wipes {@code value}. */
    Password(char[] value, Clock clock) {
        if (value.length < MINIMUM_LENGTH) {
            Arrays.fill(value, '\0');
            throw new IllegalArgumentException(
                    "the web interface password must be at least " + MINIMUM_LENGTH + " characters");
        }
        this.clock = clock;
        new SecureRandom().nextBytes(salt);
        this.verifier = Argon2.deriveKek(value, salt, Argon2.Params.recommended());
    }

    /** Wipes {@code attempt}. A match clears the failures this password has counted. */
    boolean matches(char[] attempt) {
        try (SecretBytes derived = Argon2.deriveKek(attempt, salt, Argon2.Params.recommended())) {
            boolean ok = verifier.matches(derived);
            if (ok) {
                synchronized (this) {
                    failures.clear();
                }
            }
            return ok;
        }
    }

    synchronized boolean throttled() {
        prune();
        return failures.size() >= ATTEMPTS;
    }

    synchronized void failed() {
        prune();
        failures.addLast(clock.instant());
    }

    /** How long the caller should wait, for {@code Retry-After}; zero when it need not. */
    synchronized Duration retryAfter() {
        prune();
        if (failures.size() < ATTEMPTS) {
            return Duration.ZERO;
        }
        Duration left = Duration.between(clock.instant(), failures.peekFirst().plus(WINDOW));
        return left.isNegative() ? Duration.ZERO : left;
    }

    private void prune() {
        Instant cutoff = clock.instant().minus(WINDOW);
        while (!failures.isEmpty() && failures.peekFirst().isBefore(cutoff)) {
            failures.removeFirst();
        }
    }
}
