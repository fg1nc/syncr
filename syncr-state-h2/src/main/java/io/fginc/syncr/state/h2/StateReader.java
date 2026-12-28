package io.fginc.syncr.state.h2;

import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.PathHistory;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Fixed queries over the root's single connection. Each call returns detached values.
 * Callers cannot issue SQL, reserve a sequence, write through a repository or hold a
 * cursor while doing filesystem or network work.
 */
public final class StateReader {
    private final StateStore store;

    StateReader(StateStore store) {
        this.store = store;
    }

    /** All versions needed for causal validation, without object lists or the commit log. */
    public record Projection(
            Map<RepositoryPath, PathHistory> histories,
            Map<RepositoryPath, Materialization.Row> materialized,
            Map<RepositoryPath, List<ConflictRepository.Row>> conflicts) {}

    public Projection projection() {
        return store.query(tx -> {
            Map<RepositoryPath, List<ConflictRepository.Row>> conflicts = new HashMap<>();
            for (var row : tx.conflicts().open()) {
                conflicts
                        .computeIfAbsent(row.path(), ignored -> new ArrayList<>())
                        .add(row);
            }
            return new Projection(
                    tx.versions().histories(), tx.materialization().all(), conflicts);
        });
    }

    /** What the index knows directly inside one directory. */
    public record Directory(
            Map<RepositoryPath, PathHistory> histories, Map<RepositoryPath, Materialization.Row> materialized) {}

    /** {@code prefix} is empty for the root, otherwise the directory's path with a final slash. */
    public Directory directory(String prefix) {
        return store.query(tx -> new Directory(
                tx.versions().directory(prefix), tx.materialization().directory(prefix)));
    }

    /** A single local query for hybrid status. Polling must never force a durable checkpoint. */
    public record Delivery(long highWater, long through, String error) {}

    public Delivery delivery() {
        return store.query(tx -> {
            try (var p = tx.connection().prepareStatement("""
                    SELECT r.high_water, COALESCE(d.through_offset, 0), d.last_error
                    FROM retained_store r LEFT JOIN backend_delivery d ON d.singleton=r.singleton
                    WHERE r.singleton=1
                    """);
                    var rows = p.executeQuery()) {
                if (!rows.next()) throw new StateException("retained catalog disappeared");
                return new Delivery(rows.getLong(1), rows.getLong(2), rows.getString(3));
            }
        });
    }

    /** One read-only probe, shared by every link on the root. A pending journal always forces recovery. */
    public long idlePeerRevision() {
        return store.query(tx -> {
            try (var p = tx.connection()
                            .prepareStatement(
                                    "SELECT revision FROM peer_projection WHERE singleton=1 AND repaired AND baseline_ready "
                                            + "AND pending_paths=0 AND NOT EXISTS (SELECT 1 FROM apply_journal "
                                            + "WHERE state IN ('PLANNED','STAGED','CHECKED','REPLACING'))");
                    var rows = p.executeQuery()) {
                return rows.next() ? rows.getLong(1) : -1L;
            }
        });
    }

    public record Snapshot(
            Map<RepositoryPath, PathHistory> histories,
            Map<VersionId, List<ManifestRepository.Entry>> manifests,
            List<CommitLog.Entry> commits) {}

    public Snapshot snapshot() {
        return store.query(tx -> new Snapshot(
                tx.versions().histories(), tx.manifests().all(), tx.commitLog().all()));
    }

    public Map<RepositoryPath, Materialization.Row> materialized() {
        return store.query(tx -> tx.materialization().all());
    }

    public Map<RepositoryPath, Version> appliedVersions() {
        return store.query(tx -> tx.versions().applied());
    }

    public PathHistory history(RepositoryPath path) {
        return store.query(tx -> tx.versions().history(path));
    }

    public Optional<Version> version(VersionId id) {
        return store.query(tx -> tx.versions().load(id));
    }

    public List<ManifestRepository.Entry> manifest(VersionId id) {
        return store.query(tx -> tx.manifests().load(id));
    }

    public Optional<ConflictRepository.Row> artifact(String name) {
        return store.query(tx -> tx.conflicts().openByArtifact(name));
    }

    public List<ConflictRepository.Row> conflicts(RepositoryPath path) {
        return store.query(tx -> tx.conflicts().byPath(path));
    }

    public List<CollisionRepository.Row> collisions() {
        return store.query(tx -> tx.collisions().all());
    }

    public List<ApplyJournal.Entry> unfinishedApplies() {
        return store.query(tx -> tx.journal().unfinished());
    }

    public List<Outbox.Job> unfinishedPublications() {
        return store.query(tx -> tx.outbox().unfinished());
    }

    public Map<ActorId, Long> latestSequences() {
        return store.query(tx -> tx.commitLog().latestSequences());
    }

    public List<CommitLog.Entry> commits(ActorId actor) {
        return store.query(tx -> tx.commitLog().byActor(actor));
    }

    public Optional<CommitLog.Entry> commit(ActorId actor, long sequence) {
        return store.query(tx -> tx.commitLog().get(actor, sequence));
    }

    /** True while a commit of this repository needs a newer version of syncr; see {@link CommitLog#NEEDS_UPDATE}. */
    public boolean needsUpdate() {
        return store.query(tx -> tx.commitLog().needsUpdate());
    }

    /** What is known and not indexed; {@code unfinished} is true while another device is still listing its commits. */
    public record Backlog(List<CommitLog.Entry> known, List<CommitLog.Announced> announced, boolean unfinished) {}

    public Backlog backlog() {
        return store.query(tx -> new Backlog(
                tx.commitLog().notIndexed(),
                tx.commitLog().announcedNotIndexed(),
                tx.commitLog().listingUnfinished()));
    }

    public Optional<CommitLog.Entry> sibling(ActorId actor, long sequence, String chainDetail) {
        return store.query(tx -> tx.commitLog().sibling(actor, sequence, chainDetail));
    }

    public Optional<CommitLog.Entry> indexedByHash(ActorId actor, String hash) {
        return store.query(tx -> tx.commitLog().indexedByHash(actor, hash));
    }
}
