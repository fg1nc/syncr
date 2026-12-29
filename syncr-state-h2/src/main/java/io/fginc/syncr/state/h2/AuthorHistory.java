package io.fginc.syncr.state.h2;

import io.fginc.syncr.model.ActorId;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

/** What this device remembers of each author's history beyond its single commits. */
public final class AuthorHistory {

    /** The latest checkpoint of an author: its number, the last commit it covers and the hash of its wire object. */
    public record Checkpoint(long number, long lastSeq, String wireHash) {}

    /**
     * {@code ownObjectsFrom} is the first commit from which the author uses only objects it uploaded; empty
     * while every known commit comes from syncr 0.4.
     */
    public record Entry(Optional<Long> ownObjectsFrom, Optional<Checkpoint> checkpoint) {
        static final Entry NONE = new Entry(Optional.empty(), Optional.empty());
    }

    private final Connection c;

    AuthorHistory(Connection c) {
        this.c = c;
    }

    public Entry get(ActorId actor) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT own_objects_from, checkpoint_number, checkpoint_seq, "
                + "checkpoint_hash FROM author_history WHERE actor_id = ?")) {
            p.setString(1, actor.value());
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    return Entry.NONE;
                }
                Optional<Long> from = Optional.ofNullable(rs.getObject(1, Long.class));
                Optional<Long> number = Optional.ofNullable(rs.getObject(2, Long.class));
                return new Entry(
                        from,
                        number.isEmpty()
                                ? Optional.empty()
                                : Optional.of(new Checkpoint(number.get(), rs.getLong(3), rs.getString(4))));
            }
        }
    }

    /** Remembers the first such commit; a later one changes nothing. */
    public void ownObjectsFrom(ActorId actor, long sequence) throws SQLException {
        if (get(actor).ownObjectsFrom().filter(from -> from <= sequence).isPresent()) {
            return;
        }
        try (PreparedStatement p = c.prepareStatement(
                "MERGE INTO author_history (actor_id, own_objects_from) KEY (actor_id) VALUES (?, ?)")) {
            p.setString(1, actor.value());
            p.setLong(2, sequence);
            p.executeUpdate();
        }
    }

    public void checkpoint(ActorId actor, Checkpoint checkpoint) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("MERGE INTO author_history (actor_id, checkpoint_number, "
                + "checkpoint_seq, checkpoint_hash) KEY (actor_id) VALUES (?, ?, ?, ?)")) {
            p.setString(1, actor.value());
            p.setLong(2, checkpoint.number());
            p.setLong(3, checkpoint.lastSeq());
            p.setString(4, checkpoint.wireHash());
            p.executeUpdate();
        }
    }
}
