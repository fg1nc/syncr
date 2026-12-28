package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.engine.EventLog.Change;
import io.fginc.syncr.engine.EventLog.Group;
import io.fginc.syncr.engine.EventLog.Type;
import io.fginc.syncr.storage.spi.Providers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EventLogTest {

    @TempDir
    Path dir;

    private static List<String> lines(EventLog log, Group group) {
        return log.page(group, "", "", 1000).events().stream()
                .map(e -> e.type() + " " + e.path())
                .toList();
    }

    @Test
    void entriesSurviveARestartAndALineCutShort() throws Exception {
        Path root = dir.resolve("notes");
        String odd = "a\tb\\n\nc é.txt";
        EventLog log = new EventLog(dir);
        log.add(Type.SYNC_ADDED, root, "", "");
        log.add(root, List.of(new Change(Type.FILE_ADDED, odd), new Change(Type.FILE_DELETED, "old.txt")), true);
        Files.writeString(dir.resolve(EventLog.FILE), "2026-12-26T10:00:00Z\tFILE_AD", StandardOpenOption.APPEND);

        EventLog again = new EventLog(dir);
        assertEquals(List.of("FILE_DELETED old.txt", "FILE_ADDED " + odd, "SYNC_ADDED "), lines(again, Group.ALL));
        assertTrue(again.page(Group.ALL, "", "", 1).events().getFirst().remote());
        assertEquals(List.of(root.toString()), again.known());
        again.add(Type.PAUSED, root, "", "");
        assertEquals(4, new EventLog(dir).page(Group.ALL, "", "", 10).events().size());
    }

    @Test
    void itCanBeNarrowedToAFolderAKindOrAName() {
        EventLog log = new EventLog(dir);
        Path a = dir.resolve("a");
        log.add(a, List.of(new Change(Type.FILE_ADDED, "Report.pdf")), false);
        log.add(dir.resolve("b"), List.of(new Change(Type.CONFLICT, "other.txt")), false);
        log.add(Type.PAUSED, a, "", "");
        assertEquals(List.of("CONFLICT other.txt", "FILE_ADDED Report.pdf"), lines(log, Group.FILES));
        assertEquals(List.of("PAUSED "), lines(log, Group.SYNCS));
        assertEquals(List.of("CONFLICT other.txt"), lines(log, Group.PROBLEMS));
        assertEquals(2, log.page(Group.ALL, a.toString(), "", 10).events().size());
        assertEquals(1, log.page(Group.ALL, "", "report", 10).events().size());
        assertTrue(log.page(Group.ALL, "", "", 2).more());
        assertFalse(log.page(Group.ALL, "", "", 3).more());
    }

    @Test
    void aHugeBatchDoesNotPushEverythingElseOut() {
        EventLog log = new EventLog(dir);
        log.add(Type.SYNC_ADDED, dir, "", "");
        List<Change> many = new ArrayList<>();
        for (int i = 0; i < 50_000; i++) many.add(new Change(Type.FILE_ADDED, "f" + i));
        log.add(dir, many, false);
        List<EventLog.Event> kept = log.page(Group.ALL, "", "", EventLog.KEPT).events();
        assertEquals(EventLog.NAMED_PER_BATCH + 2, kept.size());
        assertEquals("49000", kept.getFirst().detail());
    }

    @Test
    void onlyTheLastEntriesStayAndTheFoldersStayKnown() {
        EventLog log = new EventLog(dir);
        log.add(Type.SYNC_ADDED, dir, "", "");
        List<Change> batch = new ArrayList<>();
        for (int i = 0; i < EventLog.NAMED_PER_BATCH; i++) batch.add(new Change(Type.FILE_CHANGED, "f" + i));
        for (int i = 0; i < 25; i++) log.add(dir, batch, false);
        EventLog again = new EventLog(dir);
        assertEquals(
                EventLog.KEPT,
                again.page(Group.ALL, "", "", 2 * EventLog.KEPT).events().size());
        assertEquals(List.of(dir.toString()), again.known());
    }

    /** What a user does in one folder is named there, and named as coming from elsewhere in the other. */
    @Test
    void bothDevicesNameEveryFile() throws Exception {
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Map<String, String> store = Map.of("store", "log-" + dir.getFileName());
        try (Workspace wa = Workspace.init(
                a, "memory", store, Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE, Providers.discover())) {
            Files.writeString(a.resolve("kept.txt"), "one");
            Files.writeString(a.resolve("gone.txt"), "two");
            assertEquals(
                    List.of(new Change(Type.FILE_ADDED, "gone.txt"), new Change(Type.FILE_ADDED, "kept.txt")),
                    sorted(new Publisher(wa).publish().changes()));
            // This device's own versions coming round again are not news.
            new Indexer(wa).poll();
            assertEquals(List.of(), new Applier(wa).apply().changes());

            try (Workspace wb = Workspace.connect(
                    b, "memory", store, wa.config().repoId(), Corpus.PASSPHRASE.toCharArray(), Providers.discover())) {
                new Indexer(wb).poll();
                assertEquals(2, new Applier(wb).apply().changes().size());

                Files.writeString(a.resolve("kept.txt"), "one, longer");
                Files.delete(a.resolve("gone.txt"));
                List<Change> expected =
                        List.of(new Change(Type.FILE_CHANGED, "kept.txt"), new Change(Type.FILE_DELETED, "gone.txt"));
                assertEquals(expected, sorted(new Publisher(wa).publish().changes()));
                new Indexer(wb).poll();
                assertEquals(expected, sorted(new Applier(wb).apply().changes()));
            }
        }
    }

    private static List<Change> sorted(List<Change> changes) {
        return changes.stream()
                .sorted(java.util.Comparator.comparing(Change::type).thenComparing(Change::path))
                .toList();
    }

    @Test
    void aFolderAddedWhileSyncrWasStoppedIsNoticedOnce() throws Exception {
        Path config = Files.createDirectories(dir.resolve("config"));
        Path root = Files.createDirectories(dir.resolve("notes"));
        Path passphrase = Files.writeString(dir.resolve("pass"), Corpus.PASSPHRASE);
        PrivateFiles.restrict(passphrase, false);
        Workspace.init(
                        root,
                        "memory",
                        Map.of("store", "noticed-" + dir.getFileName()),
                        Corpus.PASSPHRASE.toCharArray(),
                        Corpus.SIZE,
                        Providers.discover())
                .close();
        Roots roots = Roots.load(config);
        roots.put(new Roots.Entry(root, Optional.of(passphrase), Optional.empty()));
        roots.save();
        for (int i = 0; i < 2; i++) {
            try (Daemon daemon =
                    Daemon.start(config, Roots.load(config), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
                assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(30)));
            }
        }
        assertEquals(
                List.of("STOPPED ", "STARTED ", "STOPPED ", "SYNC_ADDED ", "STARTED "),
                lines(new EventLog(config), Group.ALL));
    }
}
