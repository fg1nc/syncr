package io.fginc.syncr.state.h2;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Unreferenced objects and when this client first saw them unreferenced (SYN-028). */
public final class GcCandidates {

    /** A stored object's namespace and name; the state module does not depend on the storage SPI. */
    public record Key(String namespace, String name) {}

    private final Connection c;

    GcCandidates(Connection c) {
        this.c = c;
    }

    public Map<Key, Instant> all() throws SQLException {
        Map<Key, Instant> out = new LinkedHashMap<>();
        try (PreparedStatement p = c.prepareStatement("SELECT namespace, name, first_seen FROM gc_candidate");
                ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                out.put(
                        new Key(rs.getString(1), rs.getString(2)),
                        rs.getTimestamp(3).toInstant());
            }
        }
        return out;
    }

    /** Records a candidate the first time it is seen; a known one keeps its first sighting. */
    public void noticed(Key key, Instant now) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "MERGE INTO gc_candidate (namespace, name, first_seen) KEY (namespace, name) "
                        + "SELECT ?, ?, COALESCE((SELECT first_seen FROM gc_candidate WHERE namespace = ? AND name = ?), ?)")) {
            p.setString(1, key.namespace());
            p.setString(2, key.name());
            p.setString(3, key.namespace());
            p.setString(4, key.name());
            p.setTimestamp(5, java.sql.Timestamp.from(now));
            p.executeUpdate();
        }
    }

    /** Drops every candidate not in {@code stillCandidates}: it became referenced again or is gone. */
    public void retainOnly(Set<Key> stillCandidates) throws SQLException {
        for (Key key : all().keySet()) {
            if (!stillCandidates.contains(key)) {
                forget(key);
            }
        }
    }

    public void forget(Key key) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("DELETE FROM gc_candidate WHERE namespace = ? AND name = ?")) {
            p.setString(1, key.namespace());
            p.setString(2, key.name());
            p.executeUpdate();
        }
    }
}
