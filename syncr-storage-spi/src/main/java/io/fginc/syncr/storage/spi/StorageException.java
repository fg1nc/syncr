package io.fginc.syncr.storage.spi;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/** A classified provider failure with an optional retry hint. */
public final class StorageException extends RuntimeException {

    private final FailureKind kind;
    private final Duration retryAfter;
    private final String detail;

    public StorageException(FailureKind kind, String message) {
        this(kind, message, null, null);
    }

    public StorageException(FailureKind kind, String message, Duration retryAfter, Throwable cause) {
        super(kind + ": " + message + ". " + kind.recoveryAdvice() + retryHint(retryAfter), cause);
        this.kind = Objects.requireNonNull(kind, "kind");
        this.retryAfter = retryAfter;
        this.detail = message;
    }

    private static String retryHint(Duration delay) {
        if (delay == null) return "";
        String formatted;
        try {
            formatted = delay.toMillis() + " ms";
        } catch (ArithmeticException tooLargeForMillis) {
            // Server-supplied seconds can span the full Duration range. Formatting must never
            // replace the classified provider failure with an arithmetic failure.
            formatted = delay.toString();
        }
        return " Retry after at least " + formatted + ".";
    }

    public FailureKind kind() {
        return kind;
    }

    /**
     * What went wrong, without the classification or the advice that {@link #getMessage()} wraps
     * around it. A caller that re-raises this under a different kind needs this one: re-wrapping
     * the formatted message produces two classifications and two pieces of advice in one line,
     * which is how a reader ends up being told both to check the configuration and to check the
     * network.
     */
    public String detail() {
        return detail;
    }

    public Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }
}
