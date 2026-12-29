package io.fginc.syncr.state.h2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.model.ActorId;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SYN-006 acceptance: sequences, ownership, rollback detection, fresh incarnation. */
class StateStoreTest {

    @TempDir
    Path dir;

    private Path root() {
        return dir.resolve("root");
    }

    @Test
    void firstOpenAllocatesAnActorAndReopenKeepsIt() {
        ActorId first;
        try (StateStore store = StateStore.open(root())) {
            assertTrue(store.isFreshIncarnation());
            first = store.actor();
            assertEquals(0, store.lastReserved());
            assertEquals(26, first.value().length(), "actor ids are wire identifiers");
            io.fginc.syncr.crypto.Identifier.parse(first.value());
        }
        try (StateStore store = StateStore.open(root())) {
            assertFalse(store.isFreshIncarnation());
            assertEquals(first, store.actor());
        }
    }

    @Test
    void reservationsGrowAndSurviveReopen() {
        try (StateStore store = StateStore.open(root())) {
            long a = store.transaction(tx -> tx.reserve().sequence());
            long b = store.transaction(tx -> tx.reserve().sequence());
            assertEquals(1, a);
            assertEquals(2, b);
            assertEquals(2, store.lastReserved());
        }
        try (StateStore store = StateStore.open(root())) {
            assertEquals(2, store.lastReserved());
            assertEquals(3, (long) store.transaction(tx -> tx.reserve().sequence()));
        }
    }

    @Test
    void aRolledBackReservationWasNeverAcknowledgedAndIsNotCounted() {
        try (StateStore store = StateStore.open(root())) {
            assertEquals(1, (long) store.transaction(tx -> tx.reserve().sequence()));
            assertThrows(
                    IllegalStateException.class,
                    () -> store.transaction(tx -> {
                        tx.reserve();
                        throw new IllegalStateException("simulated failure before commit");
                    }));
            assertEquals(1, store.lastReserved(), "nothing was acknowledged");
            assertEquals(2, (long) store.transaction(tx -> tx.reserve().sequence()));
        }
    }

    @Test
    void aReleasedReservationIsHandedOutAgainAndSurvivesReopen() throws IOException {
        try (StateStore store = StateStore.open(root())) {
            store.transaction(tx -> tx.reserve());
            Outbox.Job job = store.transaction(tx -> tx.outbox().createIntent("x"));
            assertEquals(2, job.dot().sequence());
            store.transaction(tx -> {
                tx.outbox().release(job.id(), "nothing sent");
                return null;
            });
            assertEquals(1, store.lastReserved());
            assertTrue(store.transaction(tx -> tx.outbox().get(job.id())).isEmpty());
        }
        try (StateStore store = StateStore.open(root())) {
            assertFalse(store.isFreshIncarnation());
            assertEquals(1, store.lastReserved());
            assertEquals(
                    2,
                    store.transaction(tx -> tx.outbox().createIntent("y")).dot().sequence());
        }
    }

    @Test
    void onlyTheLatestReservationIsHandedOutAgain() {
        try (StateStore store = StateStore.open(root())) {
            Outbox.Job first = store.transaction(tx -> tx.outbox().createIntent("first"));
            Outbox.Job second = store.transaction(tx -> tx.outbox().createIntent("second"));
            store.transaction(tx -> {
                tx.outbox().release(first.id(), "nothing sent");
                return null;
            });
            assertEquals(2, store.lastReserved());
            assertEquals(
                    Outbox.State.ABANDONED,
                    store.transaction(tx -> tx.outbox().get(first.id()))
                            .orElseThrow()
                            .state());
            store.transaction(tx -> tx.outbox().advance(second.id(), Outbox.State.READY, "frozen"));
            assertThrows(
                    StateException.class,
                    () -> store.transaction(tx -> {
                        tx.outbox().release(second.id(), "too late");
                        return null;
                    }));
            assertEquals(2, store.lastReserved(), "a frozen publication keeps its sequence");
        }
    }

    /** The marker goes down first, so a kill before the database commit leaves it behind and not ahead. */
    @Test
    void aReleaseInterruptedBeforeItsCommitKeepsTheActor() throws IOException {
        ActorId actor;
        try (StateStore store = StateStore.open(root())) {
            actor = store.actor();
            store.transaction(tx -> tx.reserve());
            store.transaction(tx -> tx.reserve());
        }
        IncarnationMarker.State marker = IncarnationMarker.read(root()).orElseThrow();
        assertEquals(2, marker.floor());
        IncarnationMarker.write(root(), new IncarnationMarker.State(marker.actor(), marker.nonce(), 1));
        try (StateStore store = StateStore.open(root())) {
            assertEquals(actor, store.actor());
            assertEquals(2, store.lastReserved());
        }
    }

    @Test
    void killedWriterNeverReusesAnAcknowledgedSequence() throws Exception {
        ChildProcess.Run run = ChildProcess.run(
                ReservationWriter.class,
                line -> line.startsWith("reserved ") && Long.parseLong(line.substring(9)) >= 500,
                root().toString());
        long lastAcknowledged = run.lines().stream()
                .filter(l -> l.startsWith("reserved "))
                .mapToLong(l -> Long.parseLong(l.substring(9)))
                .max()
                .orElseThrow();
        assertTrue(lastAcknowledged >= 500, "writer died early: " + run.lines());

        try (StateStore store = StateStore.open(root())) {
            assertFalse(store.isFreshIncarnation());
            assertTrue(
                    store.lastReserved() >= lastAcknowledged,
                    "database " + store.lastReserved() + " is behind acknowledged " + lastAcknowledged);
            long next = store.transaction(tx -> tx.reserve().sequence());
            assertTrue(next > lastAcknowledged, "next " + next + " must exceed acknowledged " + lastAcknowledged);
            List<Outbox.Job> unfinished = store.transaction(tx -> tx.outbox().unfinished());
            assertEquals(store.lastReserved() - 1, unfinished.size(), "every acknowledged intent is still there");
        }
    }

    @Test
    void aSecondProcessCannotOwnTheRoot() throws Exception {
        try (StateStore holder = StateStore.open(root())) {
            ChildProcess.Run run = ChildProcess.run(SecondOpener.class, line -> false, root().toString());
            assertFalse(
                    run.lines().stream().anyMatch(l -> l.contains(holder.actor().value())),
                    "child never got the actor");
            assertTrue(run.lines().stream().anyMatch(l -> l.startsWith("REFUSED ")), "child output: " + run.lines());
            assertEquals(0, run.exitCode());
        }
        ChildProcess.Run after = ChildProcess.run(SecondOpener.class, line -> false, root().toString());
        assertTrue(
                after.lines().stream().anyMatch(l -> l.startsWith("OWNED ")), "released after close: " + after.lines());
    }

    @Test
    void aRestoredOlderCopyIsRefusedUntilRecoveredUnderAFreshActor() throws IOException {
        ActorId original;
        try (StateStore store = StateStore.open(root())) {
            original = store.actor();
            for (int i = 0; i < 10; i++) {
                store.transaction(tx -> tx.reserve());
            }
        }
        Path backup = dir.resolve("backup");
        copyTree(root(), backup);
        try (StateStore store = StateStore.open(root())) {
            for (int i = 0; i < 10; i++) {
                store.transaction(tx -> tx.reserve());
            }
            assertEquals(20, store.lastReserved());
        }
        // "Restore from backup": the database goes back to 10 while the marker says 20.
        Files.copy(backup.resolve("state.mv.db"), root().resolve("state.mv.db"), StandardCopyOption.REPLACE_EXISTING);

        StateException.RolledBack refused =
                assertThrows(StateException.RolledBack.class, () -> StateStore.open(root()));
        assertTrue(refused.getMessage().contains("floor 20"), refused.getMessage());

        try (StateStore store = StateStore.openRecovering(root())) {
            assertTrue(store.isFreshIncarnation());
            assertNotEquals(original, store.actor());
            assertEquals(0, store.lastReserved());
            assertEquals(1, (long) store.transaction(tx -> tx.reserve().sequence()));
        }
        try (StateStore store = StateStore.open(root())) {
            assertFalse(store.isFreshIncarnation(), "the recovered incarnation is continuous from here on");
            assertNotEquals(original, store.actor());
        }
    }

    @Test
    void aDatabaseWithoutItsMarkerCannotProveContinuity() throws IOException {
        try (StateStore store = StateStore.open(root())) {
            store.transaction(tx -> tx.reserve());
        }
        Files.delete(root().resolve(IncarnationMarker.FILE_NAME));
        assertThrows(StateException.RolledBack.class, () -> StateStore.open(root()));
        try (StateStore store = StateStore.openRecovering(root())) {
            assertTrue(store.isFreshIncarnation());
        }
    }

    @Test
    void aStateFromBeforeSignedHistoryIsRefusedWithoutChangingAnything() throws Exception {
        for (int version = 1; version < 11; version++) {
            Path stateDir = Files.createDirectory(dir.resolve("v" + version));
            try (Connection connection =
                    DriverManager.getConnection("jdbc:h2:file:" + stateDir.resolve("state"), "sa", "")) {
                Migrator.migrate(connection, version);
                try (Statement statement = connection.createStatement()) {
                    statement.execute(
                            "INSERT INTO device (actor_id, nonce, last_reserved_seq) VALUES ('legacy', 'nonce', 41)");
                }
            }
            Files.writeString(stateDir.resolve(IncarnationMarker.FILE_NAME), "actor=legacy\nnonce=nonce\nfloor=41\n");
            Map<Path, byte[]> before = snapshot(stateDir);
            StateException failure = assertThrows(StateException.class, () -> StateStore.open(stateDir));
            assertTrue(failure.getMessage().contains("did not sign its history"), failure.getMessage());
            assertTrue(failure.getMessage().contains("syncr init"), failure.getMessage());
            assertThrows(StateException.class, () -> StateStore.openRecovering(stateDir));
            assertThrows(StateException.class, () -> StateStore.checkCompatibility(stateDir));
            assertUnchanged(before, snapshot(stateDir));
        }
    }

    @Test
    void theSigningKeyNamesTheActorAndSurvivesAReopen() {
        byte[] publicKey;
        try (StateStore store = StateStore.open(root())) {
            assertEquals(store.actor().value(), store.actorKey().actor().encoded());
            publicKey = store.actorKey().publicKey();
        }
        try (StateStore store = StateStore.open(root())) {
            assertArrayEquals(publicKey, store.actorKey().publicKey());
            assertEquals(store.actor().value(), store.actorKey().actor().encoded());
        }
    }

    @Test
    void aRecoveredDeviceGetsAnotherKeyAndTheRetiredOneIsErased() throws Exception {
        byte[] publicKey;
        try (StateStore store = StateStore.open(root())) {
            publicKey = store.actorKey().publicKey();
        }
        Files.delete(root().resolve(IncarnationMarker.FILE_NAME));
        try (StateStore store = StateStore.openRecovering(root())) {
            assertFalse(Arrays.equals(publicKey, store.actorKey().publicKey()));
            assertEquals(store.actor().value(), store.actorKey().actor().encoded());
        }
        try (Connection connection = DriverManager.getConnection("jdbc:h2:file:" + root().resolve("state"), "sa", "");
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT retired, signing_key FROM device ORDER BY retired")) {
            assertTrue(rows.next());
            assertFalse(rows.getBoolean(1));
            assertEquals(32, rows.getBytes(2).length);
            assertTrue(rows.next());
            assertTrue(rows.getBoolean(1));
            assertNull(rows.getBytes(2));
        }
    }

    @Test
    void anActorWhoseKeyIsMissingOrAnothersIsRefused() throws Exception {
        try (StateStore store = StateStore.open(root())) {
            store.transaction(tx -> tx.reserve());
        }
        for (String key : List.of("NULL", "X'" + "01".repeat(32) + "'")) {
            try (Connection connection =
                            DriverManager.getConnection("jdbc:h2:file:" + root().resolve("state"), "sa", "");
                    Statement statement = connection.createStatement()) {
                statement.execute("UPDATE device SET signing_key = " + key);
            }
            StateException failure = assertThrows(StateException.class, () -> StateStore.open(root()));
            assertTrue(failure.getMessage().contains("signing key"), failure.getMessage());
        }
    }

    @Test
    void failedDirectoryIndexMigrationRetainsPreDdlBackupAndRecoveryMaterial() throws Exception {
        Path state = Files.createDirectory(dir.resolve("interrupted"));
        try (Connection connection = DriverManager.getConnection("jdbc:h2:file:" + state.resolve("state"), "sa", "");
                Statement statement = connection.createStatement()) {
            Migrator.migrate(connection, 9);
            // Force V10's second statement to fail after H2 commits the first ALTER.
            statement.execute("CREATE INDEX version_by_directory ON version(path)");
        }
        String marker = "actor=legacy\nnonce=nonce\nfloor=41\n";
        Files.writeString(state.resolve(IncarnationMarker.FILE_NAME), marker);
        Files.writeString(state.resolve("config.properties"), "providerId=filesystem\n");
        Files.writeString(state.resolve("recovery-kit"), "disposable");
        StateException failure = assertThrows(StateException.class, () -> StateStore.open(state));
        assertTrue(failure.getCause().getMessage().contains("VERSION_BY_DIRECTORY"));
        assertEquals("disposable", Files.readString(state.resolve("recovery-kit")));
        assertEquals(marker, Files.readString(state.resolve(IncarnationMarker.FILE_NAME)));
        Path backup;
        try (Stream<Path> files = Files.list(state)) {
            backup = files.filter(Files::isDirectory).findFirst().orElseThrow();
        }
        assertEquals(marker, Files.readString(backup.resolve(IncarnationMarker.FILE_NAME)));
        assertEquals("providerId=filesystem\n", Files.readString(backup.resolve("config.properties")));
        Path copy = Files.createDirectory(dir.resolve("inspect"));
        try (ZipFile zip = new ZipFile(backup.resolve("state.zip").toFile());
                var input = zip.getInputStream(zip.getEntry("state.mv.db"))) {
            Files.copy(input, copy.resolve("state.mv.db"));
        }
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:file:" + copy.resolve("state") + ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r;TRACE_LEVEL_FILE=0",
                "sa",
                "")) {
            assertEquals(9, Migrator.currentVersion(connection));
            try (ResultSet columns =
                    connection.getMetaData().getColumns(null, "PUBLIC", "VERSION", "PARENT_DIRECTORY")) {
                assertFalse(columns.next());
            }
        }
    }

    @Test
    void futureSchemaIsRejectedWithoutChangingAnyStateBytesOrCreatingFiles() throws Exception {
        try (StateStore store = StateStore.open(root())) {
            store.transaction(tx -> tx.reserve());
        }
        try (Connection connection = DriverManager.getConnection("jdbc:h2:file:" + root().resolve("state"), "sa", "");
                Statement statement = connection.createStatement()) {
            statement.execute(
                    "INSERT INTO schema_version (version, script) VALUES (" + (Migrator.LATEST + 1) + ", 'future')");
        }
        Map<Path, byte[]> before = snapshot(root());
        var modified = Files.getLastModifiedTime(root().resolve("state.mv.db"));
        StateException failure = assertThrows(StateException.class, () -> StateStore.open(root()));
        assertTrue(failure.getMessage().contains("newer than supported"), failure.getMessage());
        assertThrows(StateException.class, () -> StateStore.openRecovering(root()));
        assertEquals(modified, Files.getLastModifiedTime(root().resolve("state.mv.db")));
        assertUnchanged(before, snapshot(root()));
    }

    @Test
    void aFutureMarkerIsRejectedBeforeOpeningTheDatabase() throws Exception {
        try (StateStore store = StateStore.open(root())) {
            store.transaction(tx -> tx.reserve());
        }
        Path marker = root().resolve(IncarnationMarker.FILE_NAME);
        Files.writeString(marker, Files.readString(marker).replace("formatVersion=1", "formatVersion=2"));
        Map<Path, byte[]> before = snapshot(root());
        assertThrows(StateException.class, () -> StateStore.open(root()));
        assertThrows(StateException.class, () -> StateStore.openRecovering(root()));
        assertUnchanged(before, snapshot(root()));
    }

    @Test
    void malformedMigrationHistoryIsRefusedWithoutWritingOrAttemptingMigrations() throws Exception {
        for (String damage : List.of(
                "DROP TABLE schema_version",
                "DELETE FROM schema_version",
                "DELETE FROM schema_version WHERE version = 2",
                "UPDATE schema_version SET script = 'unrecognized' WHERE version = 2",
                "INSERT INTO schema_version (version, script) VALUES (0, 'unrecognized')")) {
            Path stateDir = Files.createTempDirectory(dir, "malformed-");
            try (StateStore store = StateStore.open(stateDir)) {
                store.transaction(tx -> tx.reserve());
            }
            try (Connection connection =
                            DriverManager.getConnection("jdbc:h2:file:" + stateDir.resolve("state"), "sa", "");
                    Statement statement = connection.createStatement()) {
                statement.execute(damage);
            }
            Map<Path, byte[]> before = snapshot(stateDir);
            var modified = Files.getLastModifiedTime(stateDir.resolve("state.mv.db"));
            StateException failure = assertThrows(StateException.class, () -> StateStore.open(stateDir));
            assertTrue(failure.getMessage().contains("invalid database migration history"), failure.getMessage());
            assertThrows(StateException.class, () -> StateStore.openRecovering(stateDir));
            assertEquals(modified, Files.getLastModifiedTime(stateDir.resolve("state.mv.db")));
            assertUnchanged(before, snapshot(stateDir));
        }
    }

    private static Map<Path, byte[]> snapshot(Path directory) throws IOException {
        Map<Path, byte[]> result = new LinkedHashMap<>();
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.toList()) {
                result.put(
                        directory.relativize(path), Files.isDirectory(path) ? new byte[0] : Files.readAllBytes(path));
            }
        }
        return result;
    }

    private static void assertUnchanged(Map<Path, byte[]> before, Map<Path, byte[]> after) {
        assertEquals(before.keySet(), after.keySet());
        before.forEach((path, bytes) -> assertArrayEquals(bytes, after.get(path), path.toString()));
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> files = Files.walk(from)) {
            for (Path source : (Iterable<Path>) files::iterator) {
                Path target = to.resolve(from.relativize(source));
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }
}
