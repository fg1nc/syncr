package io.fginc.syncr.engine.peer;

/**
 * Relay route outcomes as the client observes them.
 *
 * <p>The first twelve mirror the wire refusal codes of relay protocol major 1
 * (RELAY.md section 6) and are the only values a relay may send. The remaining three are
 * local-only diagnostics; the client never sends a code to a relay.
 */
public enum RelayCode {
    UNSUPPORTED_VERSION,
    INVALID_CREDENTIAL,
    CREDENTIAL_EXPIRED,
    CREDENTIAL_REVOKED,
    DEVICE_PROOF_INVALID,
    PAIR_MISMATCH,
    REPLAYED_REGISTRATION,
    DUPLICATE_CHANNEL,
    SESSION_EXPIRED,
    RESOURCE_LIMIT,
    NOT_READY,
    CLOSED,

    /** Local configuration or credential file that cannot describe a route for this device. */
    CONFIGURATION,
    /** The relay endpoint did not present the pinned SPKI or the relay ALPN. */
    RELAY_NOT_TRUSTED,
    /** The relay sent a frame that relay protocol major 1 does not define. */
    PROTOCOL;

    /** True for the twelve values a relay is allowed to put on the wire. */
    public boolean wire() {
        return this != CONFIGURATION && this != RELAY_NOT_TRUSTED && this != PROTOCOL;
    }
}
