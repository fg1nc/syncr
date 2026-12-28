package io.fginc.syncr.ui;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** The one syncr credential offered to a network, so the cost of guessing it is the point. */
class PasswordTest {

    /** A clock the test moves by hand, so a minute of throttling does not cost a minute. */
    private static final class Moving extends Clock {
        private Instant now = Instant.parse("2026-09-19T10:00:00Z");

        void pass(Duration d) {
            now = now.plus(d);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    }

    @Test
    void itMatchesItsOwnPasswordAndNothingElse() {
        Password password = new Password("a phone password".toCharArray());
        assertTrue(password.matches("a phone password".toCharArray()));
        assertFalse(password.matches("a phone passworD".toCharArray()));
        assertFalse(password.matches("a phone password ".toCharArray()));
    }

    @Test
    void theCharactersItWasBuiltFromAreWiped() {
        char[] given = "a phone password".toCharArray();
        Password password = new Password(given);
        assertArrayEquals(new char[given.length], given, "the password stayed in the caller's array");
        char[] attempt = "a phone password".toCharArray();
        password.matches(attempt);
        assertArrayEquals(new char[attempt.length], attempt, "the attempt stayed in the caller's array");
    }

    @Test
    void aPasswordShorterThanTheMinimumIsRefusedAndWipedAnyway() {
        char[] tooShort = "1234567".toCharArray();
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> new Password(tooShort));
        assertTrue(refused.getMessage().contains(String.valueOf(Password.MINIMUM_LENGTH)), refused.getMessage());
        assertArrayEquals(new char[7], tooShort);
    }

    @Test
    void guessesAreThrottledForAMinuteAndASuccessClearsTheCount() {
        Moving clock = new Moving();
        Password password = new Password("a phone password".toCharArray(), clock);

        for (int i = 0; i < 5; i++) {
            assertFalse(password.throttled(), "throttled after only " + i + " failures");
            password.failed();
        }
        assertTrue(password.throttled());
        assertEquals(Duration.ofMinutes(1), password.retryAfter());

        // The window slides: the oldest failure ages out and one guess is allowed again.
        clock.pass(Duration.ofSeconds(61));
        assertFalse(password.throttled());
        assertEquals(Duration.ZERO, password.retryAfter());

        for (int i = 0; i < 5; i++) {
            password.failed();
        }
        assertTrue(password.throttled());
        assertTrue(password.matches("a phone password".toCharArray()), "the right password is still the right one");
        assertFalse(password.throttled(), "a success clears what the failures counted");
    }
}
