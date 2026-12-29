package io.fginc.syncr.state.h2;

import io.fginc.syncr.crypto.ActorKey;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.model.ActorId;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;

/**
 * Owner of one root's local state. See the package documentation for the
 * guarantees; the ones tests pin down are:
 * <ul>
 *   <li>a second process cannot open the same root ({@link StateException.RootAlreadyOwned});</li>
 *   <li>a committed reservation survives a kill and is handed out again only after
 *       {@link Outbox#release}, when nothing was sent under it;</li>
 *   <li>a database restored from an older copy is refused
 *       ({@link StateException.RolledBack}) until {@link #openRecovering} retires
 *       its actor and starts a fresh incarnation.</li>
 * </ul>
 */
public final class StateStore implements AutoCloseable {

    /** H2 error code DATABASE_ALREADY_OPEN_1. */
    private static final int H2_DATABASE_ALREADY_OPEN = 90020;

    private static final RandomSource RANDOM_SOURCE = RandomSource.secure();

    private final Path dir;
    private final Connection connection;
    private ActorId actor;
    private ActorKey actorKey;
    private String nonce;
    private volatile long lastReserved;
    private boolean freshIncarnation;
    private boolean unusable;
    private final StateReader reader = new StateReader(this);

    private StateStore(Path dir, Connection connection) {
        this.dir = dir;
        this.connection = connection;
    }

    /** Opens or creates the state under {@code dir}, refusing rolled-back state. */
    public static StateStore open(Path dir) {
        return open(dir, false);
    }

    /** Like {@link #open} but retires an actor whose continuity cannot be proved and allocates a fresh one. */
    public static StateStore openRecovering(Path dir) {
        return open(dir, true);
    }

    private static StateStore open(Path dir, boolean recover) {
        checkCompatibility(dir);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new StateException("cannot create state directory " + dir, e);
        }
        Connection connection = connect(dir);
        StateStore store = new StateStore(dir, connection);
        try {
            // Check again after acquiring H2 ownership, before any application writes.
            int current = Migrator.currentVersion(connection);
            Migrator.requireSupported(current, Migrator.LATEST);
            Migrator.requireSignedIdentity(connection, current);
            if (current > 0 && current < Migrator.LATEST) {
                store.backupBeforeMigration(current);
            }
            try (Statement s = connection.createStatement()) {
                s.execute("SET WRITE_DELAY 0");
            }
            Migrator.migrate(connection, Migrator.LATEST);
            store.sync();
            connection.setAutoCommit(false);
            store.loadIdentity(recover);
            return store;
        } catch (SQLException | RuntimeException e) {
            store.closeQuietly();
            throw e instanceof RuntimeException r ? r : new StateException("cannot open state at " + dir, e);
        }
    }

    /**
     * Refuses unknown local formats before opening H2 for writing. The read-only
     * connection cannot create a missing database, trace file, or schema table.
     * Call before changing the surrounding directory's permissions as well.
     */
    public static void checkCompatibility(Path dir) {
        IncarnationMarker.read(dir);
        if (!Files.exists(dir.resolve("state.mv.db"))) {
            return;
        }
        try (Connection connection = connect(dir, ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r;TRACE_LEVEL_FILE=0")) {
            int current = Migrator.currentVersion(connection);
            Migrator.requireSupported(current, Migrator.LATEST);
            Migrator.requireSignedIdentity(connection, current);
        } catch (SQLException e) {
            throw new StateException("cannot inspect state at " + dir + "; refusing to write", e);
        }
    }

    private void backupBeforeMigration(int current) throws SQLException {
        Path backup;
        try {
            backup = Files.createTempDirectory(dir, "migration-backup-v" + current + "-to-v" + Migrator.LATEST + "-");
            for (String name : new String[] {IncarnationMarker.FILE_NAME, "config.properties"}) {
                Path source = dir.resolve(name);
                if (Files.exists(source)) {
                    Files.write(backup.resolve(name), Files.readAllBytes(source), StandardOpenOption.CREATE_NEW);
                }
            }
        } catch (IOException e) {
            throw new StateException("cannot back up state before migration; refusing to migrate", e);
        }
        try (PreparedStatement statement = connection.prepareStatement("BACKUP TO ?")) {
            statement.setString(1, backup.resolve("state.zip").toAbsolutePath().toString());
            statement.execute();
        }
        try {
            try (var files = Files.list(backup)) {
                for (Path file : files.toList()) {
                    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
                        channel.force(true);
                    }
                }
            }
            if (dir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                for (Path directory : new Path[] {backup, dir}) {
                    try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
                        channel.force(true);
                    }
                }
            }
        } catch (IOException e) {
            throw new StateException("cannot persist migration backup " + backup + "; refusing to migrate", e);
        }
    }

    private static Connection connect(Path dir) {
        return connect(dir, "");
    }

    private static Connection connect(Path dir, String settings) {
        String url = "jdbc:h2:file:" + dir.resolve("state").toAbsolutePath() + settings;
        try {
            return DriverManager.getConnection(url, "sa", "");
        } catch (SQLException e) {
            if (e.getErrorCode() == H2_DATABASE_ALREADY_OPEN) {
                throw new StateException.RootAlreadyOwned("state at " + dir + " is owned by another process", e);
            }
            throw new StateException("cannot open state at " + dir, e);
        }
    }

    private void loadIdentity(boolean recover) throws SQLException {
        Optional<Identity> current = currentIdentity();
        Optional<IncarnationMarker.State> marker = IncarnationMarker.read(dir);
        if (current.isEmpty()) {
            allocateActor();
            return;
        }
        Identity id = current.get();
        boolean continuityProved = marker.isPresent()
                && marker.get().actor().equals(id.actor())
                && marker.get().nonce().equals(id.nonce())
                && marker.get().floor() <= id.lastReserved();
        if (continuityProved) {
            actor = id.actor();
            actorKey = id.key();
            nonce = id.nonce();
            lastReserved = id.lastReserved();
            return;
        }
        String why = marker.isEmpty()
                ? "no incarnation marker beside the database"
                : "marker " + marker.get().actor() + " floor " + marker.get().floor() + " versus database " + id.actor()
                        + " at " + id.lastReserved();
        if (!recover) {
            throw new StateException.RolledBack("state at " + dir + " cannot prove sequence continuity: " + why);
        }
        try (PreparedStatement retire = connection.prepareStatement(
                "UPDATE device SET retired = TRUE, retired_at = CURRENT_TIMESTAMP, signing_key = NULL WHERE actor_id = ?")) {
            retire.setString(1, id.actor().value());
            retire.executeUpdate();
        }
        allocateActor();
    }

    private void allocateActor() throws SQLException {
        // The identifier is the hash of the public key, so a new incarnation is a new key (FORMAT.md section 8).
        actorKey = ActorKey.generate(RANDOM_SOURCE);
        actor = new ActorId(actorKey.actor().encoded());
        nonce = Identifier.random(RANDOM_SOURCE).encoded();
        lastReserved = 0;
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO device (actor_id, nonce, last_reserved_seq, signing_key) VALUES (?, ?, 0, ?)")) {
            insert.setString(1, actor.value());
            insert.setString(2, nonce);
            insert.setBytes(3, actorKey.seed());
            insert.executeUpdate();
        }
        commitDurably();
        IncarnationMarker.write(dir, new IncarnationMarker.State(actor, nonce, 0));
        freshIncarnation = true;
    }

    private record Identity(ActorId actor, String nonce, long lastReserved, ActorKey key) {}

    private Optional<Identity> currentIdentity() throws SQLException {
        try (Statement s = connection.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT actor_id, nonce, last_reserved_seq, signing_key FROM device WHERE retired = FALSE")) {
            if (!rs.next()) {
                return Optional.empty();
            }
            ActorId current = new ActorId(rs.getString(1));
            byte[] seed = rs.getBytes(4);
            if (seed == null || seed.length != ActorKey.SEED_LENGTH) {
                throw new StateException("the current actor in " + dir + " has no signing key");
            }
            ActorKey key = ActorKey.fromSeed(seed);
            if (!key.actor().encoded().equals(current.value())) {
                throw new StateException("the signing key in " + dir + " belongs to another actor");
            }
            Identity id = new Identity(current, rs.getString(2), rs.getLong(3), key);
            if (rs.next()) {
                throw new StateException("more than one current actor in " + dir);
            }
            return Optional.of(id);
        }
    }

    public Path directory() {
        return dir;
    }

    public ActorId actor() {
        return actor;
    }

    /** Signs what this device writes to the repository; it never leaves the device. */
    public ActorKey actorKey() {
        return actorKey;
    }

    /** Latest sequence reserved for the current actor, the ones handed back excluded. */
    public long lastReserved() {
        return lastReserved;
    }

    /** True when this open allocated a new actor, either first use or recovery. */
    public boolean isFreshIncarnation() {
        return freshIncarnation;
    }

    public StateReader reader() {
        return reader;
    }

    /**
     * Only StateReader supplies bodies here. End the SELECTs with rollback, so the next
     * writer cannot inherit work or locks and there is no commit to acknowledge. Never
     * end an enclosing write on the same connection (the Java monitor is reentrant).
     */
    <T> T query(Body<T> body) {
        if (Thread.holdsLock(this)) {
            throw new StateException("use the current transaction for nested queries");
        }
        synchronized (this) {
            if (unusable) {
                throw new StateException("state store is unusable; reopen it before continuing");
            }
            try {
                return body.run(new Tx(connection, this));
            } catch (SQLException e) {
                throw new StateException("state query failed", e);
            } finally {
                try {
                    connection.rollback();
                } catch (SQLException e) {
                    unusable = true;
                    closeQuietly();
                    throw new StateException("cannot end state query; reopen state", e);
                }
            }
        }
    }

    /** Body of a transaction; throwing rolls it back. */
    @FunctionalInterface
    public interface Body<T> {
        T run(Tx tx) throws SQLException;
    }

    /**
     * Runs {@code body}, commits and forces the database before updating the marker and returning.
     * A failure once commit has been attempted has an uncertain outcome: this store is closed
     * and must be reopened. It must not be interpreted as proof that the transaction rolled back.
     */
    public synchronized <T> T transaction(Body<T> body) {
        if (unusable) {
            throw new StateException("state store is unusable after an uncertain commit; reopen it before continuing");
        }
        Tx tx = new Tx(connection, this);
        boolean commitAttempted = false;
        try {
            T result = body.run(tx);
            long counter = tx.counter();
            if (counter >= 0 && counter < lastReserved) {
                // The marker is a floor: it goes down before the database does, and up after it.
                IncarnationMarker.write(dir, new IncarnationMarker.State(actor, nonce, counter));
            }
            commitAttempted = true;
            commitDurably();
            if (counter > lastReserved) {
                IncarnationMarker.write(dir, new IncarnationMarker.State(actor, nonce, counter));
            }
            if (counter >= 0) {
                lastReserved = counter;
            }
            return result;
        } catch (SQLException | RuntimeException e) {
            if (commitAttempted) {
                unusable = true;
                closeQuietly();
                throw new StateException(
                        "commit or durability acknowledgement failed; outcome is uncertain; reopen state", e);
            }
            rollbackQuietly();
            throw e instanceof RuntimeException r ? r : new StateException("transaction failed", e);
        }
    }

    private void commitDurably() throws SQLException {
        connection.commit();
        sync();
    }

    private void sync() throws SQLException {
        // H2 2.6.260 WRITE_DELAY=0 writes MVStore pages but does not force them.
        // CHECKPOINT SYNC reaches FileChannel.force(true); ACCESS_MODE_DATA=rws
        // does not affect MVStore's file open mode in this pinned version.
        try (Statement s = connection.createStatement()) {
            s.execute("CHECKPOINT SYNC");
        }
    }

    private void rollbackQuietly() {
        try {
            connection.rollback();
        } catch (SQLException ignored) {
            // the connection is unusable; the caller already has the primary failure
        }
    }

    private void closeQuietly() {
        try {
            connection.close();
        } catch (SQLException ignored) {
            // best effort during failure handling
        }
    }

    @Override
    public synchronized void close() {
        try {
            connection.close();
        } catch (SQLException e) {
            throw new StateException("cannot close state at " + dir, e);
        }
    }
}
