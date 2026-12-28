package io.fginc.syncr.engine.peer;

import java.io.IOException;

/**
 * A bounded relay route failure. The message is a fixed literal: credentials, tokens,
 * certificates, nonces and tunnel bytes are never part of a diagnostic.
 */
public final class RelayException extends IOException {
    private final RelayCode code;
    private final boolean retryable;

    public RelayException(RelayCode code, boolean retryable, String detail) {
        super("relay route " + code.name() + (retryable ? " (retryable): " : ": ") + detail);
        this.code = code;
        this.retryable = retryable;
    }

    public RelayCode code() {
        return code;
    }

    /** Whether RELAY.md section 6 allows another attempt without changing configuration. */
    public boolean retryable() {
        return retryable;
    }
}
