package io.fginc.syncr.state.h2;

import io.fginc.syncr.model.Dot;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * One database transaction on the root's single writer connection. Obtained
 * only through {@link StateStore#transaction}; everything done here commits
 * together or not at all, including a sequence reservation.
 */
public final class Tx {

    private final Connection connection;
    private final StateStore store;
    private long counter = -1;

    Tx(Connection connection, StateStore store) {
        this.connection = connection;
        this.store = store;
    }

    public Connection connection() {
        return connection;
    }

    /**
     * Reserves the next author sequence for this root's current actor. The
     * number is durable only when the transaction commits; a rolled-back
     * reservation was never acknowledged and may be handed out again.
     */
    public Dot reserve() throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE device SET last_reserved_seq = last_reserved_seq + 1 WHERE actor_id = ? AND retired = FALSE")) {
            update.setString(1, store.actor().value());
            if (update.executeUpdate() != 1) {
                throw new StateException("current actor " + store.actor() + " is missing or retired");
            }
        }
        try (PreparedStatement select =
                connection.prepareStatement("SELECT last_reserved_seq FROM device WHERE actor_id = ?")) {
            select.setString(1, store.actor().value());
            try (ResultSet rs = select.executeQuery()) {
                rs.next();
                counter = rs.getLong(1);
            }
        }
        return new Dot(store.actor(), counter);
    }

    /** Hands back the current actor's latest sequence; false, and nothing changes, for any other dot. */
    boolean release(Dot dot) throws SQLException {
        if (!dot.actor().equals(store.actor())) {
            return false;
        }
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE device SET last_reserved_seq = last_reserved_seq - 1 WHERE actor_id = ? AND retired = FALSE"
                        + " AND last_reserved_seq = ?")) {
            update.setString(1, dot.actor().value());
            update.setLong(2, dot.sequence());
            if (update.executeUpdate() != 1) {
                return false;
            }
        }
        counter = dot.sequence() - 1;
        return true;
    }

    /** The last reserved sequence as this transaction leaves it, or -1 when it did not touch it. */
    long counter() {
        return counter;
    }

    public VersionRepository versions() {
        return new VersionRepository(connection);
    }

    public Outbox outbox() {
        return new Outbox(this);
    }

    public Inbox inbox() {
        return new Inbox(connection);
    }

    public ApplyJournal journal() {
        return new ApplyJournal(connection);
    }

    public Materialization materialization() {
        return new Materialization(connection);
    }

    public CommitLog commitLog() {
        return new CommitLog(connection);
    }

    public ManifestRepository manifests() {
        return new ManifestRepository(connection);
    }

    public ConflictRepository conflicts() {
        return new ConflictRepository(connection);
    }

    public CollisionRepository collisions() {
        return new CollisionRepository(connection);
    }

    public AuthorHistory authors() {
        return new AuthorHistory(connection);
    }

    public GcCandidates gcCandidates() {
        return new GcCandidates(connection);
    }
}
