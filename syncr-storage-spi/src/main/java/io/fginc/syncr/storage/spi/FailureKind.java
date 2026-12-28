package io.fginc.syncr.storage.spi;

/** Normalized provider failures (STORAGE-PLUGINS.md). */
public enum FailureKind {
    NOT_FOUND,
    AUTH_REQUIRED,
    FORBIDDEN,
    RATE_LIMITED,
    QUOTA_EXCEEDED,
    RETRYABLE_TRANSPORT,
    INTEGRITY_FAILURE,
    UNSUPPORTED,
    INVALID_CONFIGURATION;

    /** Whether the same request may succeed later without operator action. */
    public boolean isTransient() {
        return this == RATE_LIMITED || this == RETRYABLE_TRANSPORT || this == NOT_FOUND;
    }

    /** A safe next step, independent of server-controlled response text. */
    public String recoveryAdvice() {
        return switch (this) {
            case NOT_FOUND -> "Retry after the object becomes visible; absence does not delete local files.";
            case AUTH_REQUIRED -> "Refresh the provider credentials and retry; for Dropbox run 'syncr dropbox login'.";
            case FORBIDDEN -> "Grant the account read/write access to the repository, then retry.";
            case RATE_LIMITED -> "Wait for the retry delay before syncing again; reduce concurrent requests.";
            case QUOTA_EXCEEDED -> "Free provider space or increase its quota, then retry the pending publication.";
            case RETRYABLE_TRANSPORT -> "Check connectivity and retry; pending work keeps the same object bytes.";
            case INTEGRITY_FAILURE ->
                "Keep local data and the pending job; inspect or restore the damaged repository object.";
            case UNSUPPORTED -> "Use a compatible provider or disable the unsupported operation.";
            case INVALID_CONFIGURATION -> "Correct the provider settings and trust configuration, then retry.";
        };
    }
}
