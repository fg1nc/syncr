package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.format.MembershipRecord;
import io.fginc.syncr.format.ObjectSealer;
import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.state.h2.CommitLog;
import io.fginc.syncr.storage.spi.ObjectKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * What a retained commit root must carry besides its own objects: the commits it descends from and
 * the control records that authenticate the epoch it belongs to.
 *
 * <p>The retained store authorises reads by reachability from a root, so a root whose closure omits
 * its causal ancestors leaves those ancestors unreadable once it is the newest root covering them.
 * That is why this list is assembled rather than assumed, and why every entry is opened before it
 * is claimed: a closure is a promise that the bytes are there.
 */
final class RetainedClosure {

    private RetainedClosure() {}

    /**
     * The ancestors and controls for one commit, whoever wrote it. Returns empty when an ancestor
     * is not retained, which is not a failure: a device that started retaining part-way through a
     * history simply cannot vouch for what came before, and must not advertise a root that would
     * claim otherwise.
     */
    static Optional<List<RetainedStore.Ref>> ancestorsAndControls(
            Workspace ws, RetainedStore store, Identifier actor, ActorId actorId, long seq) throws java.io.IOException {
        List<ObjectKey> ancestors = ws.state().transaction(tx -> {
            List<ObjectKey> keys = new ArrayList<>();
            try (var p = tx.connection()
                    .prepareStatement(
                            "SELECT DISTINCT parent.actor_id,parent.seq FROM version child JOIN version_parent edge ON edge.child_id=child.id "
                                    + "LEFT JOIN version parent ON parent.id=edge.parent_id WHERE child.actor_id=? AND child.seq=?")) {
                p.setString(1, actorId.value());
                p.setLong(2, seq);
                try (var rs = p.executeQuery()) {
                    while (rs.next()) {
                        // The child's edge can arrive before the referenced actor's version.
                        if (rs.getString(1) == null) return null;
                        keys.add(new ObjectKey(
                                ObjectSealer.commitNamespace(Identifier.parse(rs.getString(1)), rs.getLong(2)),
                                ObjectSealer.commitName(rs.getLong(2))));
                    }
                }
            }
            tx.commitLog().byActor(actorId).stream()
                    .filter(e -> e.seq() < seq && e.state() == CommitLog.State.INDEXED)
                    .max(Comparator.comparingLong(CommitLog.Entry::seq))
                    .ifPresent(e -> keys.add(new ObjectKey(
                            ObjectSealer.commitNamespace(actor, e.seq()), ObjectSealer.commitName(e.seq()))));
            return keys;
        });
        if (ancestors == null) return Optional.empty();
        List<RetainedStore.Ref> refs = new ArrayList<>();
        for (ObjectKey key : ancestors) {
            Optional<RetainedStore.Ref> ref = store.presence(key);
            if (ref.isEmpty()) return Optional.empty();
            store.openExact(ref.orElseThrow()).close();
            refs.add(ref.orElseThrow());
        }
        refs.addAll(controls(ws, store));
        return Optional.of(List.copyOf(refs));
    }

    /**
     * The records that authenticate the repository itself: the bootstrap of every epoch and the
     * membership record of every rotation. They belong to no single commit, which is why a second
     * destination has to be given them explicitly rather than waiting for one to carry them.
     */
    static List<RetainedStore.Ref> controls(Workspace ws, RetainedStore store) throws java.io.IOException {
        List<RetainedStore.Ref> refs = new ArrayList<>();
        for (int epoch = 1; epoch <= ws.epoch(); epoch++) {
            Optional<RetainedStore.Ref> bootstrap = store.presence(Workspace.bootstrapKey(epoch));
            if (epoch == ws.epoch() && bootstrap.isEmpty()) {
                throw new EngineException("current retained bootstrap is missing");
            }
            if (bootstrap.isPresent()) {
                store.openExact(bootstrap.orElseThrow()).close();
                refs.add(bootstrap.orElseThrow());
            }
            if (epoch > 1) {
                RetainedStore.Ref membership = store.presence(
                                new ObjectKey(MembershipRecord.NAMESPACE, MembershipRecord.name(epoch)))
                        .orElseThrow(() -> new EngineException("retained membership record is missing"));
                store.openExact(membership).close();
                refs.add(membership);
            }
        }
        return List.copyOf(refs);
    }

    /** The same list for a commit this device wrote, where a missing ancestor is a real failure. */
    static List<RetainedStore.Ref> required(Workspace ws, RetainedStore store, long seq) throws java.io.IOException {
        return ancestorsAndControls(ws, store, ws.actor(), ws.actorId(), seq)
                .orElseThrow(() -> new EngineException("missing retained ancestor for commit " + seq));
    }
}
