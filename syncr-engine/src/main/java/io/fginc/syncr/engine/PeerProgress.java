package io.fginc.syncr.engine;

import io.fginc.syncr.filesystem.IgnoreRules;
import io.fginc.syncr.filesystem.ScanResult;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.Projection;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.state.h2.StateStore;
import io.fginc.syncr.state.h2.Tx;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Durable discovery, peer-reported receipts, and the local application observation. */
public final class PeerProgress {
    private static final Set<String> STATES =
            Set.of("UNKNOWN", "DISCOVERED", "PENDING_DEPENDENCIES", "RETAINED", "INDEXED", "INVALID");
    private static final Set<String> ERRORS = Set.of(
            "NOT_AUTHORIZED",
            "KEY_UPDATE_REQUIRED",
            "EPOCH_FORK",
            "ROOT_REVIEW_REQUIRED",
            "UNSUPPORTED_VERSION",
            "INVALID_OBJECT",
            "NOT_FOUND",
            "RESOURCE_LIMIT",
            "DISK_FULL",
            "RETRY_LATER");

    public record Cursor(long after, Long through) {}

    /** Compact durable counters used by daemon/CLI status; no counter is inferred from liveness. */
    public record Summary(
            long locallyRecorded,
            long peerRetained,
            long peerIndexed,
            long applicationPending,
            long applicationApplied,
            long pending,
            long invalid,
            long pendingPaths) {}

    public record Application(String projectionToken, String state, long pendingPaths) {
        public Application {
            hex(projectionToken, 64, "projection token");
            if (!("APPLICATION_PENDING".equals(state) || "APPLIED".equals(state))
                    || pendingPaths < 0
                    || ("APPLIED".equals(state) && pendingPaths != 0)) {
                throw new IllegalArgumentException("invalid application observation");
            }
        }
    }

    /** The application token is opaque remote evidence, never a local projection identifier. */
    public record Receipt(
            RetainedStore.Ref ref,
            String state,
            boolean retained,
            boolean indexed,
            Application application,
            String error) {
        public Receipt {
            Objects.requireNonNull(ref);
            if (!ref.key().namespace().startsWith("commits/") || !STATES.contains(state)) {
                throw new IllegalArgumentException("receipt requires an exact COMMIT reference and state");
            }
            if (error != null && !ERRORS.contains(error)) {
                throw new IllegalArgumentException("unknown receipt error");
            }
            boolean incomplete =
                    Set.of("UNKNOWN", "DISCOVERED", "PENDING_DEPENDENCIES").contains(state);
            if ((incomplete && (retained || indexed || application != null))
                    || ("RETAINED".equals(state) && (!retained || indexed || application != null))
                    || ("INDEXED".equals(state) && !indexed)
                    || ("INVALID".equals(state) && (indexed || application != null || error == null))
                    || (application != null && !indexed)) {
                throw new IllegalArgumentException("inconsistent receipt state");
            }
        }
    }

    private final Workspace ws;

    public PeerProgress(Workspace ws) {
        this.ws = Objects.requireNonNull(ws);
        if (ws.retainedStore().isEmpty()) {
            throw new IllegalArgumentException("peer progress requires a retained workspace");
        }
    }

    public Cursor cursor(String device, String generation) {
        context(device, generation);
        return ws.state().transaction(tx -> cursor(tx, device, generation));
    }

    private static Cursor cursor(Tx tx, String device, String generation) throws SQLException {
        try (var p = tx.connection()
                .prepareStatement(
                        "SELECT after_offset,through_offset FROM peer_cursor WHERE device_id=? AND store_generation=?")) {
            p.setString(1, device);
            p.setString(2, generation);
            try (var rs = p.executeQuery()) {
                if (!rs.next()) return new Cursor(0, null);
                long after = rs.getLong(1);
                long through = rs.getLong(2);
                return new Cursor(after, rs.wasNull() ? null : through);
            }
        }
    }

    /** The page and every discovered root cross the durable boundary together. */
    public void discover(String device, String generation, RetainedStore.Page page) {
        context(device, generation);
        if (!page.generation().hex().equals(generation) || page.entries().size() > 128) {
            throw new IllegalArgumentException("inventory generation or size differs from the session");
        }
        ws.state().transaction(tx -> {
            Cursor cursor = cursor(tx, device, generation);
            if (page.through() < cursor.after()
                    || (cursor.through() != null && cursor.through() != page.through())
                    || page.next() < cursor.after()
                    || page.next() > page.through()) {
                throw new IllegalArgumentException("invalid inventory snapshot cursor");
            }
            long previous = cursor.after();
            Set<RetainedStore.Ref> unique = new HashSet<>();
            for (RetainedStore.Entry entry : page.entries()) {
                if (entry.offset() <= previous || entry.offset() > page.through() || !unique.add(entry.root())) {
                    throw new IllegalArgumentException("unordered or duplicate inventory entry");
                }
                previous = entry.offset();
            }
            if ((page.done() && page.next() != page.through())
                    || (!page.done() && (page.entries().isEmpty() || page.next() != previous))) {
                throw new IllegalArgumentException("inventory continuation does not match its entries");
            }
            PeerHistory.discover(
                    tx, page.entries().stream().map(RetainedStore.Entry::root).toList());
            saveCursor(tx, device, generation, page.next(), page.done() ? null : page.through());
            return null;
        });
    }

    /** Invalid cursor recovery keeps all previously discovered roots and historical receipts. */
    public void reset(String device, String generation) {
        context(device, generation);
        ws.state().transaction(tx -> {
            saveCursor(tx, device, generation, 0, null);
            return null;
        });
    }

    private static void saveCursor(Tx tx, String device, String generation, long after, Long through)
            throws SQLException {
        try (var p = tx.connection()
                .prepareStatement("MERGE INTO peer_cursor(device_id,store_generation,after_offset,through_offset) "
                        + "KEY(device_id,store_generation) VALUES(?,?,?,?)")) {
            p.setString(1, device);
            p.setString(2, generation);
            p.setLong(3, after);
            p.setObject(4, through);
            p.executeUpdate();
        }
    }

    /** Call only after matching the complete STATUS response to its active request/session. */
    public void receipts(String device, String generation, int epoch, List<Receipt> receipts) {
        saveReceipts(device, generation, epoch, receipts, null);
    }

    /** Saves this complete response and advances the fair outbound polling cursor atomically. */
    public void receipts(String device, String generation, int epoch, List<Receipt> receipts, long nextStatusOffset) {
        if (nextStatusOffset < 0) throw new IllegalArgumentException("negative STATUS offset");
        saveReceipts(device, generation, epoch, receipts, nextStatusOffset);
    }

    public long statusCursor(String device, String generation, int epoch) {
        receiptContext(device, generation, epoch);
        return ws.state().transaction(tx -> {
            try (var p = tx.connection()
                    .prepareStatement(
                            "SELECT after_offset FROM peer_status_cursor WHERE device_id=? AND store_generation=? AND trust_epoch=?")) {
                p.setString(1, device);
                p.setString(2, generation);
                p.setInt(3, epoch);
                try (var rs = p.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            }
        });
    }

    private void saveReceipts(
            String device, String generation, int epoch, List<Receipt> receipts, Long nextStatusOffset) {
        receiptContext(device, generation, epoch);
        if ((receipts.isEmpty() && nextStatusOffset == null)
                || receipts.size() > 128
                || receipts.stream().map(Receipt::ref).distinct().count() != receipts.size()) {
            throw new IllegalArgumentException("receipt batch must contain 1..128 unique exact roots");
        }
        ws.state().transaction(tx -> {
            try (var p = tx.connection()
                    .prepareStatement(
                            "MERGE INTO peer_receipt(repo_id,device_id,store_generation,trust_epoch,namespace,name,wire_size,"
                                    + "wire_hash,receipt_state,retained,indexed,projection_token,application_state,pending_paths,error_code) "
                                    + "KEY(repo_id,device_id,store_generation,trust_epoch,namespace,name,wire_size,wire_hash) "
                                    + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                for (Receipt receipt : receipts) {
                    bindKey(p, device, generation, epoch, receipt.ref());
                    p.setString(9, receipt.state());
                    p.setBoolean(10, receipt.retained());
                    p.setBoolean(11, receipt.indexed());
                    Application app = receipt.application();
                    p.setString(12, app == null ? null : app.projectionToken());
                    p.setString(13, app == null ? null : app.state());
                    p.setObject(14, app == null ? null : app.pendingPaths());
                    p.setString(15, receipt.error());
                    p.executeUpdate();
                }
            }
            if (nextStatusOffset != null) {
                try (var p = tx.connection()
                        .prepareStatement(
                                "MERGE INTO peer_status_cursor(device_id,store_generation,trust_epoch,after_offset) "
                                        + "KEY(device_id,store_generation,trust_epoch) VALUES(?,?,?,?)")) {
                    p.setString(1, device);
                    p.setString(2, generation);
                    p.setInt(3, epoch);
                    p.setLong(4, nextStatusOffset);
                    p.executeUpdate();
                }
            }
            return null;
        });
    }

    public Optional<Receipt> receipt(String device, String generation, int epoch, RetainedStore.Ref ref) {
        receiptContext(device, generation, epoch);
        return ws.state().transaction(tx -> {
            try (var p = tx.connection()
                    .prepareStatement(
                            "SELECT receipt_state,retained,indexed,projection_token,application_state,pending_paths,error_code "
                                    + "FROM peer_receipt WHERE repo_id=? AND device_id=? AND store_generation=? AND trust_epoch=? "
                                    + "AND namespace=? AND name=? AND wire_size=? AND wire_hash=?")) {
                bindKey(p, device, generation, epoch, ref);
                try (var rs = p.executeQuery()) {
                    if (!rs.next()) return Optional.empty();
                    Application app = rs.getString(4) == null
                            ? null
                            : new Application(rs.getString(4), rs.getString(5), rs.getLong(6));
                    return Optional.of(new Receipt(
                            ref, rs.getString(1), rs.getBoolean(2), rs.getBoolean(3), app, rs.getString(7)));
                }
            }
        });
    }

    /** Reads the durable local-vs-peer/application dimensions for one authenticated peer generation. */
    public Summary summary(String device, String generation, int epoch) {
        receiptContext(device, generation, epoch);
        return ws.state().transaction(tx -> {
            int waiting = RetainedMirror.applies(ws) ? RetainedMirror.pending(tx) : 0;
            try (var p = tx.connection()
                    .prepareStatement(
                            "SELECT "
                                    + "(SELECT COUNT(*) FROM retained_root WHERE namespace LIKE 'commits/%'),"
                                    + "COALESCE(SUM(CASE WHEN retained THEN 1 ELSE 0 END),0),"
                                    + "COALESCE(SUM(CASE WHEN indexed THEN 1 ELSE 0 END),0),"
                                    + "COALESCE(SUM(CASE WHEN application_state='APPLICATION_PENDING' THEN 1 ELSE 0 END),0),"
                                    + "COALESCE(SUM(CASE WHEN application_state='APPLIED' THEN 1 ELSE 0 END),0),"
                                    + "COALESCE(SUM(CASE WHEN receipt_state IN ('DISCOVERED','PENDING_DEPENDENCIES','RETAINED') THEN 1 ELSE 0 END),0),"
                                    + "COALESCE(SUM(CASE WHEN receipt_state='INVALID' THEN 1 ELSE 0 END),0),"
                                    + "COALESCE(SUM(pending_paths),0) "
                                    + "FROM peer_receipt WHERE repo_id=? AND device_id=? AND store_generation=? AND trust_epoch=?")) {
                p.setString(1, ws.config().repoId().hex());
                p.setString(2, device);
                p.setString(3, generation);
                p.setInt(4, epoch);
                try (var rs = p.executeQuery()) {
                    rs.next();
                    return new Summary(
                            rs.getLong(1) + waiting,
                            rs.getLong(2),
                            rs.getLong(3),
                            rs.getLong(4),
                            rs.getLong(5),
                            rs.getLong(6) + waiting,
                            rs.getLong(7),
                            rs.getLong(8));
                }
            }
        });
    }

    /** Reads local retained history without requiring a live peer generation. */
    public Summary localSummary() {
        return ws.state().transaction(tx -> {
            int waiting = RetainedMirror.applies(ws) ? RetainedMirror.pending(tx) : 0;
            try (var p = tx.connection()
                            .prepareStatement("SELECT COUNT(*) FROM retained_root WHERE namespace LIKE 'commits/%'");
                    var rs = p.executeQuery()) {
                rs.next();
                return new Summary(rs.getLong(1) + waiting, 0, 0, 0, 0, waiting, 0, 0);
            }
        });
    }

    private void bindKey(
            java.sql.PreparedStatement p, String device, String generation, int epoch, RetainedStore.Ref ref)
            throws SQLException {
        p.setString(1, ws.config().repoId().hex());
        p.setString(2, device);
        p.setString(3, generation);
        p.setInt(4, epoch);
        p.setString(5, ref.key().namespace());
        p.setString(6, ref.key().name());
        p.setInt(7, ref.B());
        p.setString(8, ref.hash());
    }

    /** New processes must recover journals and inspect files before reporting APPLIED. */
    public void recover() {
        invalidate(ws);
    }

    public void requireBaseline() {
        requireBaseline(ws.state());
    }

    public static void requireBaseline(StateStore state) {
        state.transaction(tx -> {
            invalidate(tx);
            try (var p = tx.connection()
                    .prepareStatement("UPDATE peer_projection SET baseline_ready=FALSE WHERE singleton=1")) {
                p.executeUpdate();
            }
            return null;
        });
    }

    public boolean baselineReady() {
        return ws.state().transaction(tx -> {
            try (var p = tx.connection()
                            .prepareStatement("SELECT baseline_ready FROM peer_projection WHERE singleton=1");
                    var rs = p.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        });
    }

    /** The replicator calls this only after the join snapshot has validated and indexed. */
    public void acceptBaseline() {
        ws.state().transaction(tx -> {
            try (var p = tx.connection()
                    .prepareStatement("UPDATE peer_projection SET baseline_ready=TRUE WHERE singleton=1")) {
                p.executeUpdate();
            }
            return null;
        });
    }

    public static void invalidate(Workspace ws) {
        if (ws.retainedStore().isPresent()) {
            ws.state().transaction(tx -> {
                invalidate(tx);
                return null;
            });
        }
    }

    /** Use within the transaction that changes a selected head, plan, or filesystem observation. */
    public static void invalidate(Tx tx) throws SQLException {
        try (var p = tx.connection()
                .prepareStatement("UPDATE peer_projection SET revision=revision+1,repaired=FALSE "
                        + "WHERE singleton=1 AND revision<9223372036854775807")) {
            if (p.executeUpdate() != 1) {
                throw new EngineException(
                        "projection revision exhausted; rebuild the retained generation with a fresh actor");
            }
        }
    }

    public Application application() {
        return ws.state().transaction(tx -> {
            try (var p = tx.connection()
                            .prepareStatement(
                                    "SELECT revision,repaired,pending_paths FROM peer_projection WHERE singleton=1");
                    var rs = p.executeQuery()) {
                rs.next();
                return new Application(
                        token(rs.getLong(1)), rs.getBoolean(2) ? "APPLIED" : "APPLICATION_PENDING", rs.getLong(3));
            }
        });
    }

    private String token(long revision) {
        byte[] domain = "syncr/p2p/v1/projection".getBytes(StandardCharsets.US_ASCII);
        return Sha256.hex(Sha256.of(ByteBuffer.allocate(domain.length + 16 + Long.BYTES)
                .put(domain)
                .put(ws.retainedStore().orElseThrow().generation().bytes())
                .putLong(revision)
                .array()));
    }

    /** Saves observed changes and invalidates application before capture can reserve a sequence. */
    public void observe(ScanResult scan) {
        ws.state().transaction(tx -> {
            observe(tx, scan);
            return null;
        });
    }

    private static long revision(Tx tx) throws SQLException {
        try (var p = tx.connection().prepareStatement("SELECT revision FROM peer_projection WHERE singleton=1");
                var rs = p.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static long observe(Tx tx, ScanResult scan) throws SQLException {
        // A distinct scan marker also detects deletion after repeated unchanged scans.
        long marker;
        try (var update = tx.connection()
                        .prepareStatement(
                                "UPDATE peer_projection SET scan_generation=scan_generation+1 WHERE singleton=1 AND scan_generation<9223372036854775807");
                var select = tx.connection()
                        .prepareStatement("SELECT scan_generation FROM peer_projection WHERE singleton=1")) {
            if (update.executeUpdate() != 1) throw new EngineException("peer scan generation exhausted");
            try (var rs = select.executeQuery()) {
                rs.next();
                marker = rs.getLong(1);
            }
        }
        boolean changed = !scan.complete() || !scan.problems().isEmpty();
        try (var get = tx.connection().prepareStatement("SELECT signature FROM peer_observation WHERE path=?");
                var put = tx.connection()
                        .prepareStatement(
                                "MERGE INTO peer_observation(path,signature,seen_revision) KEY(path) VALUES(?,?,?)")) {
            for (ScanResult.Entry entry : scan.entries()) {
                String signature = entry.kind() == Kind.DIRECTORY
                        ? "DIRECTORY"
                        : entry.metadataKey() + ":" + entry.fingerprint().orElse("");
                get.setString(1, entry.path().value());
                try (var rs = get.executeQuery()) {
                    changed |= !rs.next() || !signature.equals(rs.getString(1));
                }
                put.setString(1, entry.path().value());
                put.setString(2, signature);
                put.setLong(3, marker);
                put.executeUpdate();
            }
        }
        if (scan.complete()) {
            try (var p = tx.connection().prepareStatement("DELETE FROM peer_observation WHERE seen_revision<>?")) {
                p.setLong(1, marker);
                changed |= p.executeUpdate() != 0;
            }
        }
        if (changed) invalidate(tx);
        return revision(tx);
    }

    /**
     * Journal recovery alone does not prove the filesystem still matches. A repair
     * scan checks the selected paths, conflict copies and durable materializations.
     * A concurrent indexed/observed change prevents this scan from marking APPLIED.
     */
    public void reconcile() throws IOException {
        long before = ws.state().transaction(PeerProgress::revision);
        var index = ws.state().reader().projection();
        Map<RepositoryPath, Version> presented = Indexer.presented(index.histories());
        IgnoreRules ignore = ws.ignoreRules();
        ScanResult scan =
                LocalNames.load(ws).translate(Scanner.fresh(ws.root(), ignore).scan(), ignore, presented);
        long observed = ws.state().transaction(tx -> {
            if (revision(tx) != before) return -1L;
            return observe(tx, scan);
        });
        if (observed < 0) return;
        var inventory = scan.inventory();
        var actual = inventory.seen();
        Set<RepositoryPath> pending = new HashSet<>();
        Set<RepositoryPath> expected = new HashSet<>();
        for (var item : index.histories().entrySet()) {
            RepositoryPath path = item.getKey();
            Version head = presented.get(path);
            expected.add(path);
            var observation = inventory.observe(path, Applier.trackedKind(path, head, index));
            if (observation == ScanResult.Observation.EXCLUDED) {
                // Kept as it is here on purpose: nothing awaits application, and earlier copies are still syncr's.
                index.conflicts().getOrDefault(path, List.of()).stream()
                        .filter(row -> row.artifactPath() != null)
                        .forEach(row -> expected.add(new RepositoryPath(row.artifactPath())));
                continue;
            }
            var materialized = Optional.ofNullable(index.materialized().get(path));
            if (head == null) {
                // No replacement is needed for a tombstone first learned by an already-empty joiner.
                // Applier also deliberately keeps an earlier applied tombstone when absence still wins.
                boolean appliedAbsence = materialized.isEmpty()
                        || materialized.get().appliedVersion() == null
                        || item.getValue()
                                .version(materialized.get().appliedVersion())
                                .map(version -> version.kind() == Kind.TOMBSTONE)
                                .orElse(false);
                if (observation != ScanResult.Observation.ABSENT || !appliedAbsence) pending.add(path);
            } else if (!matches(actual.get(path), head)
                    || materialized.isEmpty()
                    || !head.id().equals(materialized.get().appliedVersion())) {
                pending.add(path);
            }
            for (var conflict : Projection.of(item.getValue().heads()).conflicts()) {
                Version version = conflict.representative();
                if (version.kind() == Kind.TOMBSTONE) continue;
                var row = index.conflicts().getOrDefault(path, List.of()).stream()
                        .filter(r -> r.version().equals(version.id()))
                        .findFirst();
                if (row.isEmpty() || row.get().artifactPath() == null) {
                    pending.add(path);
                } else {
                    RepositoryPath artifact = new RepositoryPath(row.get().artifactPath());
                    expected.add(artifact);
                    if (!matches(actual.get(artifact), version)) pending.add(path);
                }
            }
        }
        for (RepositoryPath path : actual.keySet()) {
            if (!expected.contains(path)) pending.add(path);
        }
        ws.state().transaction(tx -> {
            if (revision(tx) != observed) return null;
            for (var entry : tx.journal().unfinished()) pending.add(entry.path());
            long count = pending.size();
            boolean repaired = scan.complete() && scan.problems().isEmpty() && count == 0;
            // A rule can change with nothing moving on disk: a token once reported APPLIED never turns pending.
            if (!repaired && repaired(tx)) invalidate(tx);
            try (var p = tx.connection()
                    .prepareStatement("UPDATE peer_projection SET repaired=?,pending_paths=? WHERE singleton=1")) {
                p.setBoolean(1, repaired);
                p.setLong(2, count);
                p.executeUpdate();
            }
            return null;
        });
    }

    private static boolean repaired(Tx tx) throws SQLException {
        try (var p = tx.connection().prepareStatement("SELECT repaired FROM peer_projection WHERE singleton=1");
                var rs = p.executeQuery()) {
            rs.next();
            return rs.getBoolean(1);
        }
    }

    private static boolean matches(ScanResult.Entry actual, Version version) {
        if (actual == null || actual.kind() != version.kind()) return false;
        if (version.kind() != Kind.FILE) return true;
        return actual.size() == version.content().length()
                && actual.fingerprint().orElse("").equals(version.content().digest())
                && Long.toString(actual.mtimeMillis())
                        .equals(version.attributes()
                                .entries()
                                .getOrDefault("mtime", Long.toString(actual.mtimeMillis())))
                && Boolean.toString(actual.executable())
                        .equals(version.attributes()
                                .entries()
                                .getOrDefault("executable", Boolean.toString(actual.executable())));
    }

    private static void context(String device, String generation) {
        hex(device, 64, "peer device");
        hex(generation, 32, "peer store generation");
    }

    private static void receiptContext(String device, String generation, int epoch) {
        context(device, generation);
        if (epoch < 1 || epoch > 1024) throw new IllegalArgumentException("invalid trust epoch");
    }

    private static void hex(String value, int length, String label) {
        if (value == null || !value.matches("[0-9a-f]{" + length + "}")) {
            throw new IllegalArgumentException("invalid " + label);
        }
    }
}
