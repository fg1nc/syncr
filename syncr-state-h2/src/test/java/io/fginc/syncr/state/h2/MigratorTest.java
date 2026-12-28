package io.fginc.syncr.state.h2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MigratorTest {

    @TempDir
    Path dir;

    private Connection connect() throws SQLException {
        return DriverManager.getConnection("jdbc:h2:file:" + dir.resolve("m").toAbsolutePath(), "sa", "");
    }

    @Test
    void freshDatabaseReachesTheLatestVersionAndRerunsAreNoOps() throws Exception {
        try (Connection c = connect()) {
            assertEquals(0, Migrator.currentVersion(c));
            assertEquals(Migrator.LATEST, Migrator.migrate(c, Migrator.LATEST));
            assertEquals(Migrator.LATEST, Migrator.currentVersion(c));
            assertEquals(0, Migrator.migrate(c, Migrator.LATEST));
        }
    }

    @Test
    void upgradingVersionNineIndexesExistingChildrenAndPreservesClocks() throws Exception {
        try (Connection c = connect();
                Statement s = c.createStatement()) {
            Migrator.migrate(c, 9);
            s.execute("INSERT INTO version(id, path, kind, actor_id, seq, attributes) "
                    + "VALUES ('v', 'nested/dir/item', 'DIRECTORY', 'a', 1, '')");
            s.execute("INSERT INTO version_clock VALUES ('v', 'a', 1)");
            Migrator.migrate(c, 10);
            try (ResultSet rs = s.executeQuery("SELECT v.parent_directory FROM version v "
                    + "JOIN version_clock k ON k.version_id=v.id WHERE k.counter=1")) {
                rs.next();
                assertEquals("nested/dir/", rs.getString(1));
            }
        }
    }

    @Test
    void migratingForwardPreservesExistingRows() throws Exception {
        try (Connection c = connect()) {
            Migrator.migrate(c, 1);
            try (Statement s = c.createStatement()) {
                s.execute("INSERT INTO device (actor_id, nonce, last_reserved_seq) VALUES ('a', 'n', 41)");
            }
        }
        try (Connection c = connect()) {
            assertEquals(1, Migrator.currentVersion(c));
            assertEquals(Migrator.LATEST - 1, Migrator.migrate(c, Migrator.LATEST));
            try (Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery("SELECT last_reserved_seq FROM device WHERE actor_id = 'a'")) {
                rs.next();
                assertEquals(41, rs.getLong(1));
            }
            try (Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM local_materialization")) {
                rs.next();
                assertEquals(0, rs.getLong(1), "version 2 tables exist");
            }
        }
    }

    @Test
    void aNewerSchemaThanSupportedIsRefusedWithoutWriting() throws Exception {
        try (Connection c = connect()) {
            Migrator.migrate(c, Migrator.LATEST);
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.execute("INSERT INTO schema_version (version, script) VALUES (" + (Migrator.LATEST + 1)
                        + ", 'future')");
            }
            assertThrows(StateException.class, () -> Migrator.migrate(c, Migrator.LATEST));
            assertFalse(c.getAutoCommit());
            c.rollback();
            assertEquals(Migrator.LATEST, Migrator.currentVersion(c), "refusal never commits the caller's writes");
        }
    }

    @Test
    void schemaFourBackendHistorySurvivesRetainedCatalogMigration() throws Exception {
        try (Connection c = connect()) {
            Migrator.migrate(c, 4);
            try (Statement s = c.createStatement()) {
                s.execute("INSERT INTO device(actor_id,nonce,last_reserved_seq) VALUES ('existing','nonce',42)");
                s.execute(
                        "INSERT INTO outbox(actor_id,seq,state,detail) VALUES ('existing',42,'PUBLISHED','backend verified')");
            }
            assertEquals(1, Migrator.migrate(c, 5));
            try (Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery(
                            "SELECT d.last_reserved_seq,o.state,o.detail FROM device d JOIN outbox o ON d.actor_id=o.actor_id")) {
                rs.next();
                assertEquals(42, rs.getLong(1));
                assertEquals("PUBLISHED", rs.getString(2));
                assertEquals("backend verified", rs.getString(3));
            }
            try (Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM retained_root")) {
                rs.next();
                assertEquals(0, rs.getLong(1));
            }
        }
    }

    @Test
    void inspectingAnUninitializedDatabaseDoesNotCreateTheVersionTable() throws Exception {
        try (Connection c = connect()) {
            assertEquals(0, Migrator.currentVersion(c));
            try (Statement statement = c.createStatement();
                    ResultSet tables = statement.executeQuery("SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES "
                            + "WHERE TABLE_SCHEMA = 'PUBLIC' AND TABLE_NAME = 'SCHEMA_VERSION'")) {
                assertFalse(tables.next());
            }
        }
    }

    @Test
    void missingOrEmptyHistoryWithExistingTablesIsNotTreatedAsAFreshDatabase() throws Exception {
        try (Connection c = connect()) {
            try (Statement statement = c.createStatement()) {
                statement.execute("CREATE TABLE existing_data (payload INT)");
            }
            assertThrows(StateException.class, () -> Migrator.currentVersion(c));
            assertThrows(StateException.class, () -> Migrator.migrate(c, Migrator.LATEST));
            try (Statement statement = c.createStatement()) {
                statement.execute("CREATE TABLE schema_version (version INT PRIMARY KEY, script VARCHAR(256))");
            }
            assertThrows(StateException.class, () -> Migrator.currentVersion(c));
            assertThrows(StateException.class, () -> Migrator.migrate(c, Migrator.LATEST));
        }
    }
}
