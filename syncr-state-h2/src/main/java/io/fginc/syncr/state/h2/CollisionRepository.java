package io.fginc.syncr.state.h2;

import io.fginc.syncr.model.RepositoryPath;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * The name on disk of every path that could not have its own (NS-03, NS-10).
 * A rename is two steps, {@link #start} before the file moves and
 * {@link #place} or {@link #clear} after, so a crash between them is
 * recognisable from the row and the directory.
 */
public final class CollisionRepository {

    /**
     * @param name the generated last segment, or null for the path's own name
     * @param next where a started rename leads, in the same terms; meaningful only when {@code moving}
     */
    public record Row(RepositoryPath path, String name, String next, boolean moving) {}

    private final Connection c;

    CollisionRepository(Connection c) {
        this.c = c;
    }

    /** The path is at {@code name}. */
    public void place(RepositoryPath path, String name) throws SQLException {
        write(path, name, null, false);
    }

    /** The path is about to be renamed from {@code name} to {@code next}; null means its own name. */
    public void start(RepositoryPath path, String name, String next) throws SQLException {
        write(path, name, next, true);
    }

    /** The path has its own name again. */
    public void clear(RepositoryPath path) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("DELETE FROM collision WHERE path = ?")) {
            p.setString(1, path.value());
            p.executeUpdate();
        }
    }

    public List<Row> all() throws SQLException {
        List<Row> out = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement("SELECT path, name, next_name, moving FROM collision");
                ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                out.add(new Row(
                        new RepositoryPath(rs.getString(1)), rs.getString(2), rs.getString(3), rs.getBoolean(4)));
            }
        }
        return out;
    }

    private void write(RepositoryPath path, String name, String next, boolean moving) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "MERGE INTO collision (path, name, next_name, moving, updated_at) KEY (path) VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)")) {
            p.setString(1, path.value());
            p.setString(2, name);
            p.setString(3, next);
            p.setBoolean(4, moving);
            p.executeUpdate();
        }
    }
}
