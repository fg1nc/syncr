package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.testkit.MemoryStores;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SYN-018: remote-only changes arrive on their own; an unavailable provider backs off and recovers. */
class RemoteSyncTest {

    private static final long DEADLINE_MS = 30_000;

    @TempDir
    Path dir;

    private static Workspace init(Path root, String store, String faults) {
        return Workspace.init(
                root,
                "memory",
                Map.of("store", store, "faults", faults, "seed", "7"),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover());
    }

    private static void await(java.util.function.BooleanSupplier ok, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + DEADLINE_MS;
        while (!ok.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(ok.getAsBoolean(), what);
    }

    private static RemoteSync.Status status(RemoteSync remote, ReentrantLock lock) {
        lock.lock();
        try {
            return remote.status();
        } finally {
            lock.unlock();
        }
    }

    private static RemoteSync.Status awaitQuiet(RemoteSync remote, ReentrantLock lock) throws InterruptedException {
        long deadline = System.currentTimeMillis() + DEADLINE_MS;
        RemoteSync.Status baseline = status(remote, lock);
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
            RemoteSync.Status current = status(remote, lock);
            if (current.polls() != baseline.polls()) {
                baseline = current;
            } else if (current.probes() >= baseline.probes() + 3) {
                return current;
            }
        }
        throw new AssertionError("startup did not settle into quiet probing: " + status(remote, lock));
    }

    @Test
    void aCheapProbeBringsChangesInLongBeforeTheFullPoll() throws Exception {
        String store = "remote-probe";
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Files.writeString(a.resolve("hello.txt"), "v1", StandardCharsets.UTF_8);
        Identifier repoId;
        try (Workspace wa = init(a, store, "none")) {
            repoId = wa.config().repoId();
            new Publisher(wa).publish();
        }
        RemoteSync.Settings probing =
                new RemoteSync.Settings(Duration.ofMinutes(5), 0, Duration.ofMinutes(5), Duration.ofMillis(200));
        ReentrantLock syncLock = new ReentrantLock();
        try (Workspace wb = Workspace.connect(
                        b,
                        "memory",
                        Map.of("store", store, "faults", "none", "seed", "9"),
                        repoId,
                        Corpus.PASSPHRASE.toCharArray(),
                        Providers.discover());
                RemoteSync remote = RemoteSync.start(wb, syncLock, probing, RemoteSync.Listener.NONE)) {
            await(() -> Files.exists(b.resolve("hello.txt")), "the startup pull applied A's file");
            // Discovered actors enlarge the probe token, so startup can legitimately
            // need another pull. Establish a quiet baseline before testing the next publication.
            RemoteSync.Status startup = awaitQuiet(remote, syncLock);
            long pollsAfterStart = startup.polls();
            Files.writeString(a.resolve("second.txt"), "v2", StandardCharsets.UTF_8);
            try (Workspace wa = Corpus.open(a)) {
                new Publisher(wa).publish();
            }
            long t0 = System.currentTimeMillis();
            await(() -> Files.exists(b.resolve("second.txt")), "the probe noticed the new commit: " + remote.status());
            assertTrue(System.currentTimeMillis() - t0 < 10_000, "well before the 5-minute full poll");
            RemoteSync.Status status = status(remote, syncLock);
            assertTrue(status.probes() > startup.probes(), status.toString());
            assertEquals(pollsAfterStart + 1, status.polls(), "exactly one pull, triggered by the probe: " + status);
            assertTrue(status.detection().startsWith("probing"), status.detection());
            await(
                    () -> status(remote, syncLock).probes() >= status.probes() + 3,
                    "the quiet repository was probed again");
            assertEquals(
                    pollsAfterStart + 1,
                    status(remote, syncLock).polls(),
                    "a quiet repository is only probed, not enumerated");
        }
        MemoryStores.forget(store);
    }

    @Test
    void aLongPollingProviderWakesTheLoopAtOnce() throws Exception {
        String store = "remote-longpoll";
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Files.writeString(a.resolve("hello.txt"), "v1", StandardCharsets.UTF_8);
        Identifier repoId;
        try (Workspace wa = init(a, store, "none")) {
            repoId = wa.config().repoId();
            new Publisher(wa).publish();
        }
        RemoteSync.Settings slow =
                new RemoteSync.Settings(Duration.ofMinutes(5), 0, Duration.ofMinutes(5), Duration.ofMinutes(5));
        try (Workspace wb = Workspace.connect(
                        b,
                        "memory",
                        Map.of("store", store, "faults", "none", "seed", "9", "longPoll", "true"),
                        repoId,
                        Corpus.PASSPHRASE.toCharArray(),
                        Providers.discover());
                RemoteSync remote = RemoteSync.start(wb, new ReentrantLock(), slow, RemoteSync.Listener.NONE)) {
            assertTrue(wb.provider().capabilities().longPoll());
            await(() -> Files.exists(b.resolve("hello.txt")), "the startup pull applied A's file");
            await(
                    () -> remote.status().detection().equals("long polling"),
                    "the loop is waiting on the cursor: " + remote.status());
            long polls = remote.status().polls();
            Files.writeString(a.resolve("second.txt"), "v2", StandardCharsets.UTF_8);
            try (Workspace wa = Corpus.open(a)) {
                new Publisher(wa).publish();
            }
            long t0 = System.currentTimeMillis();
            await(
                    () -> Files.exists(b.resolve("second.txt")),
                    "the wait returned and the pull ran: " + remote.status());
            assertTrue(System.currentTimeMillis() - t0 < 5_000, "no probe interval or full interval was waited for");
            assertEquals(polls + 1, remote.status().polls(), remote.status().toString());
        }
        MemoryStores.forget(store);
    }

    @Test
    void manualRecoveryRestartsProbesBeforeTheOldBackoffExpires() throws Exception {
        String store = "manual-recovery";
        RemoteSync.Settings settings =
                new RemoteSync.Settings(Duration.ofMinutes(2), 0, Duration.ofMinutes(5), Duration.ofMillis(200));
        ReentrantLock lock = new ReentrantLock();
        try (Workspace ws = init(Files.createDirectories(dir.resolve("manual")), store, "partition")) {
            MemoryStores.arm(store);
            try (RemoteSync remote = RemoteSync.start(ws, lock, settings, RemoteSync.Listener.NONE)) {
                await(() -> status(remote, lock).consecutiveFailures() > 0, "offline at first pull");
                MemoryStores.heal(store);
                remote.pull();
                RemoteSync.Status after = status(remote, lock);
                assertEquals(0, after.consecutiveFailures());
                await(() -> status(remote, lock).probes() > after.probes(), "probes must resume after Try again");
            }
        } finally {
            MemoryStores.forget(store);
        }
    }

    @Test
    void remoteChangesArriveWithoutALocalEventAndFailuresBackOff() throws Exception {
        String store = "remote-sync";
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Files.writeString(a.resolve("hello.txt"), "v1", StandardCharsets.UTF_8);
        Identifier repoId;
        try (Workspace wa = init(a, store, "hostile")) {
            repoId = wa.config().repoId();
            new Publisher(wa).publish();
        }
        RemoteSync.Settings fast = new RemoteSync.Settings(Duration.ofMillis(300), 0.2, Duration.ofSeconds(2));
        try (Workspace wb = Workspace.connect(
                        b,
                        "memory",
                        Map.of("store", store, "faults", "hostile", "seed", "8"),
                        repoId,
                        Corpus.PASSPHRASE.toCharArray(),
                        Providers.discover());
                RemoteSync remote = RemoteSync.start(wb, new ReentrantLock(), fast, RemoteSync.Listener.NONE)) {
            await(() -> Files.exists(b.resolve("hello.txt")), "the poller applied A's file");
            assertEquals("v1", Files.readString(b.resolve("hello.txt")));
            assertEquals(0, remote.status().consecutiveFailures());

            // A publishes more while B's provider is faulty: the poller keeps trying with growing intervals.
            Files.writeString(a.resolve("second.txt"), "v2", StandardCharsets.UTF_8);
            try (Workspace wa = Corpus.open(a)) {
                new Publisher(wa).publish();
            }
            MemoryStores.arm(store);
            long deadline = System.currentTimeMillis() + 10_000;
            int seenFailures = 0;
            while (System.currentTimeMillis() < deadline && seenFailures < 2) {
                seenFailures = Math.max(seenFailures, remote.status().consecutiveFailures());
                Thread.sleep(50);
            }
            MemoryStores.heal(store);
            remote.syncNow();
            await(
                    () -> Files.exists(b.resolve("second.txt")),
                    "after healing the poller catches up: " + remote.status());
            await(() -> remote.status().consecutiveFailures() == 0, "failures reset: " + remote.status());
            assertTrue(remote.status().commitsIndexed() >= 2, remote.status().toString());
            MemoryStores.forget(store);
        }
    }
}
