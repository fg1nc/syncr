package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.format.MembershipRecord;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.state.h2.StateStore;
import io.fginc.syncr.state.h2.Tx;
import io.fginc.syncr.storage.spi.Capabilities;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;

/**
 * Retained, private encrypted history. Presence is independent of eligible roots.
 * The local provider adapter reuses existing format/history readers without a peer
 * or backend session. Network code must use {@link #openExact}, not the adapter.
 * All methods run under the workspace's single coordinator/H2 ownership.
 */
public final class RetainedStore implements StorageProvider {
    public static final String PROVIDER_ID = "peer-retained";
    public static final int MAX_PAGE = 128;

    public record Ref(ObjectKey key, int B, String hash) {
        public Ref {
            checkKey(key);
            new WireSize(B);
            if (hash == null || !hash.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("expected exact lowercase SHA-256");
            }
        }
    }

    public record Entry(long offset, Ref root) {}

    public record Page(Identifier generation, long through, List<Entry> entries, long next, boolean done) {
        public Page {
            entries = List.copyOf(entries);
        }
    }
    /** Includes retained ciphertext, staging, database and all private state on this root. */
    public record Usage(long retainedBytes, long privateStateBytes, long usableBytes, long objects, long roots) {}

    @FunctionalInterface
    interface Hooks {
        void at(String point) throws IOException;
    }

    private final StateStore state;
    private final Path directory;
    private final WireSize size;
    private Identifier generation;
    private volatile long limit = Long.MAX_VALUE;
    // The store is append-only. Recount once at open to include orphan renames from
    // interrupted installs. Serialize quota changes and installs across the rename.
    private long retainedBytes;
    private long accountingVisits;

    long accountingVisits() {
        return accountingVisits;
    }

    private Hooks hooks = point -> {};
    private volatile boolean failed;
    private volatile long acknowledgedHighWater;

    RetainedStore(StateStore state, WireSize size, boolean create) {
        this(state, size, create, false);
    }

    /**
     * Explicit rebuild seam: after StateStore.openRecovering has allocated a fresh
     * actor, preserve and verify all remaining retained history and rotate the
     * generation. Pairing must approve that new actor before any network session.
     * Missing catalogs require recovery into a newly initialized retained store.
     */
    public static RetainedStore afterActorRecovery(StateStore state, WireSize size) {
        if (!state.isFreshIncarnation()) {
            throw new IllegalArgumentException("generation recovery requires a freshly allocated actor");
        }
        return new RetainedStore(state, size, false, true);
    }

    private RetainedStore(StateStore state, WireSize size, boolean create, boolean recover) {
        this.state = state;
        this.size = size;
        this.directory = state.directory().resolve("retained");
        try {
            if (!create && !recover && !Files.isRegularFile(marker(), LinkOption.NOFOLLOW_LINKS)) {
                throw integrity(
                        "retained generation marker is missing; restore exact state or rebuild with a fresh actor");
            }
            RetainedFiles.directory(directory);
            Path budget = directory.resolve("byte-limit");
            if (!Files.notExists(budget, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(budget, LinkOption.NOFOLLOW_LINKS) || Files.size(budget) > 32) {
                    throw new IOException("invalid retained byte limit");
                }
                limit = Long.parseLong(Files.readString(budget).strip());
                if (limit < 0) throw new IOException("negative retained byte limit");
            }
            RetainedFiles.directory(directory.resolve("objects"));
            RetainedFiles.directory(directory.resolve("staging"));
            retainedBytes = bytesUnder(directory.resolve("objects"));
            String[] row = state.transaction(tx -> {
                try (var p = tx.connection()
                                .prepareStatement(
                                        "SELECT generation, actor_id, high_water FROM retained_store WHERE singleton=1");
                        var rs = p.executeQuery()) {
                    return rs.next() ? new String[] {rs.getString(1), rs.getString(2), rs.getString(3)} : null;
                }
            });
            if (row == null) {
                if (!create || Files.exists(marker(), LinkOption.NOFOLLOW_LINKS)) {
                    throw integrity("retained catalog is missing; explicit recovery with a fresh actor is required");
                }
                generation = Identifier.random(RandomSource.secure());
                state.transaction(tx -> {
                    try (var p = tx.connection()
                            .prepareStatement(
                                    "INSERT INTO retained_store(singleton,generation,actor_id,high_water) VALUES (1,?,?,0)")) {
                        p.setString(1, generation.encoded());
                        p.setString(2, state.actor().value());
                        p.executeUpdate();
                    }
                    return null;
                });
                acknowledge();
            } else {
                if (recover) {
                    if (row[1].equals(state.actor().value())) {
                        throw new IllegalArgumentException("retained recovery cannot reuse the old actor");
                    }
                    verifyRetained();
                    generation = Identifier.random(RandomSource.secure());
                    state.transaction(tx -> {
                        try (var p = tx.connection()
                                .prepareStatement(
                                        "UPDATE retained_store SET generation=?,actor_id=? WHERE singleton=1")) {
                            p.setString(1, generation.encoded());
                            p.setString(2, state.actor().value());
                            p.executeUpdate();
                        }
                        return null;
                    });
                    acknowledge();
                    return;
                }
                generation = Identifier.parse(row[0]);
                RetainedFiles.check(marker());
                String[] saved = Files.readString(marker()).strip().split(" ");
                if (saved.length != 4
                        || !saved[0].equals("1")
                        || !saved[3].matches("0|[1-9][0-9]*")
                        || !saved[1].equals(row[0])
                        || !saved[2].equals(row[1])
                        || !row[1].equals(state.actor().value())
                        || Long.parseLong(saved[3]) > Long.parseLong(row[2])) {
                    throw integrity(
                            "retained catalog generation/actor rolled back; explicit recovery with a fresh actor is required");
                }
                // A committed catalog can lead its marker after a crash, but never trail it.
                acknowledge();
            }
        } catch (RetainedFiles.UnsupportedPlatform e) {
            // Not a quota, permission or integrity problem: the platform is refused by design.
            throw new StorageException(FailureKind.UNSUPPORTED, e.getMessage(), null, e);
        } catch (IOException | NumberFormatException e) {
            throw failure("cannot open retained history; check disk space/permissions and restore exact state", e);
        }
    }

    private Path marker() {
        return directory.resolve("generation");
    }

    /** The acknowledged height of the retained catalog: how many roots a second destination owes. */
    public long catalogHeight() {
        return state.transaction(tx -> Math.min(highWater(tx), acknowledgedHighWater));
    }

    long acknowledgedHeight(long catalogHeight) {
        return Math.min(catalogHeight, acknowledgedHighWater);
    }

    public Identifier generation() {
        return generation;
    }

    /** Freezing and installation stop at this ciphertext budget; required history is never evicted. */
    public synchronized void setByteLimit(long bytes) {
        if (bytes < 0) {
            throw new IllegalArgumentException("negative retained byte limit");
        }
        limit = bytes;
    }

    public long byteLimit() {
        return limit;
    }

    /** A local admission limit only. Existing retained bytes are never reclaimed. */
    public synchronized void saveByteLimit(long bytes) throws IOException {
        if (bytes < 0) throw new IllegalArgumentException("negative retained byte limit");
        PrivateFiles.write(directory.resolve("byte-limit"), Long.toString(bytes));
        setByteLimit(bytes);
    }

    synchronized void checkCaptureSpace(long wireBytes) {
        if (wireBytes < 0 || retainedBytes > limit - wireBytes || wireBytes > usableSpace() / 2) {
            throw failure(
                    "retained disk capacity exhausted before freezing; free unrelated space or increase the limit, then retry",
                    null);
        }
    }

    void hooks(Hooks value) {
        hooks = value;
    }

    private void ready() {
        if (failed) {
            throw integrity("retained durability outcome is uncertain; close and reopen the root before continuing");
        }
    }

    /** Installs exact ciphertext only. The caller authenticates AEAD/context before invoking this primitive. */
    public synchronized Ref installExact(ObjectKey key, int B, String hash, ReplayableSource source) {
        ready();
        Ref ref = new Ref(key, B, hash);
        if (B != size.b()) {
            throw integrity("retained object has the wrong wire size");
        }
        Path target = objectPath(key);
        Path temporary = directory
                .resolve("staging")
                .resolve(Identifier.random(RandomSource.secure()).encoded());
        try {
            Optional<Ref> existing = presence(key);
            if (existing.isPresent() && !existing.get().equals(ref)) {
                throw integrity("different immutable bytes under " + key + "; publication quarantined for review");
            }
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                verifyFile(ref);
                // A previous rename may have succeeded before its durability force
                // failed. Reconcile orphan bytes through the full boundary on retry.
                try (var channel = java.nio.channels.FileChannel.open(
                        target, java.nio.file.StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    channel.force(true);
                }
                for (Path parent = target.getParent(); parent.startsWith(directory); parent = parent.getParent()) {
                    RetainedFiles.force(parent);
                }
                RetainedFiles.force(directory.resolve("staging"));
            } else {
                if (existing.isPresent()) {
                    throw integrity("catalogued object is missing: " + key + "; restore exact bytes before continuing");
                }
                if (retainedBytes > limit - B || usableSpace() < B) {
                    throw failure(
                            "retained disk capacity exhausted; free unrelated space or increase the limit, then retry",
                            null);
                }
                byte[] bytes;
                try (InputStream in = source.open()) {
                    bytes = in.readNBytes(B + 1);
                }
                if (bytes.length != B || !Sha256.hex(Sha256.of(bytes)).equals(hash)) {
                    throw integrity("incomplete or corrupt frozen object " + key + "; preserve the intent for repair");
                }
                RetainedFiles.directory(target.getParent());
                hooks.at("before-write");
                RetainedFiles.write(temporary, bytes);
                hooks.at("after-write");
                // H2 ownership supplies the single writer; never overwrite an existing identity.
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    verifyFile(ref);
                } else {
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
                    retainedBytes = Math.addExact(retainedBytes, B);
                    hooks.at("before-directory-force");
                    RetainedFiles.force(target.getParent());
                    RetainedFiles.force(temporary.getParent());
                }
                hooks.at("after-install");
            }
            state.transaction(tx -> {
                try (var p = tx.connection()
                        .prepareStatement(
                                "MERGE INTO retained_object(namespace,name,wire_size,wire_hash) KEY(namespace,name) VALUES (?,?,?,?)")) {
                    bind(p, ref);
                    p.executeUpdate();
                }
                return null;
            });
            return ref;
        } catch (IOException e) {
            throw failure(
                    "retained write failed; free disk space/check permissions and retry the same frozen publication",
                    e);
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
                // Private staging remains visible in usage; no durable history is discarded.
            }
        }
    }

    public Optional<Ref> presence(ObjectKey key) {
        checkKey(key);
        return state.transaction(tx -> presence(tx, key));
    }

    Optional<Ref> presence(Tx tx, ObjectKey key) throws SQLException {
        try (var p = tx.connection()
                .prepareStatement("SELECT wire_size,wire_hash FROM retained_object WHERE namespace=? AND name=?")) {
            p.setString(1, key.namespace());
            p.setString(2, key.name());
            try (var rs = p.executeQuery()) {
                return rs.next() ? Optional.of(new Ref(key, rs.getInt(1), rs.getString(2))) : Optional.empty();
            }
        }
    }

    /** A bounded exact object, authorized only by eligible root reachability or retained control identity. */
    public InputStream openExact(Ref ref) {
        ready();
        boolean allowed = state.transaction(tx -> {
            if (!presence(tx, ref.key()).filter(ref::equals).isPresent()) {
                return false;
            }
            if (control(ref.key())) {
                return true;
            }
            try (var p = tx.connection()
                    .prepareStatement(
                            "SELECT 1 FROM retained_dependency d JOIN retained_root r ON d.root_offset=r.catalog_offset "
                                    + "WHERE d.namespace=? AND d.name=? AND d.root_offset<=? AND NOT EXISTS(SELECT 1 FROM peer_history_root bad "
                                    + "WHERE bad.namespace=r.namespace AND bad.name=r.name AND bad.state='INVALID') FETCH FIRST 1 ROW ONLY")) {
                p.setString(1, ref.key().namespace());
                p.setString(2, ref.key().name());
                p.setLong(3, acknowledgedHighWater);
                try (var rs = p.executeQuery()) {
                    return rs.next();
                }
            }
        });
        if (!allowed) {
            throw new StorageException(FailureKind.NOT_FOUND, "object is not reachable from retained history");
        }
        return new ByteArrayInputStream(verifiedBytes(ref));
    }

    /**
     * Atomic publication seam. Caller has authenticated the complete closure and
     * checked these bytes, including earlier root/control dependencies, immediately
     * before entering its logical publication/receipt transaction. Does not issue a receipt.
     */
    void advertise(Tx tx, Ref root, List<Ref> dependencies) throws SQLException {
        if (!root.key().namespace().startsWith("commits/")
                && !root.key().namespace().startsWith("checkpoints/")) {
            throw integrity("only commit/checkpoint roots enter retained inventory");
        }
        if (!dependencies.contains(root)) {
            throw integrity("retained closure omits its root");
        }
        for (Ref ref : dependencies) {
            if (!presence(tx, ref.key()).filter(ref::equals).isPresent()) {
                throw integrity("retained publication is missing dependency " + ref.key());
            }
        }
        try (var p = tx.connection().prepareStatement("SELECT 1 FROM retained_root WHERE namespace=? AND name=?")) {
            p.setString(1, root.key().namespace());
            p.setString(2, root.key().name());
            try (var rs = p.executeQuery()) {
                if (rs.next()) {
                    return;
                }
            }
        }
        long high = highWater(tx);
        if (high == Long.MAX_VALUE) {
            throw integrity("retained catalog offset exhausted; rebuild with a fresh generation and re-inventory");
        }
        long offset = high + 1;
        try (var p = tx.connection()
                .prepareStatement("INSERT INTO retained_root(catalog_offset,namespace,name) VALUES (?,?,?)")) {
            p.setLong(1, offset);
            p.setString(2, root.key().namespace());
            p.setString(3, root.key().name());
            p.executeUpdate();
        }
        try (var p = tx.connection()
                .prepareStatement(
                        "MERGE INTO retained_dependency(root_offset,namespace,name) KEY(root_offset,namespace,name) VALUES (?,?,?)")) {
            for (Ref ref : dependencies) {
                p.setLong(1, offset);
                p.setString(2, ref.key().namespace());
                p.setString(3, ref.key().name());
                p.executeUpdate();
            }
        }
        try (var p = tx.connection().prepareStatement("UPDATE retained_store SET high_water=? WHERE singleton=1")) {
            p.setLong(1, offset);
            p.executeUpdate();
        }
    }

    /** Durable generation/high-water acknowledgement; call after the catalog transaction, before success. */
    void acknowledge() {
        ready();
        long high = state.transaction(this::highWater);
        try {
            hooks.at("before-marker-force");
            PrivateFiles.write(
                    marker(), "1 " + generation.encoded() + " " + state.actor().value() + " " + high + "\n");
            acknowledgedHighWater = high;
        } catch (IOException e) {
            failed = true;
            throw failure("cannot acknowledge retained catalog durability; reopen and reconcile before retrying", e);
        }
    }

    private long highWater(Tx tx) throws SQLException {
        try (var p = tx.connection().prepareStatement("SELECT high_water FROM retained_store WHERE singleton=1");
                var rs = p.executeQuery()) {
            if (!rs.next()) {
                throw integrity("retained catalog disappeared");
            }
            return rs.getLong(1);
        }
    }

    public Page inventory(Identifier expectedGeneration, long after, Long through, int maxEntries, int maxBytes) {
        ready();
        if (!generation.equals(expectedGeneration)
                || after < 0
                || maxEntries < 1
                || maxEntries > MAX_PAGE
                || maxBytes < 1024
                || maxBytes > 65_536) {
            throw new IllegalArgumentException("invalid inventory generation, cursor or page limits");
        }
        Page page = state.transaction(tx -> {
            long high = Math.min(highWater(tx), acknowledgedHighWater);
            long end = through == null ? high : through;
            if (end < after || end > high) {
                throw new IllegalArgumentException("inventory cursor is outside this generation/snapshot");
            }
            List<Entry> entries = new ArrayList<>();
            int bytes = 256; // Worst-case fixed wire envelope (including request fields).
            long next = after;
            try (var p = tx.connection()
                    .prepareStatement(
                            "SELECT r.catalog_offset,o.namespace,o.name,o.wire_size,o.wire_hash FROM retained_root r "
                                    + "JOIN retained_object o ON r.namespace=o.namespace AND r.name=o.name "
                                    + "WHERE r.catalog_offset>? AND r.catalog_offset<=? AND NOT EXISTS(SELECT 1 FROM peer_history_root bad "
                                    + "WHERE bad.namespace=r.namespace AND bad.name=r.name AND bad.state='INVALID') ORDER BY r.catalog_offset LIMIT ?")) {
                p.setLong(1, after);
                p.setLong(2, end);
                p.setInt(3, maxEntries);
                try (var rs = p.executeQuery()) {
                    while (rs.next()) {
                        Ref ref =
                                new Ref(new ObjectKey(rs.getString(2), rs.getString(3)), rs.getInt(4), rs.getString(5));
                        int cost = 192
                                + ref.key().namespace().length()
                                + ref.key().name().length();
                        if (bytes + cost > maxBytes) {
                            break;
                        }
                        next = rs.getLong(1);
                        entries.add(new Entry(next, ref));
                        bytes += cost;
                    }
                }
            }
            boolean more;
            try (var p = tx.connection()
                    .prepareStatement(
                            "SELECT 1 FROM retained_root r WHERE r.catalog_offset>? AND r.catalog_offset<=? "
                                    + "AND NOT EXISTS(SELECT 1 FROM peer_history_root bad WHERE bad.namespace=r.namespace AND bad.name=r.name AND bad.state='INVALID') FETCH FIRST 1 ROW ONLY")) {
                p.setLong(1, next);
                p.setLong(2, end);
                try (var rs = p.executeQuery()) {
                    more = rs.next();
                }
            }
            return new Page(generation, end, entries, more ? next : end, !more);
        });
        page.entries().forEach(entry -> verifiedBytes(entry.root()));
        return page;
    }

    /** Bounded direct dependency page; ancestor roots remain separate retained inventory entries. */
    public List<Ref> dependencies(long rootOffset, ObjectKey after, int maxEntries) {
        if (rootOffset < 1 || maxEntries < 1 || maxEntries > MAX_PAGE) {
            throw new IllegalArgumentException("invalid dependency page");
        }
        return state.transaction(tx -> {
            List<Ref> refs = new ArrayList<>();
            try (var p = tx.connection()
                    .prepareStatement("SELECT o.namespace,o.name,o.wire_size,o.wire_hash FROM retained_dependency d "
                            + "JOIN retained_object o ON o.namespace=d.namespace AND o.name=d.name "
                            + "WHERE d.root_offset=? AND (o.namespace>? OR (o.namespace=? AND o.name>?)) "
                            + "ORDER BY o.namespace,o.name LIMIT ?")) {
                p.setLong(1, rootOffset);
                p.setString(2, after == null ? "" : after.namespace());
                p.setString(3, after == null ? "" : after.namespace());
                p.setString(4, after == null ? "" : after.name());
                p.setInt(5, maxEntries);
                try (var rs = p.executeQuery()) {
                    while (rs.next()) {
                        refs.add(new Ref(
                                new ObjectKey(rs.getString(1), rs.getString(2)), rs.getInt(3), rs.getString(4)));
                    }
                }
            }
            return List.copyOf(refs);
        });
    }

    /** Conservative corruption gate: verify all eligible direct dependencies in bounded pages. */
    void verifyRetained() {
        ObjectKey after = null;
        while (true) {
            ObjectKey cursor = after;
            List<Ref> page = state.transaction(tx -> {
                List<Ref> refs = new ArrayList<>();
                try (var p = tx.connection()
                        .prepareStatement(
                                "SELECT o.namespace,o.name,o.wire_size,o.wire_hash FROM retained_object o "
                                        + "WHERE EXISTS(SELECT 1 FROM retained_dependency d WHERE d.namespace=o.namespace AND d.name=o.name) "
                                        + "AND (o.namespace>? OR (o.namespace=? AND o.name>?)) ORDER BY o.namespace,o.name LIMIT 128")) {
                    p.setString(1, cursor == null ? "" : cursor.namespace());
                    p.setString(2, cursor == null ? "" : cursor.namespace());
                    p.setString(3, cursor == null ? "" : cursor.name());
                    try (var rs = p.executeQuery()) {
                        while (rs.next()) {
                            refs.add(new Ref(
                                    new ObjectKey(rs.getString(1), rs.getString(2)), rs.getInt(3), rs.getString(4)));
                        }
                    }
                }
                return refs;
            });
            page.forEach(this::verifiedBytes);
            if (page.size() < MAX_PAGE) {
                return;
            }
            after = page.getLast().key();
        }
    }

    private long usableSpace() {
        try {
            return Files.getFileStore(directory).getUsableSpace();
        } catch (IOException e) {
            throw failure("cannot inspect retained disk space", e);
        }
    }

    public synchronized Usage usage() {
        try {
            long[] counts = state.transaction(tx -> {
                try (var p = tx.connection()
                                .prepareStatement(
                                        "SELECT (SELECT COUNT(*) FROM retained_object),(SELECT COUNT(*) FROM retained_root)");
                        var rs = p.executeQuery()) {
                    rs.next();
                    return new long[] {rs.getLong(1), rs.getLong(2)};
                }
            });
            return new Usage(
                    retainedBytes,
                    bytesUnder(state.directory()),
                    Files.getFileStore(directory).getUsableSpace(),
                    counts[0],
                    counts[1]);
        } catch (IOException e) {
            throw failure("cannot inspect retained disk usage", e);
        }
    }

    private long bytesUnder(Path dir) throws IOException {
        try (var paths = Files.walk(dir)) {
            long total = 0;
            var iterator = paths.iterator();
            while (iterator.hasNext()) {
                Path path = iterator.next();
                accountingVisits++;
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    total = Math.addExact(total, Files.size(path));
                }
            }
            return total;
        }
    }

    private Path objectPath(ObjectKey key) {
        checkKey(key);
        Path path = directory.resolve("objects").resolve(key.namespace()).resolve(key.name());
        try {
            RetainedFiles.check(path);
        } catch (IOException e) {
            throw integrity("unsafe retained object path: " + key);
        }
        return path;
    }

    private byte[] verifyFile(Ref ref) throws IOException {
        Path file = objectPath(ref.key());
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != ref.B()) {
            throw integrity("retained bytes missing or wrong size: " + ref.key() + "; restore exact bytes");
        }
        byte[] bytes;
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = in.readNBytes(ref.B() + 1);
        }
        if (bytes.length != ref.B() || !Sha256.hex(Sha256.of(bytes)).equals(ref.hash())) {
            throw integrity("retained bytes corrupt: " + ref.key() + "; restore exact bytes");
        }
        return bytes;
    }

    private byte[] verifiedBytes(Ref ref) {
        try {
            return verifyFile(ref);
        } catch (IOException e) {
            throw integrity("cannot verify retained bytes: " + ref.key());
        }
    }

    /** Internal receiver access to authenticated presence, before a complete root is eligible. */
    byte[] readPresent(Ref ref) {
        ready();
        if (presence(ref.key()).filter(ref::equals).isEmpty()) {
            throw new StorageException(FailureKind.NOT_FOUND, "exact retained object is absent");
        }
        return verifiedBytes(ref);
    }

    byte[] readPresent(Tx tx, Ref ref) throws SQLException {
        ready();
        if (presence(tx, ref.key()).filter(ref::equals).isEmpty()) {
            throw new StorageException(FailureKind.NOT_FOUND, "exact retained object is absent");
        }
        return verifiedBytes(ref);
    }

    boolean eligible(Tx tx, Ref ref) throws SQLException {
        try (var p = tx.connection()
                .prepareStatement(
                        "SELECT 1 FROM retained_root r JOIN retained_object o ON r.namespace=o.namespace AND r.name=o.name "
                                + "WHERE o.namespace=? AND o.name=? AND o.wire_size=? AND o.wire_hash=? AND r.catalog_offset<=? "
                                + "AND NOT EXISTS(SELECT 1 FROM peer_history_root bad WHERE bad.namespace=o.namespace AND bad.name=o.name AND (bad.state='INVALID' OR EXISTS(SELECT 1 FROM remote_commit c WHERE c.actor_id=bad.actor_id AND c.seq=bad.seq AND c.wire_hash=bad.wire_hash AND c.state='INVALID')))")) {
            bind(p, ref);
            p.setLong(5, acknowledgedHighWater);
            try (var rs = p.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Publishes a validated incoming closure from its durable disk queue, without expanding it in memory. */
    void advertiseHistory(Tx tx, Ref root, long rootId) throws SQLException {
        if (eligible(tx, root)) return;
        try (var p = tx.connection()
                .prepareStatement("SELECT 1 FROM peer_history_object d LEFT JOIN retained_object o "
                        + "ON d.namespace=o.namespace AND d.name=o.name AND d.wire_size=o.wire_size AND d.wire_hash=o.wire_hash "
                        + "WHERE d.root_id=? AND o.name IS NULL FETCH FIRST 1 ROW ONLY")) {
            p.setLong(1, rootId);
            try (var rs = p.executeQuery()) {
                if (rs.next()) throw integrity("incoming closure is missing exact retained bytes");
            }
        }
        long high = highWater(tx);
        if (high == Long.MAX_VALUE) throw integrity("retained catalog offset exhausted");
        long offset = high + 1;
        try (var p = tx.connection()
                .prepareStatement("INSERT INTO retained_root(catalog_offset,namespace,name) VALUES(?,?,?)")) {
            p.setLong(1, offset);
            p.setString(2, root.key().namespace());
            p.setString(3, root.key().name());
            p.executeUpdate();
        }
        try (var p = tx.connection()
                .prepareStatement("INSERT INTO retained_dependency(root_offset,namespace,name) "
                        + "SELECT ?,namespace,name FROM peer_history_object WHERE root_id=?")) {
            p.setLong(1, offset);
            p.setLong(2, rootId);
            p.executeUpdate();
        }
        try (var p = tx.connection().prepareStatement("UPDATE retained_store SET high_water=? WHERE singleton=1")) {
            p.setLong(1, offset);
            p.executeUpdate();
        }
    }

    static boolean control(ObjectKey key) {
        return key.namespace().equals("meta") || key.namespace().equals("membership");
    }

    static void checkKey(ObjectKey key) {
        String ns = key.namespace();
        String name = key.name();
        if (ns.equals("meta")) {
            int epoch = Workspace.bootstrapEpoch(name);
            if (epoch >= 1
                    && epoch <= Workspace.MAX_EPOCHS
                    && Workspace.bootstrapKey(epoch).equals(key)) {
                return;
            }
        } else if (ns.equals("membership")) {
            try {
                int epoch = Integer.parseInt(name);
                if (epoch >= 2 && epoch <= Workspace.MAX_EPOCHS && name.equals(MembershipRecord.name(epoch))) {
                    return;
                }
            } catch (NumberFormatException ignored) {
                // Rejected below.
            }
        } else if (ns.startsWith("objects/")) {
            Identifier id = Identifier.parse(name);
            if (ns.equals("objects/" + id.prefix())) {
                return;
            }
        } else if (ns.startsWith("commits/") || ns.startsWith("checkpoints/")) {
            String[] parts = ns.split("/");
            if ((parts.length == 3 && parts[0].equals("commits") || parts.length == 2 && parts[0].equals("checkpoints"))
                    && name.matches("[0-9]{20}")) {
                Identifier.parse(parts[1]);
                try {
                    long seq = Long.parseLong(name);
                    if (parts[0].equals("checkpoints") && seq >= 0
                            || seq > 0 && parts.length == 3 && parts[2].equals(Long.toString(seq / 1000))) {
                        return;
                    }
                } catch (NumberFormatException ignored) {
                    // Rejected below.
                }
            }
        }
        throw new IllegalArgumentException("unsupported retained object key: " + key);
    }

    private static void bind(java.sql.PreparedStatement p, Ref ref) throws SQLException {
        p.setString(1, ref.key().namespace());
        p.setString(2, ref.key().name());
        p.setInt(3, ref.B());
        p.setString(4, ref.hash());
    }

    @Override
    public Capabilities capabilities() {
        return Capabilities.minimum();
    }

    @Override
    public ListPage list(String namespace, Optional<String> pageToken) {
        // Adapter listing is SQL-backed and bounded, and hides uncommitted root files.
        new ObjectKey(namespace, "valid");
        return state.transaction(tx -> {
            TreeSet<String> children = new TreeSet<>();
            List<String> names = new ArrayList<>();
            String after = pageToken.orElse("");
            try (var p = tx.connection()
                    .prepareStatement("SELECT entry FROM (SELECT DISTINCT CASE WHEN o.namespace=? THEN 'n:' || o.name "
                            + "ELSE 'd:' || REGEXP_REPLACE(SUBSTRING(o.namespace, ?), '/.*$', '') END AS entry "
                            + "FROM retained_object o WHERE (o.namespace=? OR o.namespace LIKE ? ESCAPE '!') "
                            + "AND (o.namespace NOT LIKE 'commits/%' AND o.namespace NOT LIKE 'checkpoints/%' "
                            + "OR EXISTS(SELECT 1 FROM retained_root r WHERE r.namespace=o.namespace AND r.name=o.name)) "
                            + ") WHERE entry>? ORDER BY entry LIMIT 129")) {
                p.setString(1, namespace);
                p.setInt(2, namespace.length() + 2);
                p.setString(3, namespace);
                p.setString(4, namespace.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "/%");
                p.setString(5, after);
                try (var rs = p.executeQuery()) {
                    int count = 0;
                    String last = after;
                    while (rs.next()) {
                        if (++count > MAX_PAGE) {
                            return new ListPage(names, List.copyOf(children), Optional.of(last));
                        }
                        last = rs.getString(1);
                        if (last.startsWith("n:")) {
                            names.add(last.substring(2));
                        } else {
                            children.add(last.substring(2));
                        }
                    }
                }
            }
            return new ListPage(names, List.copyOf(children), Optional.empty());
        });
    }

    @Override
    public long get(ObjectKey key, OutputStream destination, long maxLength) {
        if (key.equals(new ObjectKey(MembershipRecord.NAMESPACE, MembershipRecord.name(Workspace.MAX_EPOCHS + 1)))) {
            Path future = directory.resolve("objects").resolve(key.toString());
            if (Files.exists(future, LinkOption.NOFOLLOW_LINKS)) {
                throw integrity("retained membership exceeds the supported epoch limit; explicit recovery is required");
            }
            throw new StorageException(FailureKind.NOT_FOUND, "no later supported membership epoch");
        }
        // Existing engine probes this backend-only control pointer before publishing.
        if (key.equals(new ObjectKey("meta", "recreated"))) {
            if (Files.exists(directory.resolve("objects/meta/recreated"), LinkOption.NOFOLLOW_LINKS)) {
                throw integrity("P2P recreation evidence requires explicit root recovery");
            }
            throw new StorageException(FailureKind.NOT_FOUND, "P2P repository recreation is unsupported");
        }
        Ref ref =
                presence(key).orElseThrow(() -> new StorageException(FailureKind.NOT_FOUND, "retained object absent"));
        if (ref.B() > maxLength) {
            throw integrity("retained object exceeds read bound");
        }
        try {
            destination.write(verifiedBytes(ref));
            return ref.B();
        } catch (IOException e) {
            throw failure("cannot write retained read destination", e);
        }
    }

    @Override
    public PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
        if (length != size.b()) {
            throw integrity("retained object must be exactly B bytes");
        }
        try (InputStream in = source.open()) {
            byte[] bytes = in.readNBytes(size.b() + 1);
            if (bytes.length != size.b()) {
                throw integrity("retained source length differs from B");
            }
            installExact(key, size.b(), Sha256.hex(Sha256.of(bytes)), ReplayableSource.of(bytes));
            return PutOutcome.CONFIRMED;
        } catch (IOException e) {
            throw failure("cannot read frozen retained publication", e);
        }
    }

    @Override
    public void delete(ObjectKey key) {
        throw new StorageException(
                FailureKind.UNSUPPORTED, "P2P retains all history; physical garbage collection is refused");
    }

    @Override
    public void close() {}

    private static StorageException integrity(String message) {
        return new StorageException(FailureKind.INTEGRITY_FAILURE, message);
    }

    private static StorageException failure(String message, Throwable cause) {
        return new StorageException(FailureKind.QUOTA_EXCEEDED, message, null, cause);
    }
}
