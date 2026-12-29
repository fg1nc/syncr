package io.fginc.syncr.state.h2;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

/**
 * Applies the numbered SQL scripts under {@code db/migration} in order, recording
 * each {@code schema_version} row after its script succeeds. H2 DDL commits
 * implicitly: a failed or interrupted script may leave schema changes without a
 * version row. Rollback does not undo those changes, and blind replay can fail.
 * Preserve the failed database for diagnosis and restore a consistent pre-migration
 * backup or repair it explicitly before retrying. Rerunning a successfully migrated
 * up-to-date database changes nothing.
 */
public final class Migrator {

    /** Ordered scripts; the index plus one is the schema version they produce. */
    static final List<String> SCRIPTS = List.of(
            "V1__identity_and_history.sql",
            "V2__local_state.sql",
            "V3__remote_commits_and_manifests.sql",
            "V4__gc_candidates.sql",
            "V5__retained_peer_history.sql",
            "V6__peer_progress.sql",
            "V7__peer_history.sql",
            "V8__backend_delivery.sql",
            "V9__collision_names.sql",
            "V10__directory_index.sql",
            "V11__actor_signing_key.sql",
            "V12__author_history.sql");

    public static final int LATEST = SCRIPTS.size();

    /** The first schema whose device rows carry the key that signs their records. */
    private static final int SIGNED_IDENTITY = 11;

    private Migrator() {}

    /** Inspects the version without creating tables or changing connection state. */
    public static int currentVersion(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            boolean hasTables = false;
            boolean hasHistory = false;
            try (ResultSet tables =
                    s.executeQuery("SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = 'PUBLIC'")) {
                while (tables.next()) {
                    hasTables = true;
                    hasHistory |= "SCHEMA_VERSION".equals(tables.getString(1));
                }
            }
            if (!hasHistory) {
                if (hasTables) {
                    throw invalidHistory("tables exist without schema_version");
                }
                return 0;
            }
            int current;
            try (ResultSet rs = s.executeQuery("SELECT COALESCE(MAX(version), 0) FROM schema_version")) {
                rs.next();
                current = rs.getInt(1);
            }
            // Keep the newer-format diagnostic even if a future release adds
            // history fields or scripts this release cannot interpret.
            requireSupported(current, LATEST);
            int expected = 1;
            try (ResultSet rows = s.executeQuery("SELECT version, script FROM schema_version ORDER BY version")) {
                while (rows.next()) {
                    int version = rows.getInt(1);
                    if (version != expected
                            || version > LATEST
                            || !SCRIPTS.get(version - 1).equals(rows.getString(2))) {
                        throw invalidHistory("expected migration " + expected + " but found version " + version);
                    }
                    expected++;
                }
            }
            if (expected == 1) {
                throw invalidHistory("schema_version is empty");
            }
            return current;
        }
    }

    /**
     * Refuses a state set up before devices had a key: its actor identifier belongs to no key, so
     * nothing it wrote or would write can be attributed. Reads only.
     */
    static void requireSignedIdentity(Connection c, int current) throws SQLException {
        if (current == 0 || current >= SIGNED_IDENTITY) return;
        try (Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT 1 FROM device FETCH FIRST 1 ROW ONLY")) {
            if (rs.next()) {
                throw new StateException("this folder was set up by a version of syncr that did not sign its history;"
                        + " nothing was changed; to set it up again with a new repository, move its .syncr directory"
                        + " out of the folder, then run syncr init");
            }
        }
    }

    private static StateException invalidHistory(String detail) {
        return new StateException("invalid database migration history: " + detail + "; refusing to write");
    }

    /** Brings the database to {@code target}; returns the number of scripts applied. */
    public static int migrate(Connection c, int target) throws SQLException {
        if (target < 0 || target > LATEST) {
            throw new IllegalArgumentException("unknown schema version " + target);
        }
        int current = currentVersion(c);
        requireSupported(current, target);
        if (current == target) {
            return 0;
        }
        boolean autoCommit = c.getAutoCommit();
        c.setAutoCommit(false);
        int applied = 0;
        try {
            if (current == 0) {
                try (Statement s = c.createStatement()) {
                    s.execute("CREATE TABLE IF NOT EXISTS schema_version ("
                            + "version INT PRIMARY KEY, script VARCHAR(256) NOT NULL, "
                            + "applied_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)");
                }
            }
            for (int version = current + 1; version <= target; version++) {
                String script = SCRIPTS.get(version - 1);
                try (Statement s = c.createStatement()) {
                    s.execute(read(script));
                }
                try (PreparedStatement p =
                        c.prepareStatement("INSERT INTO schema_version (version, script) VALUES (?, ?)")) {
                    p.setInt(1, version);
                    p.setString(2, script);
                    p.executeUpdate();
                }
                c.commit();
                applied++;
            }
            return applied;
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(autoCommit);
        }
    }

    static void requireSupported(int current, int target) {
        if (current > target) {
            throw new StateException("database schema " + current + " is newer than supported " + target
                    + "; refusing to write; use a syncr release supporting this schema");
        }
        if (current < 0) {
            throw new StateException("invalid database schema " + current + "; refusing to write");
        }
    }

    private static String read(String script) {
        String resource = "/db/migration/" + script;
        try (InputStream in = Migrator.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new StateException("missing migration " + resource);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new StateException("cannot read migration " + resource, e);
        }
    }
}
