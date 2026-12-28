package io.fginc.syncr.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** A single attempt. A successful local publication is only one part of convergence. */
public record SyncResult(
        Indexer.PollReport discovery,
        Applier.Report application,
        Publisher.Outcome publication,
        Optional<BackendDelivery.Status> backend,
        int unfinished,
        Optional<String> failure,
        Optional<Destination> peer) {
    public enum State {
        COMPLETE,
        PARTIAL,
        BLOCKED,
        FAILED
    }

    public State state() {
        if (failure.isPresent() || discovery == null || application == null || publication == null) return State.FAILED;
        if (discovery.invalid() > 0
                || discovery.gaps().commits().stream().anyMatch(c -> c.state() == Gaps.State.REFUSED)
                || !publishedOrIdle(publication)) return State.BLOCKED;
        if (!discovery.gaps().none()
                || discovery.pending() > 0
                || application.deferredPaths() > 0
                || unfinished > 0
                || !publication.unstable().isEmpty()
                || backend.filter(b -> !b.complete()).isPresent()
                || peer.filter(d -> !d.verified()).isPresent()) return State.PARTIAL;
        return State.COMPLETE;
    }

    static boolean publishedOrIdle(Publisher.Outcome o) {
        return o.published() || "NOTHING_TO_PUBLISH".equals(o.state());
    }

    public boolean complete() {
        return state() == State.COMPLETE;
    }

    SyncResult withPeer(Destination destination) {
        return new SyncResult(
                discovery, application, publication, backend, unfinished, failure, Optional.of(destination));
    }

    public String detail() {
        List<String> reasons = new ArrayList<>();
        failure.ifPresent(reasons::add);
        if (discovery != null) {
            var gaps = discovery.gaps();
            gaps.unchecked().ifPresent(reasons::add);
            if (discovery.pending() > 0
                    || discovery.invalid() > 0
                    || !gaps.commits().isEmpty()) {
                long refused = gaps.commits().stream()
                        .filter(c -> c.state() == Gaps.State.REFUSED)
                        .count();
                reasons.add(Math.max(discovery.pending(), gaps.commits().size() - refused) + " pending, "
                        + Math.max(discovery.invalid(), refused) + " refused");
                gaps.commits().stream().findFirst().ifPresent(c -> reasons.add(c.state() + " " + c.reason()));
                discovery.notes().stream().findFirst().ifPresent(reasons::add);
            }
        }
        if (application != null && application.deferredPaths() > 0) {
            reasons.add(application.deferredPaths() + " deferred paths");
            application.notes().stream().findFirst().ifPresent(reasons::add);
        }
        if (unfinished > 0) reasons.add(unfinished + " pending applications");
        if (publication != null) {
            reasons.add(publication.state());
            if (!publication.unstable().isEmpty())
                reasons.add(publication.unstable().size() + " unstable files");
            publication.notes().stream().findFirst().ifPresent(reasons::add);
        }
        backend.filter(b -> !b.complete())
                .ifPresent(b -> reasons.add("backend: " + b.pending() + " pending " + b.detail()));
        peer.ifPresent(d -> reasons.add(d.toString()));
        return (state() + " " + String.join(", ", reasons)).replace('\n', ' ').replace('\r', ' ');
    }
}
