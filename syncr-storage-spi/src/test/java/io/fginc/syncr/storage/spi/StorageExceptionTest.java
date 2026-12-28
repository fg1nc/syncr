package io.fginc.syncr.storage.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class StorageExceptionTest {
    @Test
    void retryHintsCannotPreventConstructionAtDurationBounds() {
        Throwable cause = new RuntimeException("transport failure");
        for (Duration delay : List.of(
                Duration.ofSeconds(Long.MAX_VALUE, 999_999_999),
                Duration.ofSeconds(Long.MIN_VALUE),
                Duration.ofMillis(1500))) {
            StorageException error = new StorageException(FailureKind.RATE_LIMITED, "provider busy", delay, cause);
            assertEquals(FailureKind.RATE_LIMITED, error.kind());
            assertEquals(delay, error.retryAfter().orElseThrow());
            assertSame(cause, error.getCause());
            assertTrue(error.getMessage().contains(FailureKind.RATE_LIMITED.recoveryAdvice()));
            assertTrue(error.getMessage().contains("Retry after at least "));
        }
    }

    @Test
    void theDetailIsAvailableWithoutTheClassificationWrappedAroundIt() {
        StorageException original = new StorageException(FailureKind.INVALID_CONFIGURATION, "cannot create /srv/x");
        assertEquals("cannot create /srv/x", original.detail());
        assertTrue(original.getMessage().startsWith("INVALID_CONFIGURATION: "));

        // Re-raising under another kind is what needs the detail. Using the formatted message
        // would name two kinds and give two pieces of advice in one line, which is how a reader
        // ends up being told to check the configuration and the network at the same time.
        StorageException reraised =
                new StorageException(FailureKind.RETRYABLE_TRANSPORT, original.detail(), null, original);
        assertEquals(1, reraised.getMessage().split("cannot create", -1).length - 1);
        assertTrue(reraised.getMessage().contains(FailureKind.RETRYABLE_TRANSPORT.recoveryAdvice()));
        assertTrue(
                !reraised.getMessage().contains(FailureKind.INVALID_CONFIGURATION.recoveryAdvice()),
                reraised.getMessage());
    }
}
