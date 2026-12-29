package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.format.ChangesetRecord;
import io.fginc.syncr.format.Checkpoint;
import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.format.RepositoryWriter;
import io.fginc.syncr.format.SealedObject;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.PathHistory;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.state.h2.CommitLog;
import io.fginc.syncr.state.h2.ManifestRepository;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.StorageException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Checkpoints (SYN-026): a client with a complete view writes an anchor, a
 * fresh client adopts the best valid one and indexes only the commits above
 * its frontier. Validation is against the repository itself, never a
 * pointer: every frontier commit must exist with the stated wire hash, and
 * every version comes out of authenticated objects. Nothing is pruned by a
 * checkpoint; the usual replay continues on top of it.
 */
public final class Checkpoints {

    /** How many commits a client may index beyond the best checkpoint before it writes a new one. */
    public static final int COMMITS_BETWEEN_CHECKPOINTS = 50;

    /** Adoption expands covered sequence numbers into local rows; larger anchors fall back to normal replay. */
    static final long MAX_COVERED_COMMITS = 100_000;

    record Scan(List<Available> available, int unreadable, List<String> notes) {}

    public record Written(Identifier actor, long seq, int versions, int actors, int objects) {}

    public record Restored(Identifier actor, long seq, int versions, int commitsCovered) {}

    /** A checkpoint on the store and how much of the commit history it covers. */
    public record Available(Identifier actor, long seq, Checkpoint checkpoint, long commitsCovered) {}

    private final Workspace ws;

    public Checkpoints(Workspace ws) {
        this.ws = ws;
    }

    /**
     * The history this client can vouch for: each actor's latest commit with nothing pending or refused
     * before it. A commit is indexed only after the predecessor it names, so a missing sequence number is
     * one its author never published. Commits known through a checkpoint carry no hash, and the frontier
     * passes over them to the ones that do.
     */
    Map<ActorId, CommitLog.Entry> frontier() {
        Map<ActorId, List<CommitLog.Entry>> byActor = new TreeMap<>(Comparator.comparing(ActorId::value));
        for (CommitLog.Entry e : ws.state().transaction(tx -> tx.commitLog().all())) {
            byActor.computeIfAbsent(e.actor(), a -> new ArrayList<>()).add(e);
        }
        Map<ActorId, CommitLog.Entry> out = new LinkedHashMap<>();
        byActor.forEach((actor, entries) -> {
            entries.sort(Comparator.comparingLong(CommitLog.Entry::seq));
            CommitLog.Entry last = null;
            for (CommitLog.Entry e : entries) {
                if (e.state() != CommitLog.State.INDEXED) {
                    break;
                }
                if (e.wireHash().isPresent()) {
                    last = e;
                }
            }
            if (last != null) {
                out.put(actor, last);
            }
        });
        return out;
    }

    /** Writes the indexed history covered by the frontier; returns empty when there is nothing to anchor. */
    public Optional<Written> write() {
        new Members(ws).requireCurrent();
        // A checkpoint is named after the last reserved sequence, which must not be handed out again.
        new Publisher(ws).releaseUnfrozen();
        Map<ActorId, CommitLog.Entry> frontier = frontier();
        if (frontier.isEmpty()) {
            return Optional.empty();
        }
        List<Checkpoint.Frontier> entries = new ArrayList<>();
        frontier.forEach((actor, e) -> entries.add(new Checkpoint.Frontier(
                Identifier.parse(actor.value()),
                e.seq(),
                Sha256.fromHex(e.wireHash().orElseThrow()))));
        List<ChangesetRecord> records = ws.state().transaction(tx -> {
            List<ChangesetRecord> out = new ArrayList<>();
            for (RepositoryPath path : tx.versions().paths()) {
                PathHistory history = tx.versions().history(path);
                for (Version v : history.versions()) {
                    CommitLog.Entry bound = frontier.get(v.dot().actor());
                    if (bound == null || v.dot().sequence() > bound.seq()) {
                        continue; // commits beyond the frontier are replayed after this checkpoint
                    }
                    if (v.kind() == Kind.FILE) {
                        List<ManifestRepository.Entry> rows = tx.manifests().load(v.id());
                        if (rows.isEmpty() && v.content().length() != 0) {
                            continue; // a version whose manifest never arrived cannot be anchored
                        }
                        out.add(ChangesetRecord.of(v, Indexer.fromRows(v, rows)));
                    } else {
                        out.add(ChangesetRecord.of(v));
                    }
                }
            }
            return out;
        });
        long seq = ws.state().lastReserved();
        RepositoryWriter.CheckpointSet set = ws.writer()
                .writeCheckpoint(
                        ws.config().repoId(),
                        ws.descriptor().epoch(),
                        ws.actor(),
                        seq,
                        entries,
                        records,
                        System.currentTimeMillis());
        if (ws.retainedStore().isPresent()) {
            return Optional.of(retainCheckpoint(set, seq));
        } else {
            for (SealedObject object : set.uploadOrder()) {
                ConfirmedWrites.put(
                        ws.provider(),
                        new ObjectKey(object.namespace(), object.name()),
                        object.bytes(),
                        "checkpoint object " + object.name());
            }
        }
        return Optional.of(new Written(
                ws.actor(),
                seq,
                records.size(),
                entries.size(),
                set.uploadOrder().size()));
    }

    private Written retainCheckpoint(RepositoryWriter.CheckpointSet set, long seq) {
        RetainedStore store = ws.retainedStore().orElseThrow();
        Spool spool = new Spool(
                Config.stateDirectory(ws.root())
                        .resolve("checkpoint")
                        .resolve(ws.actor().encoded()),
                seq,
                true);
        try {
            Optional<List<Spool.Item>> frozen = spool.read();
            if (frozen.isEmpty()) {
                spool.discard();
                store.checkCaptureSpace(Math.multiplyExact(
                        (long) set.uploadOrder().size(), ws.config().size().b()));
                spool.freeze(set.uploadOrder());
                frozen = spool.read();
            }
            Spool.Item frozenRoot = frozen.orElseThrow().getLast();
            if (frozenRoot.kind() != io.fginc.syncr.crypto.ObjectKind.CHECKPOINT
                    || !frozenRoot.namespace().equals(Checkpoint.namespace(ws.actor()))
                    || !frozenRoot.name().equals(io.fginc.syncr.format.ObjectSealer.commitName(seq))) {
                throw new EngineException("frozen checkpoint root differs from its expected author/sequence");
            }
            List<RetainedStore.Ref> refs = new ArrayList<>();
            for (Spool.Item item : frozen.orElseThrow()) {
                byte[] bytes = java.nio.file.Files.readAllBytes(item.file());
                ws.sealer().open(item.kind(), item.namespace(), item.name(), bytes);
                refs.add(store.installExact(
                        new ObjectKey(item.namespace(), item.name()),
                        ws.config().size().b(),
                        Sha256.hex(item.hash()),
                        io.fginc.syncr.storage.spi.ReplayableSource.of(item.file())));
            }
            store.verifyRetained();
            RetainedStore.Ref root = refs.getLast();
            Checkpoint checkpoint = ws.reader().readCheckpoint(ws.fetcher(), ws.actor(), seq);
            if (!checkpoint.repoId().equals(ws.config().repoId())
                    || checkpoint.epoch() < 1
                    || checkpoint.epoch() > ws.epoch()) {
                throw new EngineException("frozen checkpoint belongs to another repository or epoch");
            }
            List<ChangesetRecord> records = ws.reader().readCheckpointRecords(ws.fetcher(), checkpoint);
            if (records.size() != checkpoint.versionCount()) {
                throw new EngineException("frozen checkpoint version count differs from its authenticated records");
            }
            for (ChangesetRecord record : records) {
                if (record.manifest().isPresent()) {
                    ws.reader().restore(ws.fetcher(), record.manifest().get(), java.io.OutputStream.nullOutputStream());
                }
            }
            for (var ref :
                    io.fginc.syncr.format.Changeset.references(checkpoint.changesetRoot(), ws.fetcher(), ws.sealer())) {
                ws.fetcher().fetchVerified(ref);
                refs.add(new RetainedStore.Ref(
                        new ObjectKey(ref.namespace(), ref.name().encoded()),
                        ws.config().size().b(),
                        Sha256.hex(ref.hash())));
            }
            for (Checkpoint.Frontier entry : checkpoint.frontier()) {
                ObjectKey key = new ObjectKey(
                        io.fginc.syncr.format.ObjectSealer.commitNamespace(entry.actor(), entry.seq()),
                        io.fginc.syncr.format.ObjectSealer.commitName(entry.seq()));
                var ref = new RetainedStore.Ref(key, ws.config().size().b(), Sha256.hex(entry.wireHash()));
                store.openExact(ref).close();
                refs.add(ref);
            }
            ws.state().transaction(tx -> {
                store.advertise(tx, root, refs);
                // Existing checkpoints include full history/manifests. Preserve its already
                // retained closure using a database set operation, without an unbounded Java list.
                try (var p = tx.connection()
                        .prepareStatement("INSERT INTO retained_dependency(root_offset,namespace,name) "
                                + "SELECT r.catalog_offset,o.namespace,o.name FROM retained_root r,retained_object o "
                                + "WHERE r.namespace=? AND r.name=? "
                                + "AND (o.namespace IN ('meta','membership') OR EXISTS "
                                + "(SELECT 1 FROM retained_dependency d WHERE d.namespace=o.namespace AND d.name=o.name)) "
                                + "AND NOT EXISTS (SELECT 1 FROM retained_dependency same WHERE same.root_offset=r.catalog_offset "
                                + "AND same.namespace=o.namespace AND same.name=o.name)")) {
                    p.setString(1, root.key().namespace());
                    p.setString(2, root.key().name());
                    p.executeUpdate();
                }
                return null;
            });
            store.acknowledge();
            // Keep the exact checkpoint bundle: repeat writes at the same frontier
            // must never reseal its deterministic checkpoint key with different bytes.
            return new Written(
                    checkpoint.actor(),
                    checkpoint.seq(),
                    records.size(),
                    checkpoint.frontier().size(),
                    frozen.orElseThrow().size());
        } catch (java.io.IOException e) {
            throw new EngineException(
                    "retained checkpoint failed; preserve frozen bytes and retry after freeing space", e);
        }
    }

    /** Every checkpoint on the store, best first: the one covering the most commits, then the most recent. */
    public List<Available> available() {
        return scan().available();
    }

    /** Collection must see failed roots, even though bootstrap may skip them. */
    Scan scan() {
        int unreadable = 0;
        List<String> notes = new ArrayList<>();
        List<Available> out = new ArrayList<>();
        List<String> actors;
        try {
            actors = listAll(Checkpoint.NAMESPACE).childNamespaces();
        } catch (StorageException e) {
            if (e.kind() == FailureKind.NOT_FOUND) {
                return new Scan(out, 0, notes);
            }
            return new Scan(out, 1, List.of("checkpoint enumeration failed: " + e.getMessage()));
        }
        for (String child : actors) {
            Identifier actor;
            try {
                actor = Identifier.parse(child);
            } catch (FormatException e) {
                continue;
            }
            List<String> names;
            try {
                names = listAll(Checkpoint.namespace(actor)).names();
            } catch (StorageException e) {
                unreadable++;
                notes.add("checkpoint enumeration failed for " + actor + ": " + e.getMessage());
                continue;
            }
            for (String name : names) {
                long seq;
                try {
                    seq = Long.parseLong(name);
                } catch (NumberFormatException e) {
                    continue;
                }
                try {
                    Checkpoint checkpoint = ws.reader().readCheckpoint(ws.fetcher(), actor, seq);
                    if (!checkpoint.repoId().equals(ws.config().repoId())) {
                        continue;
                    }
                    long covered = 0;
                    for (Checkpoint.Frontier f : checkpoint.frontier()) {
                        covered = f.seq() > Long.MAX_VALUE - covered ? Long.MAX_VALUE : covered + f.seq();
                    }
                    out.add(new Available(actor, seq, checkpoint, covered));
                } catch (FormatException | StorageException e) {
                    unreadable++;
                    notes.add("checkpoint " + actor + "/" + seq + " cannot be read: " + e.getMessage());
                }
            }
        }
        out.sort(Comparator.comparingLong(Available::commitsCovered)
                .reversed()
                .thenComparing(Comparator.comparingLong(Available::seq).reversed()));
        return new Scan(List.copyOf(out), unreadable, List.copyOf(notes));
    }

    private ListPage listAll(String namespace) {
        List<String> names = new ArrayList<>();
        List<String> children = new ArrayList<>();
        Optional<String> token = Optional.empty();
        do {
            ListPage page = ws.provider().list(namespace, token);
            names.addAll(page.names());
            children.addAll(page.childNamespaces());
            token = page.nextToken();
        } while (token.isPresent());
        return new ListPage(names, children, Optional.empty());
    }

    /**
     * For a client that has indexed nothing yet: adopts the best checkpoint
     * whose frontier the store confirms. Returns what was adopted, or empty
     * with the reason in {@code notes} when none qualified.
     */
    public Optional<Restored> restoreIfFresh(List<String> notes) {
        boolean fresh = ws.state().reader().latestSequences().isEmpty();
        if (!fresh) {
            return Optional.empty();
        }
        for (Available candidate : available()) {
            Checkpoint checkpoint = candidate.checkpoint();
            String label = candidate.actor().encoded().substring(0, 6) + "/" + candidate.seq();
            if (checkpoint.epoch() > ws.descriptor().epoch()) {
                notes.add("checkpoint " + label + " is from epoch " + checkpoint.epoch() + "; ignored");
                continue;
            }
            if (candidate.commitsCovered() > MAX_COVERED_COMMITS) {
                notes.add("checkpoint " + label + " exceeds the bounded adoption limit; replaying commits instead");
                continue;
            }
            boolean confirmed = true;
            for (Checkpoint.Frontier f : checkpoint.frontier()) {
                // A checkpoint that vouches for a retired actor beyond its fence is not adopted (SYN-027).
                Optional<io.fginc.syncr.format.MembershipRecord.Retired> retirement = ws.retirement(f.actor());
                if (retirement.isPresent() && retirement.get().fences(f.seq(), f.wireHash())) {
                    notes.add("checkpoint " + label + " covers commits of retired actor "
                            + f.actor().encoded().substring(0, 6) + " beyond its fence; ignored");
                    confirmed = false;
                    break;
                }
                Optional<byte[]> hash = ws.reader().commitHash(ws.fetcher(), f.actor(), f.seq());
                if (hash.isEmpty() || !Arrays.equals(hash.get(), f.wireHash())) {
                    notes.add("checkpoint " + label + " names commit "
                            + f.actor().encoded().substring(0, 6) + "/" + f.seq()
                            + " which the store does not confirm; ignored");
                    confirmed = false;
                    break;
                }
            }
            if (!confirmed) {
                continue;
            }
            List<ChangesetRecord> records;
            try {
                records = ws.reader().readCheckpointRecords(ws.fetcher(), checkpoint);
            } catch (FormatException | StorageException e) {
                notes.add("checkpoint " + label + " cannot be read: " + e.getMessage() + "; ignored");
                continue;
            }
            try {
                for (ChangesetRecord record : records) {
                    LocalPaths.validate(record.version().path().value());
                }
            } catch (EngineException e) {
                notes.add("checkpoint " + label + " contains an unsafe repository path; ignored: " + e.getMessage());
                continue;
            }
            Map<ActorId, Long> bounds = new java.util.HashMap<>();
            checkpoint.frontier().forEach(f -> bounds.put(new ActorId(f.actor().encoded()), f.seq()));
            boolean outsideFrontier = records.stream().anyMatch(record -> {
                var dot = record.version().dot();
                return dot.sequence() > bounds.getOrDefault(dot.actor(), 0L);
            });
            if (outsideFrontier) {
                notes.add("checkpoint " + label + " contains a version outside its authenticated frontier; ignored");
                continue;
            }
            int commits = ws.state().transaction(tx -> {
                for (ChangesetRecord record : records) {
                    tx.versions().save(record.version());
                    if (record.manifest().isPresent()) {
                        tx.manifests()
                                .save(
                                        record.version().id(),
                                        Indexer.toRows(record.manifest().get()));
                    }
                }
                int count = 0;
                for (Checkpoint.Frontier f : checkpoint.frontier()) {
                    ActorId actor = new ActorId(f.actor().encoded());
                    for (long s = 1; s < f.seq(); s++) {
                        tx.commitLog()
                                .record(
                                        actor,
                                        s,
                                        Optional.empty(),
                                        CommitLog.State.INDEXED,
                                        "covered by checkpoint " + label);
                        count++;
                    }
                    tx.commitLog()
                            .record(
                                    actor,
                                    f.seq(),
                                    Optional.of(Sha256.hex(f.wireHash())),
                                    CommitLog.State.INDEXED,
                                    "covered by checkpoint " + label);
                    count++;
                }
                return count;
            });
            notes.add("restored checkpoint " + label + ": " + records.size() + " versions, " + commits
                    + " commits covered");
            return Optional.of(new Restored(candidate.actor(), candidate.seq(), records.size(), commits));
        }
        return Optional.empty();
    }

    /** True when this client has indexed many more commits than the best checkpoint on the store covers. */
    public boolean due() {
        long mine = frontier().values().stream().mapToLong(CommitLog.Entry::seq).sum();
        if (mine == 0) {
            return false;
        }
        List<Available> existing = available();
        long best = existing.isEmpty() ? 0 : existing.getFirst().commitsCovered();
        return mine - best >= COMMITS_BETWEEN_CHECKPOINTS;
    }

    /** Writes a checkpoint when {@link #due()}; the daemon calls this after pulls. */
    public Optional<Written> writeIfDue() {
        return due() ? write() : Optional.empty();
    }

    static FileManifest manifestOf(Version v, List<ManifestRepository.Entry> rows) {
        return Indexer.fromRows(v, rows);
    }
}
