package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.storage.spi.Providers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SyncPolicyTest {
    @TempDir
    Path dir;

    @Test
    void daylightSavingAndMidnightUseWallTime() {
        var policy = SyncPolicy.parse("BOTH", "02:15-02:45, 22:00-01:00");
        var spring = ZonedDateTime.parse("2026-03-29T01:59:00+01:00[Europe/Paris]");
        assertFalse(policy.open(spring));
        assertEquals(22, policy.next(spring).getHour());
        assertTrue(policy.open(spring.minusHours(2)));
        assertFalse(policy.open(spring.withHour(1).withMinute(0)));
        var autumn = ZonedDateTime.parse("2026-10-25T02:45:00+02:00[Europe/Paris]");
        assertEquals(autumn.plusMinutes(30), policy.next(autumn));
        assertTrue(policy.open(autumn.minusMinutes(30)));
        assertTrue(policy.open(autumn.plusMinutes(30)));
        assertThrows(IllegalArgumentException.class, () -> SyncPolicy.parse("BOTH", "09:00-09:00"));
        assertThrows(IllegalArgumentException.class, () -> SyncPolicy.parse("BOTH", "24:00-09:00"));
    }

    private RootSession start(Path root) throws Exception {
        return RootSession.start(
                Corpus.open(root),
                LocalSync.Settings.defaults(),
                RemoteSync.Settings.defaults(),
                RootSession.Listener.NONE);
    }

    private static void set(RootSession session, String direction, String hours) throws Exception {
        var proposal = session.policy(direction, hours, null);
        session.policy(direction, hours, proposal.revision());
    }

    @Test
    void closedWindowRetainsEditsAcrossRestartAndManualPassDoesNotResume() throws Exception {
        Path root = Files.createDirectory(dir.resolve("first"));
        var start = LocalTime.now().plusHours(6).truncatedTo(ChronoUnit.MINUTES);
        String hours = start + "-" + start.plusHours(1);
        try (Workspace ws = Corpus.init(root, dir.resolve("store"))) {
            ws.changePolicy(SyncPolicy.parse("BOTH", hours));
            var later = ZonedDateTime.now().plusDays(1).with(start);
            var admission = new Pause(ws, Clock.fixed(later.toInstant(), later.getZone()));
            assertTrue(admission.automaticAllowed());
            admission.set();
            assertFalse(admission.automaticAllowed());
            admission.lift();
            assertTrue(admission.automaticAllowed());
        }
        try (var session = start(root)) {
            Files.writeString(root.resolve("note"), "one");
            assertEquals(0, session.workspace().state().lastReserved());
        }
        try (var session = start(root)) {
            assertEquals(0, session.workspace().state().lastReserved());
            assertFalse(session.workspace().policy().open(ZonedDateTime.now()));
            session.pause();
            assertTrue(session.syncNow().published());
            assertTrue(session.status().paused());
            Files.writeString(root.resolve("next"), "two");
            set(session, "BOTH", "");
            assertTrue(session.status().paused());
            assertEquals(1, session.workspace().state().lastReserved());
            session.resume();
            long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(45);
            while (session.workspace().state().lastReserved() < 2 && System.nanoTime() < until) Thread.sleep(25);
            assertEquals(2, session.workspace().state().lastReserved());
        }
    }

    @Test
    void receiveOnlyDefersOfflineEditsAndDeletesUntilAnUnchangedPreviewIsConfirmed() throws Exception {
        Path a = Files.createDirectory(dir.resolve("a"));
        Path b = Files.createDirectory(dir.resolve("b"));
        Path store = dir.resolve("store");
        Files.writeString(a.resolve("edit"), "base");
        Files.writeString(a.resolve("remove"), "keep remotely");
        try (Workspace author = Corpus.init(a, store)) {
            assertTrue(new Publisher(author).publish().published());
            try (Workspace follower = Workspace.connect(
                    b,
                    "filesystem",
                    Map.of("root", store.toString()),
                    author.config().repoId(),
                    Corpus.PASSPHRASE.toCharArray(),
                    Providers.discover())) {
                follower.changePolicy(SyncPolicy.parse("RECEIVE_ONLY", ""));
                new Indexer(follower).poll();
                assertEquals(2, new Applier(follower).apply().applied());
                new Pause(b).set();
            }
            Files.writeString(b.resolve("edit"), "offline");
            Files.delete(b.resolve("remove"));
            Files.writeString(a.resolve("edit"), "remote");
            assertTrue(new Publisher(author).publish().published());
            try (var session = start(b)) {
                assertEquals("RECEIVE_ONLY", session.syncNow().state());
                assertEquals("offline", Files.readString(b.resolve("edit")));
                assertEquals(0, session.workspace().state().lastReserved());
                var preview = session.policy("BOTH", "", null);
                assertTrue(preview.report().contains("Delete remove"), preview.report());
                assertTrue(preview.report().contains("Update edit"), preview.report());
                Files.writeString(b.resolve("edit"), "changed during review");
                assertThrows(EngineException.class, () -> session.policy("BOTH", "", preview.revision()));
                assertFalse(session.workspace().policy().sends());
                set(session, "BOTH", "");
                assertTrue(session.syncNow().published());
                session.syncNow();
                assertFalse(session.conflicts().isEmpty());
                var contents = new ArrayList<String>();
                try (var paths = Files.list(b)) {
                    for (Path path : paths.filter(Files::isRegularFile).toList()) contents.add(Files.readString(path));
                }
                assertTrue(contents.contains("changed during review"), contents.toString());
                assertTrue(contents.contains("remote"), contents.toString());
            }
            new Indexer(author).poll();
            new Applier(author).apply();
            assertFalse(Files.exists(a.resolve("remove")));
        }
    }

    @Test
    void sendOnlyPublishesButLeavesIncomingUpdatesAndDeletesInHistory() throws Exception {
        Path a = Files.createDirectory(dir.resolve("a"));
        Path b = Files.createDirectory(dir.resolve("b"));
        Path store = dir.resolve("store");
        Files.writeString(a.resolve("delete"), "keep here");
        try (Workspace first = Corpus.init(a, store)) {
            assertTrue(new Publisher(first).publish().published());
            first.changePolicy(SyncPolicy.parse("SEND_ONLY", ""));
            try (Workspace other = Workspace.connect(
                    b,
                    "filesystem",
                    Map.of("root", store.toString()),
                    first.config().repoId(),
                    Corpus.PASSPHRASE.toCharArray(),
                    Providers.discover())) {
                new Indexer(other).poll();
                new Applier(other).apply();
                Files.delete(b.resolve("delete"));
                Files.writeString(b.resolve("new"), "incoming");
                assertTrue(new Publisher(other).publish().published());
            }
            new Indexer(first).poll();
            assertEquals(2, new Applier(first).apply().deferredPaths());
            assertEquals("keep here", Files.readString(a.resolve("delete")));
            assertFalse(Files.exists(a.resolve("new")));
            Files.writeString(a.resolve("local"), "sent");
            assertTrue(new Publisher(first).publish().published());
            new Pause(a).set();
        }
        try (var session = start(a)) {
            assertFalse(session.workspace().policy().receives());
            var preview = session.policy("BOTH", "", null);
            assertTrue(preview.report().contains("Delete delete"), preview.report());
            assertTrue(Files.exists(a.resolve("delete")));
            session.policy("BOTH", "", preview.revision());
            session.syncNow();
            assertFalse(Files.exists(a.resolve("delete")));
            assertEquals("incoming", Files.readString(a.resolve("new")));
        }
    }
}
