package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class SyncResultTest {
    private static SyncResult run(long pending) {
        return new SyncResult(
                new Indexer.PollReport(0, 0, 0, 0, List.of(), new Gaps(List.of(), Optional.empty())),
                new Applier.Report(0, 0, 0, 0, List.of()),
                new Publisher.Outcome(Optional.empty(), 0, 0, 0, "NOTHING_TO_PUBLISH"),
                Optional.of(new BackendDelivery.Status(1, pending, 0, "try again")),
                0,
                Optional.empty(),
                Optional.empty());
    }

    private static PeerRuntime.Status peer(String connection, Instant verified, long applied) {
        return new PeerRuntime.Status(
                Path.of("folder"),
                "repo",
                "device",
                "address",
                connection,
                "",
                null,
                Instant.EPOCH,
                Instant.EPOCH,
                verified,
                verified != null,
                new PeerProgress.Summary(2, 2, 2, 2 - applied, applied, 0, 0, 0));
    }

    @Test
    void nativeAndWebEnvelopeMapsStatesIndependentlyOfDisplayText() {
        var complete = run(0);
        var pending = run(2);
        var blocked = new SyncResult(
                complete.discovery(),
                complete.application(),
                new Publisher.Outcome(
                        Optional.empty(), 0, 0, 0, "PEER_BASELINE_PENDING", List.of("waiting for history"), List.of()),
                complete.backend(),
                0,
                Optional.empty(),
                Optional.empty());
        var missing = new SyncResult(
                new Indexer.PollReport(1, 0, 1, 0, List.of("missing manifest"), new Gaps(List.of(), Optional.empty())),
                complete.application(),
                complete.publication(),
                complete.backend(),
                0,
                Optional.empty(),
                Optional.empty());
        var attempts = List.of(complete, blocked, missing, pending).stream()
                .map(result -> new Daemon.Attempt(Path.of("folder"), result.state(), result.detail()))
                .toList();
        String mixed = Daemon.syncJson(attempts);
        assertTrue(mixed.contains("\"ok\":false"), mixed);
        assertTrue(mixed.contains("\"state\":\"BLOCKED\""), mixed);
        assertTrue(mixed.contains("waiting for history"), mixed);
        assertTrue(mixed.contains("missing manifest"), mixed);
        assertTrue(mixed.contains("backend: 2 pending"), mixed);
        String clean = Daemon.syncJson(
                List.of(new Daemon.Attempt(Path.of("notes"), SyncResult.State.COMPLETE, "label: failed: quoted")));
        assertTrue(clean.contains("\"ok\":true"), clean);
        assertFalse(clean.contains("\"error\":"), clean);
    }

    @Test
    void pendingBackendAndPeerAreIndependent() {
        var success = Destination.peer(peer("connected", Instant.EPOCH, 2), false);
        var pending = Destination.peer(peer("connected", Instant.EPOCH, 1), false);
        assertEquals(1, pending.pending());
        assertEquals(SyncResult.State.PARTIAL, run(1).withPeer(success).state());
        assertTrue(run(1).detail().contains("backend: 1 pending"));
        assertFalse(run(0).withPeer(pending).complete());
        assertTrue(run(0).withPeer(success).complete());
    }

    @Test
    void reconnectNeedsFreshEvidenceAndPauseDoesNotEraseHistory() {
        var offline = Destination.peer(peer("backoff", Instant.EPOCH, 2), false);
        assertEquals(Destination.State.OFFLINE, offline.state());
        assertEquals(Instant.EPOCH, offline.lastVerified());
        assertFalse(run(0).withPeer(offline).complete());
        assertEquals(
                Destination.State.UNKNOWN,
                Destination.peer(peer("connected", null, 2), false).state());
        assertEquals(
                Destination.State.PAUSED,
                Destination.peer(peer("connected", Instant.EPOCH, 2), true).state());
    }
}
