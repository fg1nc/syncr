package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.testkit.MemoryStores;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A paused folder does nothing by itself, whatever its workers were doing when the pause arrived
 * and whatever closes and reopens it, and what changed meanwhile arrives once after the resume.
 */
class PauseTest {

    /** Where the history of the folder under test goes. */
    enum Mode {
        STORE,
        HYBRID,
        PEER
    }

    private static final long PATIENCE_SECONDS = 60;

    /** Long enough for several periodic scans and polls under {@link #BUSY} and {@link #POLLING}. */
    private static final long SEVERAL_TURNS_MILLIS = 1_500;

    /** Scans often, so that a paused folder has every occasion to publish. */
    private static final LocalSync.Settings BUSY = new LocalSync.Settings(
            Duration.ofMillis(50),
            Duration.ofMillis(500),
            Duration.ofMillis(200),
            Duration.ofMillis(200),
            Duration.ofHours(1));

    private static final RemoteSync.Settings POLLING =
            new RemoteSync.Settings(Duration.ofMillis(200), 0, Duration.ofSeconds(1), Duration.ofMillis(100));

    /** Scans and polls once at the start and then only when something signals or asks. */
    private static final LocalSync.Settings ON_SIGNAL = new LocalSync.Settings(
            Duration.ofMillis(50),
            Duration.ofMillis(500),
            Duration.ofHours(1),
            Duration.ofMillis(200),
            Duration.ofHours(1));

    private static final RemoteSync.Settings ONCE =
            new RemoteSync.Settings(Duration.ofHours(1), 0, Duration.ofHours(1), Duration.ofHours(1));

    @TempDir
    Path dir;

    private Path root;
    private String store;
    private Identifier repoId;
    private final List<Publisher.Outcome> published = new CopyOnWriteArrayList<>();
    private final RootSession.Listener listener = new RootSession.Listener() {
        @Override
        public void published(Workspace ws, Publisher.Outcome outcome) {
            if (outcome.published()) published.add(outcome);
        }
    };

    @BeforeEach
    void createFolder() throws IOException {
        root = Files.createDirectories(dir.resolve("root"));
        store = "pause-" + dir.getFileName();
    }

    @AfterEach
    void forgetStore() {
        MemoryStores.intercept(store, MemoryStores.Interceptor.NONE);
        MemoryStores.forget(store);
    }

    private void init(Mode mode) {
        if (mode != Mode.STORE) {
            Assumptions.assumeTrue(
                    dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                    "retained history requires POSIX file attribute views");
        }
        try (Workspace ws = mode == Mode.STORE
                ? Workspace.init(
                        root,
                        "memory",
                        Map.of("store", store),
                        Corpus.PASSPHRASE.toCharArray(),
                        Corpus.SIZE,
                        Providers.discover())
                : Workspace.initPeer(root, Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE)) {
            repoId = ws.config().repoId();
        }
        if (mode == Mode.HYBRID) {
            Workspace.attachBackend(
                            root,
                            "memory",
                            Map.of("store", store),
                            Corpus.PASSPHRASE.toCharArray(),
                            Providers.discover(),
                            Credentials.none())
                    .close();
        }
    }

    private Workspace open() {
        return Workspace.open(root, Corpus.PASSPHRASE.toCharArray(), Providers.discover(), Credentials.none());
    }

    private Workspace connect(String name) throws IOException {
        return Workspace.connect(
                Files.createDirectories(dir.resolve(name)),
                "memory",
                Map.of("store", store),
                repoId,
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover());
    }

    private RootSession start(LocalSync.Settings local, RemoteSync.Settings remote) throws IOException {
        return RootSession.start(open(), local, remote, listener);
    }

    private void write(String file, String text) throws IOException {
        Files.writeString(root.resolve(file), text);
    }

    private static void await(String what, java.util.function.BooleanSupplier reached) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
        while (!reached.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "timed out waiting for " + what);
            Thread.sleep(10);
        }
    }

    private void awaitPublished(int commits) throws InterruptedException {
        await(commits + " publications", () -> published.size() >= commits);
    }

    /** The last sequence this folder reserved, which counts its commits. */
    private static long commits(RootSession session) {
        return session.workspace().state().lastReserved();
    }

    /** What the repository holds for a device that has never seen this one: every file and its text. */
    private Map<String, String> repository(Mode mode, String device) throws IOException {
        if (mode == Mode.PEER) return Map.of();
        try (Workspace ws = connect(device)) {
            new Indexer(ws).poll();
            new Applier(ws).apply();
        }
        return files(dir.resolve(device));
    }

    private static Map<String, String> files(Path folder) throws IOException {
        Map<String, String> found = new TreeMap<>();
        try (Stream<Path> list = Files.list(folder)) {
            for (Path file : list.filter(Files::isRegularFile).toList()) {
                String name = file.getFileName().toString();
                if (!name.startsWith(".syncr")) found.put(name, Files.readString(file));
            }
        }
        return found;
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void closedScheduleAndDirectionShareAdmissionForAllDestinations(Mode mode) throws Exception {
        init(mode);
        var start = java.time.LocalTime.now().plusHours(6).truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        try (Workspace ws = open()) {
            ws.changePolicy(SyncPolicy.parse("BOTH", start + "-" + start.plusHours(1)));
        }
        try (RootSession session = start(BUSY, POLLING)) {
            write("note", "queued");
            await("the watcher", () -> session.status().local().pending() > 0);
            Thread.sleep(SEVERAL_TURNS_MILLIS);
            assertEquals(0, session.status().remote().polls());
            assertEquals(0, commits(session));
        }
        try (RootSession session = start(BUSY, POLLING)) {
            assertEquals(0, commits(session));
            var receive = session.policy("RECEIVE_ONLY", "", null);
            session.policy("RECEIVE_ONLY", "", receive.revision());
            assertEquals("RECEIVE_ONLY", session.syncNow().state());
            assertEquals(0, commits(session));
            var send = session.policy("SEND_ONLY", "", null);
            session.policy("SEND_ONLY", "", send.revision());
            awaitPublished(1);
            assertEquals(1, commits(session));
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void editsMadeWhilePausedAreHeldThroughCloseAndReopenAndArriveOnce(Mode mode) throws Exception {
        init(mode);
        write("changed.txt", "one");
        write("deleted.txt", "one");
        try (RootSession session = start(BUSY, POLLING)) {
            awaitPublished(1);
            await(
                    "delivery",
                    () -> session.status()
                            .backend()
                            .map(BackendDelivery.Status::complete)
                            .orElse(true));
            session.pause();
            write("changed.txt", "two");
            write("deleted.txt", "two");
            write("added.txt", "from the pause");
            await("the watcher", () -> session.status().local().pending() > 0);
            Thread.sleep(SEVERAL_TURNS_MILLIS);
            assertEquals(1, commits(session), "a paused folder published by itself");
        }
        // Closing had pending edits in hand, and the folder keeps changing while nothing watches it.
        Files.delete(root.resolve("deleted.txt"));
        write("stopped.txt", "from between two sessions");
        assertEquals(1, published.size());
        assertEquals(
                mode == Mode.PEER ? Map.of() : Map.of("changed.txt", "one", "deleted.txt", "one"),
                repository(mode, "during"));

        try (RootSession session = start(BUSY, POLLING)) {
            assertTrue(session.status().paused(), "the pause ended with the first session");
            Thread.sleep(SEVERAL_TURNS_MILLIS);
            assertEquals(1, commits(session), "reopening a paused folder published its edits");

            session.resume();
            awaitPublished(2);
            await(
                    "delivery",
                    () -> session.status()
                            .backend()
                            .map(BackendDelivery.Status::complete)
                            .orElse(true));
            Thread.sleep(SEVERAL_TURNS_MILLIS);
            assertEquals(2, commits(session), "the edits arrived more than once");
            assertFalse(session.status().paused());
        }
        Publisher.Outcome arrived = published.get(1);
        assertEquals(3, arrived.files(), arrived.toString());
        assertEquals(1, arrived.tombstones(), arrived.toString());
        if (mode != Mode.PEER) assertEquals(files(root), repository(mode, "after"));
        try (Workspace ws = open()) {
            assertFalse(Pause.recorded(root));
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
        }
    }

    /** The publication is stopped inside an upload, which is where a pause usually finds one. */
    @Test
    void aPauseLetsTheRunningPublicationFinishAndStartsNoOther() throws Exception {
        init(Mode.STORE);
        write("before.txt", "being published");
        CountDownLatch uploading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        MemoryStores.intercept(store, (request, key) -> {
            if (request != MemoryStores.Request.PUT) return;
            uploading.countDown();
            hold(release);
        });
        try (RootSession session = start(ON_SIGNAL, ONCE)) {
            assertTrue(uploading.await(PATIENCE_SECONDS, TimeUnit.SECONDS));
            session.pause();
            write("after.txt", "written after the pause");
            release.countDown();
            awaitPublished(1);
            await("the watcher", () -> session.status().local().pending() > 0);
            Thread.sleep(SEVERAL_TURNS_MILLIS);
            assertEquals(1, commits(session));
            session.resume();
            awaitPublished(2);
        }
        assertEquals(files(root), repository(Mode.STORE, "after"));
        assertEquals(2, published.size());
    }

    /** The loop has taken the signal and waits for the root's lock when the pause arrives. */
    @Test
    void aPublicationStillWaitingForItsTurnIsHeldAndItsSignalKept() throws Exception {
        init(Mode.STORE);
        try (RootSession session = start(ON_SIGNAL, ONCE)) {
            await("the first scan", () -> session.status().local().lastScan().isAfter(java.time.Instant.EPOCH));
            await("the first poll", () -> session.status().remote().lastPoll().isAfter(java.time.Instant.EPOCH));
            session.coordinatorLock().lock();
            try {
                write("queued.txt", "signalled before the pause");
                await(
                        "the publication to queue",
                        () -> session.coordinatorLock().hasQueuedThreads());
                session.pause();
            } finally {
                session.coordinatorLock().unlock();
            }
            await("the signal to come back", () -> session.status().local().pending() > 0);
            assertEquals(0, commits(session), "a publication started after the pause");
            session.resume();
            awaitPublished(1);
        }
        assertEquals(1, published.size());
        assertEquals(Map.of("queued.txt", "signalled before the pause"), repository(Mode.STORE, "after"));
    }

    /** The poll is stopped while it reads a commit; what it found is applied only after the resume. */
    @Test
    void aPauseDuringAPollKeepsTheFolderAsItIs() throws Exception {
        init(Mode.STORE);
        CountDownLatch polling = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Workspace ws = open();
                Workspace other = connect("other")) {
            Files.writeString(other.root().resolve("arrives.txt"), "from the other device");
            assertTrue(new Publisher(other).publish().published());
            MemoryStores.intercept(store, (request, key) -> {
                if (request != MemoryStores.Request.GET || !key.namespace().startsWith("commits/")) return;
                polling.countDown();
                hold(release);
            });
            try (RootSession session = RootSession.start(ws, ON_SIGNAL, ONCE, listener)) {
                assertTrue(polling.await(PATIENCE_SECONDS, TimeUnit.SECONDS));
                session.pause();
                release.countDown();
                await(
                        "the poll to end",
                        () -> session.status().remote().lastPoll().isAfter(java.time.Instant.EPOCH));
                assertEquals(Map.of(), files(root), "a paused folder was written to");
                session.resume();
                await("the file", () -> Files.exists(root.resolve("arrives.txt")));
            }
        }
        assertEquals(List.of(), published);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void anExplicitSyncRunsOnceAndTheFolderStaysPaused(Mode mode) throws Exception {
        init(mode);
        try (RootSession session = start(BUSY, POLLING)) {
            await("the first scan", () -> session.status().local().lastScan().isAfter(java.time.Instant.EPOCH));
            session.pause();
            // Once the lock is free no earlier scan is still running, and a waiting one is refused.
            session.coordinatorLock().lock();
            session.coordinatorLock().unlock();
            write("asked.txt", "wanted now");
            assertTrue(session.syncNow().published());
            assertTrue(session.status().paused());
            write("later.txt", "can wait");
            Thread.sleep(SEVERAL_TURNS_MILLIS);
            assertEquals(1, commits(session));
        }
        assertEquals(mode == Mode.PEER ? Map.of() : Map.of("asked.txt", "wanted now"), repository(mode, "after"));
        assertTrue(Pause.recorded(root));
    }

    /** A hybrid folder can be paused while it still owes its server what its peers already have. */
    @Test
    void aPausedHybridFolderDeliversNothingToItsBackend() throws Exception {
        init(Mode.HYBRID);
        write("owed.txt", "committed before the pause");
        new Pause(root).set();
        try (Workspace ws = open()) {
            assertTrue(new Publisher(ws).publish().published());
        }
        try (RootSession session = start(BUSY, POLLING)) {
            Thread.sleep(SEVERAL_TURNS_MILLIS);
            assertEquals(1, session.status().backend().orElseThrow().pending());
            assertEquals(Map.of(), repository(Mode.HYBRID, "during"));
            session.resume();
            await("delivery", () -> session.status().backend().orElseThrow().complete());
        }
        assertEquals(files(root), repository(Mode.HYBRID, "after"));
    }

    /** LocalSync alone, as {@code syncr sync --watch} runs it. */
    @Test
    void closingAPausedWatcherPublishesNothing() throws Exception {
        init(Mode.STORE);
        try (Workspace ws = open()) {
            LocalSync local = LocalSync.start(ws, ON_SIGNAL, LocalSync.Listener.NONE);
            await("the first scan", () -> local.status().lastScan().isAfter(java.time.Instant.EPOCH));
            local.pause();
            write("pending.txt", "made while paused");
            await("the watcher", () -> local.status().pending() > 0);
            local.close();
            assertEquals(0, ws.state().lastReserved());
            assertEquals(1, new Publisher(ws).publish().files(), "the edit is still there to publish");
        }
    }

    private static void hold(CountDownLatch release) {
        try {
            assertTrue(release.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "never released");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The daemon's own triggers: stopping and starting, removing and adding, changing repository. */
    @Test
    void theDaemonKeepsAFolderPausedWhateverReopensIt() throws Exception {
        // A Unix-domain socket path is short-limited, so this configuration lives outside the test's directory.
        Path tmp = Path.of("/tmp");
        Path base = (Files.isDirectory(tmp) ? Files.createTempDirectory(tmp, "s") : Files.createTempDirectory("s"))
                .toRealPath();
        try {
            init(Mode.STORE);
            Path config = base.resolve("c");
            Path pass = Files.writeString(base.resolve("p"), Corpus.PASSPHRASE);
            Roots.Entry entry = new Roots.Entry(root, Optional.of(pass), Optional.empty());
            Roots roots = Roots.load(config);
            roots.put(entry);
            roots.save();
            try (Daemon daemon = daemon(config)) {
                write("before.txt", "published");
                awaitPublished(1);
                assertTrue(daemon.handle("pause " + root).getFirst().startsWith("OK"));
                write("held.txt", "made while paused");
                RootSession session = daemon.session(root).orElseThrow();
                await("the watcher", () -> session.status().local().pending() > 0);
            }
            AtomicBoolean written = new AtomicBoolean();
            MemoryStores.intercept(store, (request, key) -> {
                if (request == MemoryStores.Request.PUT) written.set(true);
            });
            try (Daemon daemon = daemon(config)) {
                assertTrue(
                        daemon.handle("status").stream().anyMatch(l -> l.endsWith("PAUSED")),
                        daemon.handle("status").toString());
                Thread.sleep(SEVERAL_TURNS_MILLIS);
                assertTrue(daemon.removeRoot(root));
                RootSession added = daemon.addRoot(entry);
                assertTrue(added.status().paused());
                Thread.sleep(SEVERAL_TURNS_MILLIS);
                assertFalse(written.get(), "a paused folder wrote to its repository");
                assertEquals(1, commits(added));

                MemoryStores.intercept(store, MemoryStores.Interceptor.NONE);
                daemon.changeRepository(root, repoId.encoded(), "recreate", "", Corpus.PASSPHRASE.toCharArray());
                RootSession switched = daemon.session(root).orElseThrow();
                assertTrue(switched.status().paused());
                Thread.sleep(SEVERAL_TURNS_MILLIS);
                assertEquals(0, commits(switched), "the change of repository published the held edit");
                assertEquals(1, published.size());

                daemon.handle("resume " + root);
                awaitPublished(2);
                Thread.sleep(SEVERAL_TURNS_MILLIS);
                assertEquals(2, published.size());
                assertEquals(1, published.getLast().files(), "only the held edit was left to publish");
                repoId = switched.workspace().config().repoId();
            }
            assertEquals(files(root), repository(Mode.STORE, "after"));
        } finally {
            try (Stream<Path> walk = Files.walk(base)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }

    private Daemon daemon(Path config) throws Exception {
        Daemon daemon = Daemon.start(config, Roots.load(config), Daemon.PassphraseSource.NONE, BUSY, POLLING, listener);
        assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(PATIENCE_SECONDS)));
        return daemon;
    }

    @Test
    void timedPauseAutomaticallyPublishesPendingEdits() throws Exception {
        init(Mode.STORE);
        try (RootSession session = RootSession.prepare(open(), ON_SIGNAL, ONCE, listener)) {
            // A scan already in flight is allowed to finish. Hold admission until the pause is set.
            var lock = session.coordinatorLock();
            lock.lock();
            try {
                session.begin();
                session.pauseUntil(java.time.Instant.now().plusSeconds(2));
                write("waiting.txt", "pending");
                assertTrue(session.status().paused());
            } finally {
                lock.unlock();
            }
            awaitPublished(1);
            assertFalse(session.status().paused());
            assertEquals(Map.of("waiting.txt", "pending"), repository(Mode.STORE, "resumed"));
        }
    }

    @Test
    void timedMarkersSurviveReopenAndCannotReplaceManualPauses() throws Exception {
        init(Mode.STORE);
        var now = java.time.Instant.parse("2026-03-29T00:00:00Z");
        var clock = java.time.Clock.fixed(now, java.time.ZoneId.of("Europe/Paris"));
        assertEquals(now.plusSeconds(900), Pause.deadline("15m", clock));
        assertEquals(now.plusSeconds(3600), Pause.deadline("1h", clock));
        assertEquals(now.plusSeconds(22 * 3600), Pause.deadline("tomorrow", clock));
        var pause = new Pause(root, clock);
        pause.setUntil(Pause.deadline("1h", clock));
        assertTrue(new Pause(root, clock).on());
        var later = java.time.Clock.offset(clock, Duration.ofHours(1));
        assertFalse(new Pause(root, later).on());
        pause.set();
        org.junit.jupiter.api.Assertions.assertThrows(
                EngineException.class, () -> pause.setUntil(Pause.deadline("1h", clock)));
        assertTrue(new Pause(root, later).on());
    }
}
