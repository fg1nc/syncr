package io.fginc.syncr.state.h2;

import io.fginc.syncr.model.ActorId;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Every commit this client knows about, per actor and sequence, with the
 * state of its ingestion (STATE-MACHINES.md section 2, commit machine) and
 * the hash of its wire bytes, which is what author chains link.
 */
public final class CommitLog {

    public enum State {
        /** Name seen in a listing; the object is not readable yet. */
        DISCOVERED,
        /** Authenticated, but a predecessor or a dependency is missing. */
        PENDING,
        /** Versions indexed. */
        INDEXED,
        /** Refused: authentication, chain fork, dot mismatch or changed bytes. */
        INVALID
    }

    /**
     * The detail of a PENDING commit, or of an announced one, that needs a newer version of syncr.
     * While one is recorded this device writes nothing to the repository; the entry is tried again
     * at every discovery and indexed once the version can read it.
     */
    public static final String NEEDS_UPDATE = "written by a newer version of syncr; update syncr on this device";

    public record Entry(ActorId actor, long seq, Optional<String> wireHash, State state, String detail) {}

    private final Connection c;

    CommitLog(Connection c) {
        this.c = c;
    }

    public void record(ActorId actor, long seq, Optional<String> wireHash, State state, String detail)
            throws SQLException {
        try (PreparedStatement p =
                c.prepareStatement("MERGE INTO remote_commit (actor_id, seq, wire_hash, state, detail, updated_at) "
                        + "KEY (actor_id, seq) VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)")) {
            p.setString(1, actor.value());
            p.setLong(2, seq);
            p.setString(3, wireHash.orElse(null));
            p.setString(4, state.name());
            p.setString(5, detail);
            p.executeUpdate();
        }
    }

    public Optional<Entry> get(ActorId actor, long seq) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT actor_id, seq, wire_hash, state, detail FROM remote_commit WHERE actor_id = ? AND seq = ?")) {
            p.setString(1, actor.value());
            p.setLong(2, seq);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    /** The indexed commit of an actor whose wire hash is {@code hash}, if any. */
    public Optional<Entry> indexedByHash(ActorId actor, String hash) throws SQLException {
        try (PreparedStatement p =
                c.prepareStatement("SELECT actor_id, seq, wire_hash, state, detail FROM remote_commit "
                        + "WHERE actor_id = ? AND wire_hash = ? AND state = 'INDEXED'")) {
            p.setString(1, actor.value());
            p.setString(2, hash);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    /** Includes pending and invalid entries, just like scanning the entire log. */
    Map<ActorId, Long> latestSequences() throws SQLException {
        Map<ActorId, Long> latest = new TreeMap<>();
        try (PreparedStatement p =
                        c.prepareStatement("SELECT actor_id, MAX(seq) FROM remote_commit GROUP BY actor_id");
                ResultSet rs = p.executeQuery()) {
            while (rs.next()) latest.put(new ActorId(rs.getString(1)), rs.getLong(2));
        }
        return latest;
    }

    public List<Entry> byActor(ActorId actor) throws SQLException {
        List<Entry> out = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement(
                "SELECT actor_id, seq, wire_hash, state, detail FROM remote_commit WHERE actor_id = ? ORDER BY seq")) {
            p.setString(1, actor.value());
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    out.add(read(rs));
                }
            }
        }
        return out;
    }

    /** One conflicting indexed author branch, without loading the actor's history. */
    public Optional<Entry> sibling(ActorId actor, long sequence, String chainDetail) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT actor_id, seq, wire_hash, state, detail FROM remote_commit "
                        + "WHERE actor_id = ? AND seq <> ? AND state = 'INDEXED' AND detail = ? FETCH FIRST 1 ROW ONLY")) {
            p.setString(1, actor.value());
            p.setLong(2, sequence);
            p.setString(3, chainDetail);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    public List<Entry> all() throws SQLException {
        List<Entry> out = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement(
                        "SELECT actor_id, seq, wire_hash, state, detail FROM remote_commit ORDER BY actor_id, seq");
                ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                out.add(read(rs));
            }
        }
        return out;
    }

    /** True while a commit of this repository needs a newer version of syncr. */
    boolean needsUpdate() throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT 1 WHERE EXISTS "
                + "(SELECT 1 FROM remote_commit WHERE state = 'PENDING' AND detail = ?) OR EXISTS "
                + "(SELECT 1 FROM peer_history_root WHERE state = 'PENDING_DEPENDENCIES' AND detail = ?)")) {
            p.setString(1, NEEDS_UPDATE);
            p.setString(2, NEEDS_UPDATE);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Every known commit whose versions are not indexed, whatever keeps it out. */
    List<Entry> notIndexed() throws SQLException {
        List<Entry> out = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement("SELECT actor_id, seq, wire_hash, state, detail "
                        + "FROM remote_commit WHERE state <> 'INDEXED' ORDER BY actor_id, seq");
                ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                out.add(read(rs));
            }
        }
        return out;
    }

    /** A commit another device listed. {@code state} and {@code detail} are those of its transfer. */
    public record Announced(ActorId actor, long seq, String wireHash, String state, Optional<String> detail) {}

    /** Every listed commit whose versions are not indexed, from whichever destination they could still come. */
    List<Announced> announcedNotIndexed() throws SQLException {
        List<Announced> out = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement("SELECT h.actor_id, h.seq, h.wire_hash, h.state, h.detail "
                        + "FROM peer_history_root h WHERE h.namespace LIKE 'commits/%' AND NOT EXISTS "
                        + "(SELECT 1 FROM remote_commit c WHERE c.actor_id = h.actor_id AND c.seq = h.seq "
                        + "AND c.state = 'INDEXED') ORDER BY h.actor_id, h.seq");
                ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                out.add(new Announced(
                        new ActorId(rs.getString(1)),
                        rs.getLong(2),
                        rs.getString(3),
                        rs.getString(4),
                        Optional.ofNullable(rs.getString(5))));
            }
        }
        return out;
    }

    /** True while some device's list of commits has been read in part only. */
    boolean listingUnfinished() throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                        "SELECT 1 FROM peer_cursor WHERE through_offset > after_offset FETCH FIRST 1 ROW ONLY");
                ResultSet rs = p.executeQuery()) {
            return rs.next();
        }
    }

    private static Entry read(ResultSet rs) throws SQLException {
        return new Entry(
                new ActorId(rs.getString(1)),
                rs.getLong(2),
                Optional.ofNullable(rs.getString(3)),
                State.valueOf(rs.getString(4)),
                rs.getString(5));
    }
}
