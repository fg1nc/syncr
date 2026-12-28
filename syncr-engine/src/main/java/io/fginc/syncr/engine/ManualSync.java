package io.fginc.syncr.engine;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** One explicit sync, under either a standalone workspace lease or the hosted root coordinator. */
public record ManualSync(SyncResult result, Applier.Report firstApply, List<String> notes) {
    public static ManualSync run(Workspace ws, Path configDir) throws IOException {
        var pass = run(ws, null, null, RootSession.Listener.NONE);
        if (!ws.config().hybrid() || PeerConfiguration.load(configDir).find(ws.root()) == null) return pass;
        var peer = new Destination(
                "peer",
                Destination.State.UNKNOWN,
                new PeerProgress(ws).localSummary().pending(),
                null,
                "start the daemon to verify delivery");
        return new ManualSync(pass.result.withPeer(peer), pass.firstApply, pass.notes);
    }

    static ManualSync run(Workspace ws, LocalSync local, RemoteSync remote, RootSession.Listener listener)
            throws IOException {
        List<String> notes = new ArrayList<>();
        Indexer indexer = new Indexer(ws);
        var poll = indexer.poll();
        // An epoch change invalidates application and delivery as well as publication.
        if (ws.fenced().isPresent()) {
            String reason = ws.fenced().orElseThrow();
            var skipped = new Applier.Report(0, 0, 0, 0, List.of());
            var blocked = new Publisher.Outcome(Optional.empty(), 0, 0, 0, "FENCED", List.of(reason), List.of());
            var result =
                    new SyncResult(poll, skipped, blocked, Optional.empty(), 0, Optional.empty(), Optional.empty());
            if (remote != null) remote.observed(result, indexer.pendingRetention());
            return new ManualSync(result, skipped, List.of());
        }
        var applied = new Applier(ws).apply();
        listener.pulled(ws, poll, applied);
        var publication = local == null ? new Publisher(ws).publish() : local.publishNow();
        if (!"NOTHING_TO_PUBLISH".equals(publication.state())) listener.published(ws, publication);
        var latest = applied;
        // The first pass ran before the publication. Whatever it left open may be settled by now: a local
        // edit that has been published, or a version of this device whose upload had been interrupted.
        if (publication.published()
                && (applied.localChanges() > 0
                        || applied.deferredPaths() > 0
                        || !ws.state().reader().unfinishedApplies().isEmpty())) {
            latest = new Applier(ws).apply();
            latest.notes().stream().filter(n -> !applied.notes().contains(n)).forEach(notes::add);
        }
        var backend = BackendDelivery.of(ws).map(BackendDelivery::deliverAll);
        backend.filter(b -> !b.complete()).ifPresent(b -> listener.note(ws, b.detail()));
        if (poll.indexed() > 0 && remote != null) remote.checkpoint();
        try {
            new Maintenance(ws).acknowledgeIfQuiet().ifPresent(notes::add);
        } catch (RuntimeException e) {
            notes.add("maintenance: " + e.getMessage());
        }
        notes.forEach(n -> listener.note(ws, n));
        var result = new SyncResult(
                poll,
                latest,
                publication,
                backend,
                ws.state().reader().unfinishedApplies().size(),
                ws.fenced(),
                Optional.empty());
        if (remote != null) remote.observed(result, indexer.pendingRetention());
        return new ManualSync(result, applied, List.copyOf(notes));
    }
}
