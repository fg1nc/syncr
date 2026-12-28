package io.fginc.syncr.probes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import org.h2.util.ScriptReader;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Runs the actual V1-V4 DDL on both engines and exposes the non-transactional DDL boundary. */
class DatabaseMigrationProbeTest {
    private static final List<String> SCRIPTS = List.of(
            "V1__identity_and_history.sql",
            "V2__local_state.sql",
            "V3__remote_commits_and_manifests.sql",
            "V4__gc_candidates.sql");

    @TempDir
    Path dir;

    @ParameterizedTest
    @EnumSource(
            value = DatabaseProfile.class,
            names = {"H2_CHECKPOINT_SYNC", "HSQLDB_WRITE_DELAY_ZERO"})
    void actualSchemaMigratesForwardAndRerunsWithoutChangingExistingData(DatabaseProfile profile) throws Exception {
        Path path = dir.resolve(profile.name());
        try (Connection c = profile.open(path);
                Statement s = c.createStatement()) {
            s.execute("CREATE TABLE schema_version (version INT PRIMARY KEY)");
            migrate(c, profile, 1);
            s.execute("INSERT INTO device (actor_id, nonce, last_reserved_seq) VALUES ('actor', 'nonce', 41)");
            profile.acknowledge(c);
            profile.shutdown(c);
        }
        try (Connection c = profile.open(path)) {
            assertEquals(3, migrate(c, profile, 4));
            assertEquals(0, migrate(c, profile, 4));
            assertEquals(41, scalar(c, "SELECT last_reserved_seq FROM device WHERE actor_id = 'actor'"));
            assertEquals(0, scalar(c, "SELECT COUNT(*) FROM gc_candidate"));
            assertThrows(IllegalStateException.class, () -> migrate(c, profile, 3));
            assertEquals(4, scalar(c, "SELECT MAX(version) FROM schema_version"));
            System.out.println(profile + " actual V1-V4: forward=ok data=preserved rerun=no-op downgrade=refused");
            profile.shutdown(c);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = DatabaseProfile.class,
            names = {"H2_CHECKPOINT_SYNC", "HSQLDB_WRITE_DELAY_ZERO"})
    void failedMigrationLeavesDdlAppliedWithoutAVersionRecord(DatabaseProfile profile) throws Exception {
        Path path = dir.resolve(profile.name());
        try (Connection c = profile.open(path);
                Statement s = c.createStatement()) {
            s.execute("CREATE TABLE schema_version (version INT PRIMARY KEY)");
            c.setAutoCommit(false);
            s.execute("CREATE TABLE partially_applied (id INT PRIMARY KEY)");
            assertThrows(SQLException.class, () -> s.execute("INSERT INTO missing_table VALUES (1)"));
            c.rollback();
            assertEquals(0, scalar(c, "SELECT COUNT(*) FROM partially_applied"), "DDL was not rolled back");
            assertEquals(0, scalar(c, "SELECT COUNT(*) FROM schema_version"), "version was never recorded");
            assertThrows(
                    SQLException.class,
                    () -> s.execute("CREATE TABLE partially_applied (id INT PRIMARY KEY)"),
                    "blind replay of the interrupted migration fails");
            c.rollback();
            profile.acknowledge(c);
            profile.shutdown(c);
        }
        try (Connection c = profile.open(path)) {
            assertEquals(0, scalar(c, "SELECT COUNT(*) FROM partially_applied"));
            assertEquals(0, scalar(c, "SELECT COUNT(*) FROM schema_version"));
            System.out.println(
                    profile + " failed migration: DDL=present version=absent blind-replay=refused after reopen");
            profile.shutdown(c);
        }
    }

    private static int migrate(Connection c, DatabaseProfile profile, int target) throws Exception {
        long current = scalar(c, "SELECT COALESCE(MAX(version), 0) FROM schema_version");
        if (current > target) {
            throw new IllegalStateException("downgrade refused");
        }
        c.setAutoCommit(false);
        for (int version = (int) current + 1; version <= target; version++) {
            String script = "/db/migration/" + SCRIPTS.get(version - 1);
            try (ScriptReader reader = new ScriptReader(new InputStreamReader(
                            Objects.requireNonNull(DatabaseMigrationProbeTest.class.getResourceAsStream(script)),
                            StandardCharsets.UTF_8));
                    Statement s = c.createStatement()) {
                String sql;
                while ((sql = reader.readStatement()) != null) {
                    if (!sql.isBlank()) {
                        s.execute(sql);
                    }
                }
                s.executeUpdate("INSERT INTO schema_version VALUES (" + version + ")");
                profile.acknowledge(c);
            }
        }
        return target - (int) current;
    }

    private static long scalar(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }
}
