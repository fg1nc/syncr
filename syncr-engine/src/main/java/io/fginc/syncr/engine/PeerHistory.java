package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.format.Commit;
import io.fginc.syncr.format.DependencyPages;
import io.fginc.syncr.format.ManifestEntry;
import io.fginc.syncr.format.MembershipRecord;
import io.fginc.syncr.format.ObjectRef;
import io.fginc.syncr.format.ObjectSealer;
import io.fginc.syncr.format.RecordCodec;
import io.fginc.syncr.format.RepositoryReader;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.state.h2.CommitLog;
import io.fginc.syncr.state.h2.Tx;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.bouncycastle.crypto.digests.SHA256Digest;

/**
 * Durable receiver of authenticated encrypted history. Discovery, object presence,
 * complete retention, causal indexing and filesystem application are separate boundaries.
 * Each work unit opens at most one B-sized object or verifies one file segment.
 */
public final class PeerHistory {
    @FunctionalInterface
    public interface Fetcher {
        void fetch(RetainedStore.Ref ref, OutputStream destination) throws IOException;
    }

    public record Step(int downloaded, int retained, int invalid, int pending, int advanced) {}

    public record Status(String state, boolean retained, String error) {}

    private record Root(long id, RetainedStore.Ref ref, String actor, long seq, String previous) {}

    private record Work(
            long id, RetainedStore.Ref ref, String kind, String owner, int depth, int remaining, int start) {}

    private final Workspace ws;
    private final RetainedStore store;

    public PeerHistory(Workspace workspace) {
        ws = workspace;
        store = ws.retainedStore()
                .orElseThrow(() -> new IllegalArgumentException("peer history requires retained storage"));
    }

    /** Call in the same transaction that saves the inventory page's cursor. */
    public static void discover(Tx tx, List<RetainedStore.Ref> roots) throws SQLException {
        if (roots.size() > RetainedStore.MAX_PAGE)
            throw new IllegalArgumentException("discovery page exceeds 128 roots");
        for (RetainedStore.Ref ref : roots) {
            if (!ref.key().namespace().startsWith("commits/")
                    && !ref.key().namespace().startsWith("checkpoints/")) {
                throw new IllegalArgumentException("inventory entry is not a history root");
            }
            try (var p = statement(
                            tx,
                            "SELECT wire_size,wire_hash FROM peer_history_root WHERE namespace=? AND name=?",
                            ref.key().namespace(),
                            ref.key().name());
                    var rs = p.executeQuery()) {
                if (rs.next()) {
                    if (rs.getInt(1) != ref.B() || !rs.getString(2).equals(ref.hash())) {
                        throw new FormatException("peer inventory changes an immutable history identity");
                    }
                    continue;
                }
            }
            String actor = ref.key().namespace().split("/")[1];
            update(
                    tx,
                    "INSERT INTO peer_history_root(namespace,name,wire_size,wire_hash,actor_id,seq,state,detail) VALUES(?,?,?,?,?,?,?,?)",
                    ref.key().namespace(),
                    ref.key().name(),
                    ref.B(),
                    ref.hash(),
                    actor,
                    Long.parseLong(ref.key().name()),
                    "DISCOVERED",
                    ref.key().namespace().startsWith("checkpoints/")
                            ? "checkpoint hint; original commits are replayed"
                            : null);
        }
    }

    public Status status(RetainedStore.Ref ref) {
        return ws.state().transaction(tx -> {
            if (store.eligible(tx, ref)) {
                // Also reconcile the retained store's uncertain-durability guard and exact root bytes.
                store.readPresent(tx, ref);
                return new Status("RETAINED", true, null);
            }
            try (var p = statement(
                            tx,
                            "SELECT state,wire_size,wire_hash FROM peer_history_root WHERE namespace=? AND name=?",
                            ref.key().namespace(),
                            ref.key().name());
                    var rs = p.executeQuery()) {
                if (!rs.next()) return new Status("UNKNOWN", false, null);
                if (rs.getInt(2) != ref.B() || !rs.getString(3).equals(ref.hash()))
                    return new Status("INVALID", false, "INVALID_OBJECT");
                String state = rs.getString(1);
                // The database can lead the retained marker during its final force.
                if (state.equals("RETAINED")) state = "PENDING_DEPENDENCIES";
                return new Status(state, false, state.equals("INVALID") ? "INVALID_OBJECT" : null);
            }
        });
    }

    /** Invoked in the same transaction as a causal rejection: no crash can expose invalid descendants. */
    public static void reject(Tx tx, String actor, long sequence) throws SQLException {
        update(
                tx,
                "UPDATE peer_history_root SET state='INVALID',detail='causal indexing rejected history' WHERE actor_id=? AND seq=? AND namespace LIKE 'commits/%'",
                actor,
                sequence);
        propagateInvalid(tx);
    }

    private static void propagateInvalid(Tx tx) throws SQLException {
        int changed;
        do {
            try (var p = statement(
                    tx,
                    "UPDATE peer_history_root h SET state='INVALID',detail='invalid retained ancestor' "
                            + "WHERE h.state<>'INVALID' AND EXISTS(SELECT 1 FROM peer_history_object d JOIN peer_history_root bad "
                            + "ON d.namespace=bad.namespace AND d.name=bad.name AND d.wire_hash=bad.wire_hash "
                            + "WHERE d.root_id=h.id AND bad.state='INVALID')")) {
                changed = p.executeUpdate();
            }
        } while (changed > 0);
    }

    /** A later causal rejection revokes eligibility, never ciphertext. */
    public void indexed(RetainedStore.Ref ref, io.fginc.syncr.state.h2.CommitLog.State outcome) {
        if (outcome != io.fginc.syncr.state.h2.CommitLog.State.INVALID) return;
        ws.state().transaction(tx -> {
            reject(
                    tx,
                    ref.key().namespace().split("/")[1],
                    Long.parseLong(ref.key().name()));
            return null;
        });
    }

    public long pendingCommits() {
        return count("state IN ('DISCOVERED','PENDING_DEPENDENCIES')");
    }

    public long invalidCommits() {
        return count("state='INVALID'");
    }

    private long count(String predicate) {
        return ws.state().transaction(tx -> {
            try (var p = statement(
                            tx,
                            "SELECT COUNT(*) FROM peer_history_root WHERE namespace LIKE 'commits/%' AND "
                                    + predicate);
                    var rs = p.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    /** Every complete incoming commit still awaiting causal indexing, including blocked descendants. */
    public long pendingIndexCommits() {
        return ws.state().transaction(tx -> {
            try (var p = statement(
                            tx,
                            "SELECT COUNT(*) FROM peer_history_root h WHERE h.state='RETAINED' AND h.namespace LIKE 'commits/%' "
                                    + "AND NOT EXISTS(SELECT 1 FROM remote_commit c WHERE c.actor_id=h.actor_id AND c.seq=h.seq AND c.state IN ('INDEXED','INVALID'))");
                    var rs = p.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    /** Retry after restart too: choose the indexed ancestry frontier, so blocked children cannot starve parents. */
    public List<RetainedStore.Ref> readyToIndex(int limit) {
        if (limit < 1 || limit > 128) throw new IllegalArgumentException("invalid index page size");
        return ws.state().transaction(tx -> {
            List<RetainedStore.Ref> refs = new ArrayList<>();
            try (var p = statement(
                            tx,
                            "SELECT h.namespace,h.name,h.wire_size,h.wire_hash FROM peer_history_root h "
                                    + "WHERE h.state='RETAINED' AND h.namespace LIKE 'commits/%' AND NOT EXISTS "
                                    + "(SELECT 1 FROM remote_commit c WHERE c.actor_id=h.actor_id AND c.seq=h.seq AND c.state IN ('INDEXED','INVALID')) "
                                    + "AND (h.previous_hash IS NULL OR EXISTS(SELECT 1 FROM remote_commit predecessor "
                                    + "WHERE predecessor.actor_id=h.actor_id AND predecessor.wire_hash=h.previous_hash AND predecessor.state='INDEXED')) "
                                    + "AND NOT EXISTS(SELECT 1 FROM peer_history_parent edge WHERE edge.root_id=h.id AND NOT EXISTS "
                                    + "(SELECT 1 FROM version parent JOIN remote_commit authored ON authored.actor_id=parent.actor_id AND authored.seq=parent.seq "
                                    + "WHERE parent.id=edge.version_id AND authored.state='INDEXED')) ORDER BY h.id LIMIT ?",
                            limit);
                    var rs = p.executeQuery()) {
                while (rs.next()) refs.add(ref(rs, 1));
            }
            return List.copyOf(refs);
        });
    }

    /** Streams authenticated leaf records inside the caller's indexing transaction. */
    public void visitRecords(Tx tx, RetainedStore.Ref root, java.util.function.Consumer<RecordCodec.Encoded> consumer)
            throws SQLException {
        try (var p = statement(
                        tx,
                        "SELECT o.namespace,o.name,o.wire_size,o.wire_hash,w.depth FROM peer_history_root h "
                                + "JOIN peer_history_work w ON w.root_id=h.id JOIN peer_history_object o ON o.root_id=h.id AND o.namespace=w.namespace AND o.name=w.name "
                                + "WHERE h.namespace=? AND h.name=? AND h.wire_hash=? AND h.state='RETAINED' AND w.kind='CHANGESET' AND w.done=TRUE ORDER BY w.id",
                        root.key().namespace(),
                        root.key().name(),
                        root.hash());
                var rs = p.executeQuery()) {
            while (rs.next()) {
                RetainedStore.Ref page = ref(rs, 1);
                byte[] payload = ws.sealer()
                        .open(
                                ObjectKind.CHANGESET,
                                page.key().namespace(),
                                page.key().name(),
                                store.readPresent(tx, page));
                DependencyPages.changeset(payload, rs.getInt(5), child -> {}, consumer);
            }
        }
    }

    /** Streams a file's persisted segment addresses; no whole-manifest collection is built. */
    public void visitSegments(
            Tx tx,
            RetainedStore.Ref root,
            io.fginc.syncr.model.VersionId version,
            java.util.function.Consumer<io.fginc.syncr.state.h2.ManifestRepository.Entry> consumer)
            throws SQLException {
        try (var p = statement(
                        tx,
                        "SELECT s.name,s.payload_offset,s.payload_length,o.wire_hash FROM peer_history_root h "
                                + "JOIN peer_history_segment s ON s.root_id=h.id JOIN peer_history_object o ON o.root_id=h.id AND o.namespace=s.namespace AND o.name=s.name "
                                + "WHERE h.namespace=? AND h.name=? AND h.wire_hash=? AND h.state='RETAINED' AND s.version_id=? ORDER BY s.ordinal",
                        root.key().namespace(),
                        root.key().name(),
                        root.hash(),
                        version.value());
                var rs = p.executeQuery()) {
            while (rs.next())
                consumer.accept(new io.fginc.syncr.state.h2.ManifestRepository.Entry(
                        rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getString(4)));
        }
    }

    /**
     * Fair, bounded scheduling persists the attempt order, including NOT_FOUND work.
     * Lost transfers restart an object using its original immutable reference.
     */
    public synchronized Step advance(Fetcher fetcher, int maxObjects) throws IOException {
        if (maxObjects < 1 || maxObjects > 128) throw new IllegalArgumentException("invalid receive budget");
        int downloaded = 0, retained = 0, invalid = 0, advanced = 0;
        for (int i = 0; i < maxObjects; i++) {
            Root root = nextRoot();
            if (root == null) break;
            try {
                if (ws.state().transaction(tx -> store.eligible(tx, root.ref()))) {
                    ws.state().transaction(tx -> {
                        update(tx, "UPDATE peer_history_root SET state='RETAINED' WHERE id=?", root.id());
                        return null;
                    });
                    continue;
                }
                Work work = nextWork(root);
                if (work != null) {
                    if (process(root, work, fetcher)) downloaded++;
                    advanced++;
                } else if (verifySegment(root)) {
                    advanced++;
                } else if (finish(root)) {
                    retained++;
                    advanced++;
                }
            } catch (FormatException e) {
                if (Indexer.needsUpdate(e)) {
                    ws.state().transaction(tx -> {
                        update(
                                tx,
                                "UPDATE peer_history_root SET detail=? WHERE id=?",
                                CommitLog.NEEDS_UPDATE,
                                root.id());
                        return null;
                    });
                    continue;
                }
                String detail = e.getMessage() == null ? "invalid encrypted history" : e.getMessage();
                String bounded = detail.substring(0, Math.min(256, detail.length()));
                ws.state().transaction(tx -> {
                    update(tx, "UPDATE peer_history_root SET state='INVALID',detail=? WHERE id=?", bounded, root.id());
                    propagateInvalid(tx);
                    return null;
                });
                invalid++;
            } catch (StorageException e) {
                if (e.kind() != FailureKind.NOT_FOUND) throw e;
            } catch (io.fginc.syncr.engine.peer.PeerException e) {
                if (e.code() == io.fginc.syncr.engine.peer.PeerException.Code.NOT_FOUND) continue;
                if (e.code() == io.fginc.syncr.engine.peer.PeerException.Code.RETRY_LATER
                        || e.code() == io.fginc.syncr.engine.peer.PeerException.Code.RESOURCE_LIMIT) break;
                throw e;
            }
        }
        return new Step(downloaded, retained, invalid, (int) Math.min(Integer.MAX_VALUE, pendingCommits()), advanced);
    }

    private Root nextRoot() {
        return ws.state().transaction(tx -> {
            Root root;
            try (var p = statement(
                            tx,
                            "SELECT id,namespace,name,wire_size,wire_hash,actor_id,seq,previous_hash FROM peer_history_root "
                                    + "WHERE state IN ('DISCOVERED','PENDING_DEPENDENCIES') AND namespace LIKE 'commits/%' ORDER BY attempt,id FETCH FIRST 1 ROW ONLY");
                    var rs = p.executeQuery()) {
                if (!rs.next()) return null;
                root = new Root(rs.getLong(1), ref(rs, 2), rs.getString(6), rs.getLong(7), rs.getString(8));
            }
            update(
                    tx,
                    "UPDATE peer_history_root SET state='PENDING_DEPENDENCIES',attempt=(SELECT COALESCE(MAX(attempt),0)+1 FROM peer_history_root) WHERE id=?",
                    root.id());
            try (var p = statement(
                            tx, "SELECT 1 FROM peer_history_object WHERE root_id=? FETCH FIRST 1 ROW ONLY", root.id());
                    var rs = p.executeQuery()) {
                if (!rs.next()) enqueue(tx, root.id(), root.ref(), "COMMIT", "", 0, 0, 0, false);
            }
            return root;
        });
    }

    private Work nextWork(Root root) {
        return ws.state().transaction(tx -> {
            try (var p = statement(
                            tx,
                            "SELECT w.id,o.namespace,o.name,o.wire_size,o.wire_hash,w.kind,w.owner_id,w.depth,w.remaining,w.entry_start "
                                    + "FROM peer_history_work w JOIN peer_history_object o ON w.root_id=o.root_id AND w.namespace=o.namespace AND w.name=o.name "
                                    + "WHERE w.root_id=? AND w.done=FALSE ORDER BY w.attempt,w.id FETCH FIRST 1 ROW ONLY",
                            root.id());
                    var rs = p.executeQuery()) {
                if (!rs.next()) return null;
                Work work = new Work(
                        rs.getLong(1),
                        ref(rs, 2),
                        rs.getString(6),
                        rs.getString(7),
                        rs.getInt(8),
                        rs.getInt(9),
                        rs.getInt(10));
                update(
                        tx,
                        "UPDATE peer_history_work SET attempt=(SELECT COALESCE(MAX(attempt),0)+1 FROM peer_history_work WHERE root_id=?) WHERE id=?",
                        root.id(),
                        work.id());
                return work;
            }
        });
    }

    private boolean process(Root root, Work work, Fetcher fetcher) throws IOException {
        if (work.ref().B() != ws.config().size().b()) throw new FormatException("peer object uses another wire size");
        Optional<RetainedStore.Ref> present = store.presence(work.ref().key());
        if (present.isPresent() && !present.get().equals(work.ref())) {
            throw new FormatException("peer history contradicts a known immutable object");
        }
        boolean download = present.isEmpty();
        byte[] bytes;
        Path staging = null;
        try {
            if (download) {
                staging =
                        Files.createTempFile(ws.state().directory().resolve("retained/staging"), "incoming-", ".part");
                final long[] written = {0};
                try (OutputStream file = Files.newOutputStream(staging);
                        OutputStream bounded = new OutputStream() {
                            @Override
                            public void write(int b) throws IOException {
                                write(new byte[] {(byte) b});
                            }

                            @Override
                            public void write(byte[] b, int off, int len) throws IOException {
                                if (len > work.ref().B() - written[0])
                                    throw new FormatException("peer sent excess object bytes");
                                file.write(b, off, len);
                                written[0] += len;
                            }
                        }) {
                    fetcher.fetch(work.ref(), bounded);
                }
                if (written[0] != work.ref().B()) throw new IOException("interrupted peer object transfer");
                bytes = Files.readAllBytes(staging);
                if (!Sha256.hex(Sha256.of(bytes)).equals(work.ref().hash()))
                    throw new FormatException("peer object hash mismatch");
            } else {
                bytes = store.readPresent(work.ref());
            }
            byte[] payload = open(work, bytes);
            // AEAD/context are checked before presence. Structural failures stay private and never become receipts.
            if (download)
                store.installExact(
                        work.ref().key(), work.ref().B(), work.ref().hash(), () -> new ByteArrayInputStream(bytes));
            ws.state().transaction(tx -> {
                switch (work.kind()) {
                    case "COMMIT" -> parseCommit(tx, root, payload);
                    case "CHANGESET" ->
                        DependencyPages.changeset(
                                payload,
                                work.depth(),
                                child -> unchecked(() -> enqueue(
                                        tx, root.id(), object(child), "CHANGESET", "", work.depth() + 1, 0, 0, true)),
                                record -> unchecked(() -> record(tx, root, record)));
                    case "MANIFEST" -> {
                        int[] ordinal = {work.start()};
                        var page = DependencyPages.manifest(
                                payload,
                                work.remaining(),
                                entry -> unchecked(() -> segment(tx, root.id(), work.owner(), ordinal[0]++, entry)));
                        if (page.next().isPresent())
                            enqueue(
                                    tx,
                                    root.id(),
                                    object(page.next().get()),
                                    "MANIFEST",
                                    work.owner(),
                                    0,
                                    work.remaining() - page.entries(),
                                    ordinal[0],
                                    true);
                    }
                    default -> {}
                }
                update(tx, "UPDATE peer_history_work SET done=TRUE WHERE id=?", work.id());
                return null;
            });
            return download;
        } finally {
            if (staging != null) Files.deleteIfExists(staging);
        }
    }

    private byte[] open(Work work, byte[] bytes) {
        if (!work.kind().equals("ANY"))
            return ws.sealer()
                    .open(
                            ObjectKind.valueOf(work.kind()),
                            work.ref().key().namespace(),
                            work.ref().key().name(),
                            bytes);
        FormatException first = null;
        for (ObjectKind kind : List.of(ObjectKind.DATA, ObjectKind.MANIFEST, ObjectKind.CHANGESET)) {
            try {
                return ws.sealer()
                        .open(
                                kind,
                                work.ref().key().namespace(),
                                work.ref().key().name(),
                                bytes);
            } catch (FormatException e) {
                if (first == null) first = e;
            }
        }
        throw first;
    }

    private void parseCommit(Tx tx, Root root, byte[] payload) throws SQLException {
        Commit commit = RepositoryReader.commit(payload);
        if (!commit.repoId().equals(ws.config().repoId())
                || !commit.actor().encoded().equals(root.actor())
                || commit.seq() != root.seq()
                || commit.epoch() < 1
                || commit.epoch() > ws.epoch())
            throw new FormatException("commit repository, author, sequence or epoch differs from context");
        if (ws.retirement(commit.actor())
                .filter(retired ->
                        retired.fences(commit.seq(), Sha256.fromHex(root.ref().hash())))
                .isPresent()) {
            throw new FormatException("commit is outside the retired author's accepted history");
        }
        update(
                tx,
                "UPDATE peer_history_root SET previous_hash=?,own_objects=?,detail=NULL WHERE id=?",
                commit.previousHash().map(Sha256::hex).orElse(null),
                commit.ownObjects(),
                root.id());
        enqueue(tx, root.id(), object(commit.changesetRoot()), "CHANGESET", "", 1, 0, 0, true);
        for (ObjectRef dep : commit.dependencies()) enqueue(tx, root.id(), object(dep), "ANY", "", 0, 0, 0, false);
    }

    private void record(Tx tx, Root root, RecordCodec.Encoded encoded) throws SQLException {
        var version = encoded.version();
        try {
            LocalPaths.validate(version.path().value());
        } catch (EngineException e) {
            throw new FormatException("unsafe repository path", e);
        }
        if (!version.dot().actor().value().equals(root.actor()) || version.dot().sequence() != root.seq()) {
            throw new FormatException("version dot differs from author commit");
        }
        try (var p = statement(
                        tx,
                        "SELECT 1 FROM peer_history_version WHERE version_id=?",
                        version.id().value());
                var rs = p.executeQuery()) {
            if (rs.next()) throw new FormatException("repeated version record in changeset");
        }
        java.nio.ByteBuffer vector =
                java.nio.ByteBuffer.allocate(version.vector().counters().size() * 24);
        version.vector()
                .counters()
                .forEach((actor, counter) ->
                        vector.put(Identifier.parse(actor.value()).bytes()).putLong(counter));
        update(
                tx,
                "INSERT INTO peer_history_version(root_id,version_id,path,vector_bytes) VALUES(?,?,?,?)",
                root.id(),
                version.id().value(),
                version.path().value(),
                vector.array());
        for (var parent : version.parents())
            update(
                    tx,
                    "MERGE INTO peer_history_parent(root_id,child_id,version_id) KEY(root_id,child_id,version_id) VALUES(?,?,?)",
                    root.id(),
                    version.id().value(),
                    parent.value());
        if (version.kind() != Kind.FILE) return;
        if (!encoded.contentKept()) throw new FormatException("a commit names a file without its content");
        update(
                tx,
                "INSERT INTO peer_history_file(root_id,version_id,file_length,digest,segment_count) VALUES(?,?,?,?,?)",
                root.id(),
                version.id().value(),
                encoded.fileLength(),
                Sha256.hex(encoded.digest()),
                encoded.segmentCount());
        int ordinal = 0;
        for (ManifestEntry entry : encoded.inline())
            segment(tx, root.id(), version.id().value(), ordinal++, entry);
        int remaining = encoded.segmentCount() - ordinal;
        if (encoded.continuation().isPresent()) {
            if (remaining <= 0) throw new FormatException("manifest exceeds declared segment count");
            enqueue(
                    tx,
                    root.id(),
                    object(encoded.continuation().get()),
                    "MANIFEST",
                    version.id().value(),
                    0,
                    remaining,
                    ordinal,
                    true);
        } else if (remaining != 0) throw new FormatException("manifest is missing declared segments");
    }

    private void segment(Tx tx, long root, String version, int ordinal, ManifestEntry entry) throws SQLException {
        RetainedStore.Ref ref = object(entry.object());
        enqueue(tx, root, ref, "DATA", "", 0, 0, 0, false);
        update(
                tx,
                "INSERT INTO peer_history_segment(root_id,version_id,ordinal,namespace,name,payload_offset,payload_length) VALUES(?,?,?,?,?,?,?)",
                root,
                version,
                ordinal,
                ref.key().namespace(),
                ref.key().name(),
                entry.offset(),
                entry.length());
    }

    private RetainedStore.Ref object(ObjectRef ref) {
        return new RetainedStore.Ref(
                new ObjectKey(ref.namespace(), ref.name().encoded()),
                ws.config().size().b(),
                Sha256.hex(ref.hash()));
    }

    private static void addObject(Tx tx, long root, RetainedStore.Ref ref) throws SQLException {
        try (var p = statement(
                        tx,
                        "SELECT wire_size,wire_hash FROM peer_history_object WHERE root_id=? AND namespace=? AND name=?",
                        root,
                        ref.key().namespace(),
                        ref.key().name());
                var rs = p.executeQuery()) {
            if (rs.next()) {
                if (rs.getInt(1) != ref.B() || !rs.getString(2).equals(ref.hash()))
                    throw new FormatException("dependency reuses an identity with different bytes");
                return;
            }
        }
        update(
                tx,
                "INSERT INTO peer_history_object(root_id,namespace,name,wire_size,wire_hash) VALUES(?,?,?,?,?)",
                root,
                ref.key().namespace(),
                ref.key().name(),
                ref.B(),
                ref.hash());
    }

    private static void enqueue(
            Tx tx,
            long root,
            RetainedStore.Ref ref,
            String kind,
            String owner,
            int depth,
            int remaining,
            int start,
            boolean unique)
            throws SQLException {
        addObject(tx, root, ref);
        try (var p = statement(
                        tx,
                        "SELECT 1 FROM peer_history_work WHERE root_id=? AND namespace=? AND name=? AND kind=? AND owner_id=?",
                        root,
                        ref.key().namespace(),
                        ref.key().name(),
                        kind,
                        owner);
                var rs = p.executeQuery()) {
            if (rs.next()) {
                if (unique) throw new FormatException("repeated or cyclic metadata page");
                return;
            }
        }
        update(
                tx,
                "INSERT INTO peer_history_work(root_id,namespace,name,kind,owner_id,depth,remaining,entry_start) VALUES(?,?,?,?,?,?,?,?)",
                root,
                ref.key().namespace(),
                ref.key().name(),
                kind,
                owner,
                depth,
                remaining,
                start);
    }

    /** SHA-256 state and segment cursor commit atomically; a crash retries one segment, not a whole file. */
    private boolean verifySegment(Root root) {
        return ws.state().transaction(tx -> {
            String version, expected;
            int total, checked;
            long length, bytes;
            byte[] saved;
            try (var p = statement(
                            tx,
                            "SELECT version_id,file_length,digest,segment_count,checked_entries,checked_bytes,digest_state FROM peer_history_file "
                                    + "WHERE root_id=? AND complete=FALSE ORDER BY version_id FETCH FIRST 1 ROW ONLY",
                            root.id());
                    var rs = p.executeQuery()) {
                if (!rs.next()) return false;
                version = rs.getString(1);
                length = rs.getLong(2);
                expected = rs.getString(3);
                total = rs.getInt(4);
                checked = rs.getInt(5);
                bytes = rs.getLong(6);
                saved = rs.getBytes(7);
            }
            SHA256Digest digest = saved == null ? new SHA256Digest() : new SHA256Digest(saved);
            if (checked < total) {
                try (var p = statement(
                                tx,
                                "SELECT o.namespace,o.name,o.wire_size,o.wire_hash,s.payload_offset,s.payload_length "
                                        + "FROM peer_history_segment s JOIN peer_history_object o ON o.root_id=s.root_id AND o.namespace=s.namespace AND o.name=s.name "
                                        + "WHERE s.root_id=? AND s.version_id=? AND s.ordinal=?",
                                root.id(),
                                version,
                                checked);
                        var rs = p.executeQuery()) {
                    if (!rs.next()) throw new FormatException("manifest has fewer entries than declared");
                    RetainedStore.Ref ref = ref(rs, 1);
                    int offset = rs.getInt(5), count = rs.getInt(6);
                    byte[] data = ws.sealer()
                            .open(
                                    ObjectKind.DATA,
                                    ref.key().namespace(),
                                    ref.key().name(),
                                    store.readPresent(tx, ref));
                    if ((long) offset + count > data.length || bytes > length - count)
                        throw new FormatException("manifest segment exceeds object or file bounds");
                    digest.update(data, offset, count);
                    bytes += count;
                    checked++;
                }
            }
            boolean complete = checked == total;
            byte[] encodedState = digest.getEncodedState();
            if (complete) {
                byte[] actual = new byte[Sha256.LENGTH];
                digest.doFinal(actual, 0);
                if (bytes != length || !Sha256.hex(actual).equals(expected))
                    throw new FormatException("file content digest differs from authenticated manifest");
            }
            update(
                    tx,
                    "UPDATE peer_history_file SET checked_entries=?,checked_bytes=?,digest_state=?,complete=? WHERE root_id=? AND version_id=?",
                    checked,
                    bytes,
                    encodedState,
                    complete,
                    root.id(),
                    version);
            return true;
        });
    }

    /** Retained ancestors certify their own closures recursively; coverage alone never substitutes for bytes. */
    private boolean finish(Root root) {
        boolean finished = ws.state().transaction(tx -> {
            requireOwnObjects(tx, root);
            String previous;
            try (var p = statement(tx, "SELECT previous_hash FROM peer_history_root WHERE id=?", root.id());
                    var rs = p.executeQuery()) {
                rs.next();
                previous = rs.getString(1);
            }
            try (var p = statement(
                            tx,
                            "SELECT 1 FROM peer_history_root WHERE actor_id=? AND seq<>? AND state='RETAINED' AND previous_hash IS NOT DISTINCT FROM ? FETCH FIRST 1 ROW ONLY",
                            root.actor(),
                            root.seq(),
                            previous);
                    var rs = p.executeQuery()) {
                if (rs.next()) throw new FormatException("author chain fork shares a predecessor");
            }
            try (var p = statement(
                            tx,
                            "SELECT 1 FROM remote_commit WHERE actor_id=? AND seq<>? AND state='INDEXED' AND detail=? FETCH FIRST 1 ROW ONLY",
                            root.actor(),
                            root.seq(),
                            Indexer.chainDetail(Optional.ofNullable(previous)));
                    var rs = p.executeQuery()) {
                if (rs.next()) throw new FormatException("author chain fork shares a predecessor");
            }
            if (previous != null) {
                RetainedStore.Ref parent = null;
                try (var p = statement(
                                tx,
                                "SELECT o.namespace,o.name,o.wire_size,o.wire_hash FROM retained_root r JOIN retained_object o ON r.namespace=o.namespace AND r.name=o.name "
                                        + "WHERE o.namespace LIKE ? AND o.wire_hash=? FETCH FIRST 1 ROW ONLY",
                                "commits/" + root.actor() + "/%",
                                previous);
                        var rs = p.executeQuery()) {
                    if (rs.next()) parent = ref(rs, 1);
                }
                if (parent == null) {
                    try (var p = statement(
                                    tx,
                                    "SELECT seq,state FROM peer_history_root WHERE actor_id=? AND wire_hash=? AND namespace LIKE 'commits/%' FETCH FIRST 1 ROW ONLY",
                                    root.actor(),
                                    previous);
                            var rs = p.executeQuery()) {
                        if (rs.next()
                                && (rs.getLong(1) >= root.seq()
                                        || rs.getString(2).equals("INVALID")))
                            throw new FormatException("invalid author predecessor");
                    }
                    return false;
                }
                if (!store.eligible(tx, parent)) throw new FormatException("author predecessor was rejected");
                if (Long.parseLong(parent.key().name()) >= root.seq())
                    throw new FormatException("author predecessor sequence is not earlier");
                addObject(tx, root.id(), parent);
            }
            // Cursor over SQL rows: no collection of ancestry or entire history is allocated.
            try (var p = statement(
                            tx,
                            "SELECT child_id,version_id FROM peer_history_parent WHERE root_id=? ORDER BY version_id",
                            root.id());
                    var rs = p.executeQuery()) {
                while (rs.next()) {
                    String childId = rs.getString(1), parentId = rs.getString(2);
                    validateParent(tx, root.id(), childId, parentId);
                    RetainedStore.Ref parent = parentRoot(tx, parentId);
                    if (parent == null) return false;
                    if (parent.key().equals(root.ref().key()))
                        throw new FormatException("path parent refers to the same commit");
                    addObject(tx, root.id(), parent);
                }
            }
            RetainedStore.Ref bootstrap = store.presence(tx, Workspace.bootstrapKey(ws.epoch()))
                    .orElseThrow(() -> new EngineException("current retained bootstrap is missing"));
            store.readPresent(tx, bootstrap);
            addObject(tx, root.id(), bootstrap);
            for (int epoch = 2; epoch <= ws.epoch(); epoch++) {
                RetainedStore.Ref member = store.presence(tx, new ObjectKey("membership", MembershipRecord.name(epoch)))
                        .orElseThrow(() -> new EngineException("backward membership control is missing"));
                byte[] membership = store.readPresent(tx, member);
                ws.reader().readMembership((ns, name) -> membership, epoch);
                addObject(tx, root.id(), member);
            }
            store.advertiseHistory(tx, root.ref(), root.id());
            update(tx, "UPDATE peer_history_root SET state='RETAINED',detail=NULL WHERE id=?", root.id());
            return true;
        });
        if (finished) store.acknowledge();
        return finished;
    }

    /** Before the commit is offered to anyone: when it states that it owns its objects, every one of them says so. */
    private void requireOwnObjects(Tx tx, Root root) throws SQLException {
        Identifier author = Identifier.parse(root.actor());
        try (var p = statement(
                        tx,
                        "SELECT o.name FROM peer_history_object o JOIN peer_history_root h ON h.id=o.root_id "
                                + "WHERE h.id=? AND h.own_objects=TRUE AND o.namespace LIKE 'objects/%'",
                        root.id());
                var rs = p.executeQuery()) {
            while (rs.next()) ws.reader().requireOwn(author, Identifier.parse(rs.getString(1)), "the commit");
        }
    }

    private record Causal(String path, io.fginc.syncr.model.VersionVector vector, long root) {}

    private Causal causal(Tx tx, String version) throws SQLException {
        try (var p = statement(
                        tx,
                        "SELECT root_id,path,vector_bytes FROM peer_history_version WHERE version_id=? FETCH FIRST 1 ROW ONLY",
                        version);
                var rs = p.executeQuery()) {
            if (rs.next()) {
                java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(rs.getBytes(3));
                java.util.Map<io.fginc.syncr.model.ActorId, Long> vector = new java.util.TreeMap<>();
                while (in.hasRemaining()) {
                    byte[] actor = new byte[16];
                    in.get(actor);
                    vector.put(new io.fginc.syncr.model.ActorId(new Identifier(actor).encoded()), in.getLong());
                }
                return new Causal(rs.getString(2), io.fginc.syncr.model.VersionVector.of(vector), rs.getLong(1));
            }
        }
        var local = tx.versions().load(new io.fginc.syncr.model.VersionId(version));
        return local.map(v -> new Causal(v.path().value(), v.vector(), -1)).orElse(null);
    }

    private void validateParent(Tx tx, long root, String childId, String parentId) throws SQLException {
        Causal child = causal(tx, childId), parent = causal(tx, parentId);
        if (parent == null) return;
        if (parent.root() == root
                || !parent.path().equals(child.path())
                || !parent.vector().isBefore(child.vector())) {
            throw new FormatException("path parent is cyclic, from another path or not causally before its child");
        }
    }

    private RetainedStore.Ref parentRoot(Tx tx, String version) throws SQLException {
        try (var p = statement(
                        tx,
                        "SELECT 1 FROM peer_history_version v JOIN peer_history_root h ON v.root_id=h.id "
                                + "WHERE v.version_id=? AND h.state='INVALID' FETCH FIRST 1 ROW ONLY",
                        version);
                var rs = p.executeQuery()) {
            if (rs.next()) throw new FormatException("path parent belongs to rejected history");
        }
        try (var p = statement(
                        tx,
                        "SELECT o.namespace,o.name,o.wire_size,o.wire_hash FROM peer_history_version v "
                                + "JOIN peer_history_root h ON v.root_id=h.id JOIN retained_root r ON r.namespace=h.namespace AND r.name=h.name "
                                + "JOIN retained_object o ON o.namespace=r.namespace AND o.name=r.name WHERE v.version_id=? FETCH FIRST 1 ROW ONLY",
                        version);
                var rs = p.executeQuery()) {
            if (rs.next()) {
                RetainedStore.Ref parent = ref(rs, 1);
                if (!store.eligible(tx, parent)) throw new FormatException("path parent belongs to rejected history");
                return parent;
            }
        }
        try (var p = statement(tx, "SELECT actor_id,seq FROM version WHERE id=?", version);
                var rs = p.executeQuery()) {
            if (!rs.next()) return null;
            ObjectKey key = new ObjectKey(
                    ObjectSealer.commitNamespace(Identifier.parse(rs.getString(1)), rs.getLong(2)),
                    ObjectSealer.commitName(rs.getLong(2)));
            Optional<RetainedStore.Ref> ref = store.presence(tx, key);
            return ref.isPresent() && store.eligible(tx, ref.get()) ? ref.get() : null;
        }
    }

    private static RetainedStore.Ref ref(ResultSet rs, int start) throws SQLException {
        return new RetainedStore.Ref(
                new ObjectKey(rs.getString(start), rs.getString(start + 1)),
                rs.getInt(start + 2),
                rs.getString(start + 3));
    }

    private static PreparedStatement statement(Tx tx, String sql, Object... args) throws SQLException {
        PreparedStatement p = tx.connection().prepareStatement(sql);
        for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
        return p;
    }

    private static void update(Tx tx, String sql, Object... args) throws SQLException {
        try (var p = statement(tx, sql, args)) {
            p.executeUpdate();
        }
    }

    @FunctionalInterface
    private interface SqlAction {
        void run() throws SQLException;
    }

    private static void unchecked(SqlAction action) {
        try {
            action.run();
        } catch (SQLException e) {
            throw new EngineException("cannot persist incoming dependency work", e);
        }
    }
}
