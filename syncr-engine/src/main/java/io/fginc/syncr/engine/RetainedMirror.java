package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.format.Changeset;
import io.fginc.syncr.format.Commit;
import io.fginc.syncr.format.ObjectFetcher;
import io.fginc.syncr.format.ObjectRef;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.state.h2.Tx;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Keeps a hybrid root's retained history complete when a commit arrives from the backend rather
 * than from a peer (SYN-050).
 *
 * <p>Without this, a folder with two destinations would forward only what it captured itself: a
 * third device could publish to the backend, this device would apply the change to the folder, and
 * the peer on the other side of the direct link would never see it. Retained history is what a peer
 * reads, so a commit that is applied but not retained is a commit this device cannot pass on.
 *
 * <p>The closure comes from the authenticated commit root, never from a list. The commit names its
 * changeset, the changeset names its manifests and the manifests name the data objects, so walking
 * the root is the only enumeration that cannot miss a page the database never recorded.
 */
final class RetainedMirror {

    private final Workspace ws;

    private final RetainedStore store;

    /**
     * Deliberately the backend alone. Reading through the workspace fetcher would answer from
     * retained history, so a gap on the backend would be mirrored as a success against bytes that
     * were already local.
     */
    private final ObjectFetcher backend;

    RetainedMirror(Workspace ws) {
        this.ws = ws;
        this.store = ws.retainedStore().orElseThrow();
        this.backend = new ProviderFetcher(ws.provider(), ws.config().size());
    }

    /** Only a root with both destinations has anything to mirror: a peer root already retains. */
    static boolean applies(Workspace ws) {
        return ws.config().hybrid() && ws.retainedStore().isPresent();
    }

    // Two durable facts form the queue, including debts left by previous versions.
    // Match ObjectSealer.commitNamespace and commitName, never mere object presence.
    private static final String MISSING = """
            FROM remote_commit c
            LEFT JOIN retained_root r
              ON r.namespace = CONCAT('commits/', c.actor_id, '/', CAST(FLOOR(c.seq / 1000) AS BIGINT))
             AND r.name = LPAD(CAST(c.seq AS VARCHAR), 20, '0')
            WHERE c.state = 'INDEXED' AND c.wire_hash IS NOT NULL AND r.catalog_offset IS NULL
            """;

    static int pending(Tx tx) throws SQLException {
        try (var p = tx.connection().prepareStatement("SELECT COUNT(*) " + MISSING);
                var rs = p.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }

    /** Author chains run in sequence order. A cross-actor parent discovered later
     * keeps its child pending until a subsequent pass can verify both roots. */
    int retry(List<String> notes) {
        List<Indexer.IndexedCommit> work = ws.state().transaction(tx -> {
            List<Indexer.IndexedCommit> rows = new ArrayList<>();
            try (var p = tx.connection()
                            .prepareStatement(
                                    "SELECT c.actor_id,c.seq,c.wire_hash " + MISSING + " ORDER BY c.actor_id,c.seq");
                    var rs = p.executeQuery()) {
                while (rs.next()) {
                    rows.add(new Indexer.IndexedCommit(
                            Identifier.parse(rs.getString(1)), rs.getLong(2), rs.getString(3)));
                }
            }
            return rows;
        });
        Identifier blocked = null;
        int outstanding = work.size();
        if (outstanding > 0) {
            try {
                if (ws.bulkReview().forwardingBlocked()) {
                    notes.add("Incoming bulk changes await review before forwarding to peers");
                    return outstanding;
                }
            } catch (IOException e) {
                throw new EngineException("cannot check incoming changes before forwarding", e);
            }
        }
        for (var entry : work) {
            Identifier actor = entry.actor();
            if (actor.equals(blocked)) continue;
            String label = actor.encoded().substring(0, 6) + "/" + entry.seq();
            List<RetainedStore.Ref> closure;
            try {
                var read = ws.reader().readCommit(backend, actor, entry.seq());
                if (!Sha256.hex(read.wireHash()).equals(entry.wireHash())) {
                    throw new EngineException("commit differs from the indexed version");
                }
                closure = stage(actor, new ActorId(actor.encoded()), entry.seq(), read.commit(), entry.wireHash())
                        .orElseThrow(() -> new EngineException("waiting for an earlier retained commit"));
            } catch (IOException | FormatException | StorageException | EngineException e) {
                blocked = actor;
                notes.add(label + ": not retained for peers yet ("
                        + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + ")");
                continue;
            }
            ws.state().transaction(tx -> {
                store.advertise(tx, closure.getLast(), closure);
                return null;
            });
            store.acknowledge();
            outstanding--;
        }
        return outstanding;
    }

    /**
     * Installs everything the commit needs and returns its dependency list with the root last,
     * ready to advertise in the caller's transaction. Empty means this device cannot vouch for the
     * commit's ancestry, which happens when it began retaining part-way through a history: the
     * commit is still indexed and applied, it is simply not offered to peers.
     */
    Optional<List<RetainedStore.Ref>> stage(Identifier actor, ActorId actorId, long seq, Commit commit, String rootHash)
            throws IOException {
        int b = ws.config().size().b();
        Optional<List<RetainedStore.Ref>> inherited =
                RetainedClosure.ancestorsAndControls(ws, store, actor, actorId, seq);
        if (inherited.isEmpty()) return Optional.empty();

        Set<ObjectRef> referenced = Changeset.references(commit.changesetRoot(), backend, ws.sealer());
        ObjectKey rootKey = new ObjectKey(commit.namespace(), commit.name());
        // Shared objects and completed parts of an interrupted attempt already consume
        // quota. Charge only missing objects, but still verify every byte below.
        long missing = ws.state().transaction(tx -> {
            long count = store.presence(tx, rootKey).isEmpty() ? 1 : 0;
            for (ObjectRef ref : referenced) {
                ObjectKey key = new ObjectKey(ref.namespace(), ref.name().encoded());
                if (store.presence(tx, key).isEmpty()) count++;
            }
            return count;
        });
        store.checkCaptureSpace(Math.multiplyExact(missing, b));

        List<RetainedStore.Ref> dependencies = new ArrayList<>();
        for (ObjectRef ref : referenced) {
            byte[] bytes = backend.fetchVerified(ref);
            dependencies.add(store.installExact(
                    new ObjectKey(ref.namespace(), ref.name().encoded()),
                    b,
                    Sha256.hex(ref.hash()),
                    ReplayableSource.of(bytes)));
        }
        dependencies.addAll(inherited.orElseThrow());
        byte[] rootBytes = backend.fetch(rootKey.namespace(), rootKey.name());
        // The root goes last, because the caller advertises the last entry as the root.
        dependencies.add(store.installExact(rootKey, b, rootHash, ReplayableSource.of(rootBytes)));
        return Optional.of(List.copyOf(dependencies));
    }
}
