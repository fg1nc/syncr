package io.fginc.syncr.engine.peer;

import java.io.IOException;
import java.net.Socket;
import java.time.Instant;
import java.util.function.Consumer;

/**
 * An opened relay route: a duplex byte path to exactly one paired device.
 *
 * <p>A route is transport state only. It is not a repository, a receipt or evidence that any
 * object moved; RELAY.md section 8 keeps object identities, commits and durable progress with
 * the inner {@link PeerSession}. Hand the route to
 * {@link PeerEndpoint#connect(RelayRoute)}, which runs the ordinary pinned peer handshake over it.
 */
public final class RelayRoute implements AutoCloseable {
    private final Socket transport;
    private final Socket tcp;
    private final String repoId;
    private final String peerDeviceId;
    private final String routeGeneration;
    private final String tunnelId;
    private final Instant expiresAt;
    private final boolean initiator;
    private final Consumer<RelayEvent> events;
    private boolean attached;
    private boolean ended;

    RelayRoute(
            Socket transport,
            Socket tcp,
            String repoId,
            String peerDeviceId,
            String routeGeneration,
            String tunnelId,
            Instant expiresAt,
            boolean initiator,
            Consumer<RelayEvent> events) {
        this.transport = transport;
        this.tcp = tcp;
        this.repoId = repoId;
        this.peerDeviceId = peerDeviceId;
        this.routeGeneration = routeGeneration;
        this.tunnelId = tunnelId;
        this.expiresAt = expiresAt;
        this.initiator = initiator;
        this.events = events;
    }

    /** The repository the operator's credential named. It is routing metadata, not authorization. */
    public String repoId() {
        return repoId;
    }

    /** The paired device the relay reported, already checked against the credential. */
    public String peerDeviceId() {
        return peerDeviceId;
    }

    /** Distinguishes this route from a stale READY or an earlier reconnect. Local diagnostics only. */
    public String routeGeneration() {
        return routeGeneration;
    }

    /** The relay's own log/metric identifier. It has no peer-protocol meaning. */
    public String tunnelId() {
        return tunnelId;
    }

    public Instant expiresAt() {
        return expiresAt;
    }

    /**
     * Which side drives the inner TLS and OPEN exchange. Both devices dial outbound, so the rule
     * is fixed and symmetric: the lexicographically greater device identifier initiates.
     */
    public boolean initiator() {
        return initiator;
    }

    public RelayEvent event(RelayEvent.Phase phase) {
        return new RelayEvent(phase, repoId, peerDeviceId, routeGeneration, tunnelId, null, false);
    }

    /** An expired peer deadline must also bypass the outer relay TLS writer. */
    Socket tcp() {
        return tcp;
    }

    synchronized Socket attach() {
        if (attached) throw new IllegalStateException("relay route already carries a session");
        attached = true;
        return transport;
    }

    /** Closes the tunnel unless a session has taken it over; then the session owns the socket. */
    @Override
    public void close() {
        synchronized (this) {
            if (attached) return;
            attached = true;
        }
        try {
            transport.close();
        } catch (IOException ignored) {
            // Closing a refused or abandoned route is best effort and carries no diagnostic.
        }
        ended();
    }

    /** Reports the route close exactly once. A close is transport state, never lost work. */
    void ended() {
        synchronized (this) {
            if (ended) return;
            ended = true;
        }
        events.accept(event(RelayEvent.Phase.CLOSED));
    }
}
