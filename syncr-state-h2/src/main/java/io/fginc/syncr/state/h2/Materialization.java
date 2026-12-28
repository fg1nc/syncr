package io.fginc.syncr.state.h2;

import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.VersionId;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Observed versus applied state per path (LOCAL-STATE.md, "Observed, applied
 * and published are different"). What the scanner sees and what the last apply
 * wrote are separate columns; a path is dirty when they disagree, and only the
 * applied version is ever a parent for a local edit (INV-03).
 */
public final class Materialization {

    public record Row(
            RepositoryPath path,
            VersionId appliedVersion,
            String appliedDigest,
            String observedDigest,
            Long observedSize,
            Long observedMtime) {

        /** The local bytes differ from what was last applied, or nothing was ever applied. */
        public boolean isDirty() {
            return observedDigest != null && !observedDigest.equals(appliedDigest);
        }
    }

    private final Connection c;

    Materialization(Connection c) {
        this.c = c;
    }

    public void recordApplied(RepositoryPath path, VersionId version, String digest) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "MERGE INTO local_materialization (path, applied_version_id, applied_digest, updated_at) KEY (path) VALUES (?, ?, ?, CURRENT_TIMESTAMP)")) {
            p.setString(1, path.value());
            p.setString(2, version.value());
            p.setString(3, digest);
            p.executeUpdate();
        }
    }

    public void recordObserved(RepositoryPath path, String digest, long size, long mtime) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "MERGE INTO local_materialization (path, observed_digest, observed_size, observed_mtime, updated_at) KEY (path) VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)")) {
            p.setString(1, path.value());
            p.setString(2, digest);
            p.setLong(3, size);
            p.setLong(4, mtime);
            p.executeUpdate();
        }
    }

    /** Drops what is known about {@code path} and everything below it, as if it had never been applied. */
    public int forget(RepositoryPath path) throws SQLException {
        String below = path.value() + "/";
        try (PreparedStatement p =
                c.prepareStatement("DELETE FROM local_materialization WHERE path = ? OR LEFT(path, ?) = ?")) {
            p.setString(1, path.value());
            p.setInt(2, below.length());
            p.setString(3, below);
            return p.executeUpdate();
        }
    }

    public Optional<Row> get(RepositoryPath path) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT path, applied_version_id, applied_digest, observed_digest, observed_size, observed_mtime FROM local_materialization WHERE path = ?")) {
            p.setString(1, path.value());
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    Map<RepositoryPath, Row> directory(String prefix) throws SQLException {
        Map<RepositoryPath, Row> rows = new HashMap<>();
        try (PreparedStatement p = c.prepareStatement(
                "SELECT path, applied_version_id, applied_digest, observed_digest, observed_size, observed_mtime "
                        + "FROM local_materialization WHERE path IN (SELECT path FROM version WHERE parent_directory = ?)")) {
            p.setString(1, prefix);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    Row row = read(rs);
                    rows.put(row.path(), row);
                }
            }
        }
        return rows;
    }

    Map<RepositoryPath, Row> all() throws SQLException {
        Map<RepositoryPath, Row> rows = new HashMap<>();
        try (PreparedStatement p = c.prepareStatement(
                        "SELECT path, applied_version_id, applied_digest, observed_digest, observed_size, observed_mtime FROM local_materialization");
                ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                Row row = read(rs);
                rows.put(row.path(), row);
            }
        }
        return rows;
    }

    /** Paths whose observed bytes differ from the applied ones: candidates for capture, never for deletion. */
    public List<Row> dirty() throws SQLException {
        List<Row> rows = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement(
                        "SELECT path, applied_version_id, applied_digest, observed_digest, observed_size, observed_mtime FROM local_materialization "
                                + "WHERE observed_digest IS NOT NULL AND (applied_digest IS NULL OR observed_digest <> applied_digest) ORDER BY path");
                ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                rows.add(read(rs));
            }
        }
        return rows;
    }

    private static Row read(ResultSet rs) throws SQLException {
        String applied = rs.getString(2);
        long size = rs.getLong(5);
        Long observedSize = rs.wasNull() ? null : size;
        long mtime = rs.getLong(6);
        Long observedMtime = rs.wasNull() ? null : mtime;
        return new Row(
                new RepositoryPath(rs.getString(1)),
                applied == null ? null : new VersionId(applied),
                rs.getString(3),
                rs.getString(4),
                observedSize,
                observedMtime);
    }
}
