package io.fginc.syncr.state.h2;

import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.VersionId;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Which concurrent version a generated artifact stands for (NS-10). The
 * mapping is what lets an edit of a conflict copy descend from the right
 * version, and what lets resolution clean the copies up.
 */
public final class ConflictRepository {

    public enum State {
        OPEN,
        RESOLVED
    }

    /** {@code artifactPath} is null for siblings without a copy on disk (tombstones). */
    public record Row(RepositoryPath path, VersionId version, String artifactPath, State state) {}

    private final Connection c;

    ConflictRepository(Connection c) {
        this.c = c;
    }

    public void record(RepositoryPath path, VersionId version, String artifactPath, State state) throws SQLException {
        try (PreparedStatement p =
                c.prepareStatement("MERGE INTO conflict (path, version_id, artifact_path, resolution_state) "
                        + "KEY (path, version_id) VALUES (?, ?, ?, ?)")) {
            p.setString(1, path.value());
            p.setString(2, version.value());
            p.setString(3, artifactPath);
            p.setString(4, state.name());
            p.executeUpdate();
        }
    }

    public List<Row> byPath(RepositoryPath path) throws SQLException {
        List<Row> out = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement(
                "SELECT path, version_id, artifact_path, resolution_state FROM conflict WHERE path = ? ORDER BY version_id")) {
            p.setString(1, path.value());
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    out.add(read(rs));
                }
            }
        }
        return out;
    }

    /** The open row whose artifact is at {@code artifactPath}, if any. */
    public Optional<Row> openByArtifact(String artifactPath) throws SQLException {
        try (PreparedStatement p =
                c.prepareStatement("SELECT path, version_id, artifact_path, resolution_state FROM conflict "
                        + "WHERE artifact_path = ? AND resolution_state = 'OPEN'")) {
            p.setString(1, artifactPath);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    /** The open row for {@code version}, if it stands for a conflict copy or a sibling without one. */
    public Optional<Row> openByVersion(VersionId version) throws SQLException {
        try (PreparedStatement p =
                c.prepareStatement("SELECT path, version_id, artifact_path, resolution_state FROM conflict "
                        + "WHERE version_id = ? AND resolution_state = 'OPEN'")) {
            p.setString(1, version.value());
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    public List<Row> open() throws SQLException {
        List<Row> out = new ArrayList<>();
        try (PreparedStatement p =
                        c.prepareStatement("SELECT path, version_id, artifact_path, resolution_state FROM conflict "
                                + "WHERE resolution_state = 'OPEN' ORDER BY path, version_id");
                ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                out.add(read(rs));
            }
        }
        return out;
    }

    private static Row read(ResultSet rs) throws SQLException {
        return new Row(
                new RepositoryPath(rs.getString(1)),
                new VersionId(rs.getString(2)),
                rs.getString(3),
                State.valueOf(rs.getString(4)));
    }
}
