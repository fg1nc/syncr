package io.fginc.syncr.engine;

import java.time.Instant;

/** Evidence expires with the session. A link or a poll attempt alone proves no delivery. */
public record Destination(String name, State state, long pending, Instant lastVerified, String detail) {
    public enum State {
        SYNCED,
        ACTIVE,
        PENDING,
        NEEDS_ATTENTION,
        FAILED,
        OFFLINE,
        PAUSED,
        UNKNOWN
    }

    public boolean verified() {
        return state == State.SYNCED;
    }

    static long outstanding(PeerProgress.Summary p) {
        return Math.max(p.locallyRecorded() - p.applicationApplied(), p.pending() + p.applicationPending());
    }

    static Destination peer(PeerRuntime.Status p, boolean paused) {
        long count = outstanding(p.progress());
        State state;
        if (paused) state = State.PAUSED;
        else if (p.progress().invalid() > 0 || "needs-attention".equals(p.connection())) state = State.NEEDS_ATTENTION;
        else if ("connecting".equals(p.connection())) state = State.ACTIVE;
        else if (!"connected".equals(p.connection())) state = State.OFFLINE;
        else if (p.error() != null) state = State.FAILED;
        else if (count > 0) state = State.PENDING;
        else if (!p.inventoryKnown() || p.lastVerified() == null) state = State.UNKNOWN;
        else state = State.SYNCED;
        return new Destination("peer", state, count, p.lastVerified(), p.error() == null ? p.connection() : p.error());
    }

    @Override
    public String toString() {
        return name + ": " + state + ", " + pending + " pending, last verified "
                + (lastVerified == null ? "unknown" : lastVerified) + (detail == null ? "" : " (" + detail + ")");
    }
}
