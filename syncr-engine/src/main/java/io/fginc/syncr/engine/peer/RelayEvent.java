package io.fginc.syncr.engine.peer;

import java.util.Optional;

/**
 * One route lifecycle observation, safe to log or surface in status.
 *
 * <p>It carries only the routing metadata RELAY.md section 10 already grants the relay:
 * repository, peer device and the relay's own route/tunnel identifiers. Credentials, credential
 * IDs, registration IDs, channel tokens, nonces, certificates and tunnel bytes are never
 * observable through an event.
 */
public record RelayEvent(
        Phase phase,
        String repoId,
        String peerDeviceId,
        String routeGeneration,
        String tunnelId,
        RelayCode code,
        boolean retryable) {

    public enum Phase {
        /** The outbound TLS connection to the configured relay is being opened. */
        CONNECTING,
        /** The relay accepted the credential and device proof and returned a pending channel. */
        REGISTERED,
        /** The one-time channel token was returned on the same connection, awaiting the pair. */
        BOUND,
        /** The exact reciprocal pair is present; the tunnel is now an opaque byte path. */
        READY,
        /** The relay refused the channel, or local configuration did. */
        REFUSED,
        /** The route ended. Nothing about durable replication progress follows from this. */
        CLOSED
    }

    public RelayEvent {
        if (phase == null) throw new IllegalArgumentException("phase");
    }

    static RelayEvent of(Phase phase, String repoId, String peerDeviceId) {
        return new RelayEvent(phase, repoId, peerDeviceId, null, null, null, false);
    }

    public Optional<RelayCode> refusal() {
        return Optional.ofNullable(code);
    }

    @Override
    public String toString() {
        StringBuilder text = new StringBuilder("relay ").append(phase.name().toLowerCase(java.util.Locale.ROOT));
        if (repoId != null) text.append(" repo=").append(repoId);
        if (peerDeviceId != null) text.append(" peer=").append(peerDeviceId);
        if (routeGeneration != null) text.append(" route=").append(routeGeneration);
        if (tunnelId != null) text.append(" tunnel=").append(tunnelId);
        if (code != null)
            text.append(" code=").append(code.name()).append(" retryable=").append(retryable);
        return text.toString();
    }
}
