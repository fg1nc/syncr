package io.fginc.syncr.state.h2;

import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.Dot;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Publication jobs, STATE-MACHINES.md section 1. A job is created in the same
 * transaction as its sequence reservation, so an intent without a sequence or
 * a sequence without an intent cannot exist.
 */
public final class Outbox {

    /** Durable states of a publication job, RESERVED onwards. */
    public enum State {
        RESERVED,
        READY,
        UPLOADING,
        VERIFIED,
        PUBLISHING,
        PUBLISHED,
        LOCAL_COMMITTED,
        QUARANTINED,
        ABANDONED;

        private static final Map<State, Set<State>> NEXT = Map.of(
                RESERVED, EnumSet.of(READY, ABANDONED),
                READY, EnumSet.of(UPLOADING, RESERVED, LOCAL_COMMITTED),
                UPLOADING, EnumSet.of(UPLOADING, VERIFIED, QUARANTINED),
                VERIFIED, EnumSet.of(PUBLISHING, READY),
                PUBLISHING, EnumSet.of(PUBLISHED, QUARANTINED, PUBLISHING, READY),
                PUBLISHED, EnumSet.noneOf(State.class),
                LOCAL_COMMITTED, EnumSet.noneOf(State.class),
                QUARANTINED, EnumSet.noneOf(State.class),
                ABANDONED, EnumSet.noneOf(State.class));

        public boolean canAdvanceTo(State next) {
            return NEXT.get(this).contains(next);
        }

        public boolean isTerminal() {
            return NEXT.get(this).isEmpty();
        }
    }

    public record Job(long id, Dot dot, State state, String detail, java.time.Instant createdAt) {}

    private final Tx tx;

    Outbox(Tx tx) {
        this.tx = tx;
    }

    /** Reserves the next sequence and records the intent together. */
    public Job createIntent(String detail) throws SQLException {
        Dot dot = tx.reserve();
        try (PreparedStatement p = tx.connection()
                .prepareStatement(
                        "INSERT INTO outbox (actor_id, seq, state, detail) VALUES (?, ?, ?, ?)",
                        Statement.RETURN_GENERATED_KEYS)) {
            p.setString(1, dot.actor().value());
            p.setLong(2, dot.sequence());
            p.setString(3, State.RESERVED.name());
            p.setString(4, detail);
            p.executeUpdate();
            try (ResultSet keys = p.getGeneratedKeys()) {
                keys.next();
                return get(keys.getLong(1)).orElseThrow(); // with the creation time the database stamped
            }
        }
    }

    /**
     * Ends a reservation of which nothing was sent. The current actor's latest sequence goes back to be
     * reserved again; any other one stays spent and its job becomes {@link State#ABANDONED}.
     */
    public void release(long id, String detail) throws SQLException {
        Job job = get(id).orElseThrow(() -> new StateException("outbox job " + id + " does not exist"));
        if (job.state() != State.RESERVED) {
            throw new StateException("outbox job " + id + " is " + job.state() + "; only a reservation is released");
        }
        if (!tx.release(job.dot())) {
            advance(id, State.ABANDONED, detail);
            return;
        }
        try (PreparedStatement p = tx.connection().prepareStatement("DELETE FROM outbox WHERE id = ?")) {
            p.setLong(1, id);
            p.executeUpdate();
        }
    }

    public Job advance(long id, State next, String detail) throws SQLException {
        Job job = get(id).orElseThrow(() -> new StateException("outbox job " + id + " does not exist"));
        if (!job.state().canAdvanceTo(next)) {
            throw new StateException("outbox job " + id + " cannot go from " + job.state() + " to " + next);
        }
        try (PreparedStatement p = tx.connection()
                .prepareStatement(
                        "UPDATE outbox SET state = ?, detail = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?")) {
            p.setString(1, next.name());
            p.setString(2, detail);
            p.setLong(3, id);
            p.executeUpdate();
        }
        return new Job(id, job.dot(), next, detail, job.createdAt());
    }

    public Optional<Job> get(long id) throws SQLException {
        try (PreparedStatement p = tx.connection()
                .prepareStatement("SELECT id, actor_id, seq, state, detail, created_at FROM outbox WHERE id = ?")) {
            p.setLong(1, id);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    /** Jobs that still need work after a restart, oldest first. */
    public List<Job> unfinished() throws SQLException {
        List<Job> jobs = new ArrayList<>();
        try (PreparedStatement p = tx.connection()
                        .prepareStatement(
                                "SELECT id, actor_id, seq, state, detail, created_at FROM outbox WHERE state NOT IN ('PUBLISHED', 'LOCAL_COMMITTED', 'ABANDONED', 'QUARANTINED') ORDER BY id");
                ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                jobs.add(read(rs));
            }
        }
        return jobs;
    }

    private static Job read(ResultSet rs) throws SQLException {
        return new Job(
                rs.getLong(1),
                new Dot(new ActorId(rs.getString(2)), rs.getLong(3)),
                State.valueOf(rs.getString(4)),
                rs.getString(5),
                rs.getTimestamp(6).toInstant());
    }
}
