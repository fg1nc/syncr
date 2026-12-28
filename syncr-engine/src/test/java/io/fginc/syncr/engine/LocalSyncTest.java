package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.filesystem.Watcher;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.testkit.MemoryStorageProviderFactory;
import io.fginc.syncr.testkit.ProviderFaults;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SYN-017: the folder publishes itself as it changes; self-made changes do not loop; unstable files retry. */
class LocalSyncTest {

    private static final long DEADLINE_MS = 30_000;

    @TempDir
    Path dir;

    private static final LocalSync.Settings FAST = new LocalSync.Settings(
            Duration.ofMillis(200),
            Duration.ofSeconds(2),
            Duration.ofMinutes(5),
            Duration.ofMillis(500),
            Duration.ofHours(1));

    private static final class Log implements LocalSync.Listener {
        final List<Publisher.Outcome> published = new CopyOnWriteArrayList<>();
        final List<String> notes = new CopyOnWriteArrayList<>();

        @Override
        public void published(Publisher.Outcome outcome) {
            published.add(outcome);
        }

        @Override
        public void note(String note) {
            notes.add(note);
        }

        long commits() {
            return published.stream().filter(Publisher.Outcome::published).count();
        }
    }

    private static void awaitCommits(Log log, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + DEADLINE_MS;
        while (log.commits() < expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals(expected, log.commits(), "published: " + log.published + " notes: " + log.notes);
    }

    private static Workspace init(Path root, String store) {
        return Workspace.init(
                root,
                "memory",
                Map.of("store", store),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover());
    }

    /**
     * The scanner and the publisher read the ignore file on every pass; the watcher reads it once,
     * when it starts. A rule saved while the root is hosted therefore governs what is published
     * long before it governs what wakes the folder up — so saving rules has to rebuild the
     * watcher, and this is the assertion that it does.
     */
    @Test
    void reloadingTheRulesChangesWhatTheWatcherWatches() throws Exception {
        String store = "local-sync-rules";
        Path a = Files.createDirectories(dir.resolve("a"));
        Files.createDirectories(a.resolve("build/classes"));
        Files.createDirectories(a.resolve("src/main"));
        try (Workspace ws = init(a, store);
                LocalSync local = LocalSync.start(ws, FAST, new Log())) {
            org.junit.jupiter.api.Assumptions.assumeTrue(
                    local.status().watcher().mode() == Watcher.Mode.WATCHING,
                    "this platform is scan-only, where there is no watcher filter to rebuild");
            int watchingEverything = local.status().watcher().directories();

            io.fginc.syncr.filesystem.IgnoreRules.save(a, "build/\n");
            assertEquals(
                    watchingEverything,
                    local.status().watcher().directories(),
                    "writing the file alone changes nothing: this is the gap the reload closes");

            local.reloadIgnoreRules();
            int fewer = local.status().watcher().directories();
            assertTrue(fewer < watchingEverything, "build/ and build/classes are no longer watched: " + fewer);

            // And back: a directory let in again has to be watched again, which is the half a
            // rebuild gets right and a filter swap would not.
            io.fginc.syncr.filesystem.IgnoreRules.save(a, "# nothing excluded\n");
            local.reloadIgnoreRules();
            assertEquals(watchingEverything, local.status().watcher().directories());
        }
    }

    @Test
    void changesArePublishedAsTheyHappenAndAppliedChangesDoNotLoop() throws Exception {
        String store = "local-sync";
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Log logA = new Log();
        try (Workspace wa = init(a, store);
                LocalSync local = LocalSync.start(wa, FAST, logA)) {
            assertEquals(Watcher.Mode.WATCHING, local.status().watcher().mode());
            Files.writeString(a.resolve("hello.txt"), "v1", StandardCharsets.UTF_8);
            awaitCommits(logA, 1);
            Files.createDirectories(a.resolve("docs/deep"));
            Files.writeString(a.resolve("docs/deep/plan.md"), "plan", StandardCharsets.UTF_8);
            awaitCommits(logA, 2);
            Identifier repoId = wa.config().repoId();
            Log logB = new Log();
            ReentrantLock lockB = new ReentrantLock();
            try (Workspace wb = Workspace.connect(
                            b,
                            "memory",
                            Map.of("store", store),
                            repoId,
                            Corpus.PASSPHRASE.toCharArray(),
                            Providers.discover());
                    LocalSync localB = LocalSync.start(wb, FAST, logB, lockB)) {
                Applier.Report applied;
                // Match RootSession: a scan and its materialization baseline must
                // not straddle the remote apply that changes both.
                lockB.lock();
                try {
                    new Indexer(wb).poll();
                    applied = new Applier(wb).apply();
                } finally {
                    lockB.unlock();
                }
                assertEquals(2, applied.applied(), applied.toString());
                assertEquals("plan", Files.readString(b.resolve("docs/deep/plan.md")));
                Thread.sleep(1_500); // long past the quiet period: the watcher saw the applied files
                assertEquals(
                        0, logB.commits(), "applied bytes match the observed state; nothing loops: " + logB.published);
                assertEquals("NOTHING_TO_PUBLISH", localB.publishNow().state());
            }
        }
    }

    @Test
    void aFileStillBeingWrittenIsRetriedNotPublishedHalfWay() throws Exception {
        Path a = Files.createDirectories(dir.resolve("a"));
        Log log = new Log();
        boolean[] disturbed = {false};
        Publisher.Hooks hooks = point -> {
            if (point.equals("after-scan") && !disturbed[0] && Files.exists(a.resolve("big.bin"))) {
                disturbed[0] = true;
                try {
                    Files.writeString(a.resolve("big.bin"), "more bytes after the scan", StandardCharsets.UTF_8);
                    Files.setLastModifiedTime(
                            a.resolve("big.bin"),
                            java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10_000));
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        try (Workspace wa = init(a, "local-unstable")) {
            // Finish the initial write before the startup scan. Only the hook should edit during capture.
            Files.writeString(a.resolve("big.bin"), "first", StandardCharsets.UTF_8);
            try (LocalSync local = LocalSync.start(wa, FAST, log, hooks, Watcher.Registrar.DEFAULT)) {
                awaitCommits(log, 1);
                assertTrue(log.notes.stream().anyMatch(n -> n.contains("still changing")), log.notes.toString());
                Publisher.Outcome commit = log.published.stream()
                        .filter(Publisher.Outcome::published)
                        .findFirst()
                        .orElseThrow();
                assertEquals(1, commit.files());
                assertTrue(local.status().unstable().isEmpty(), "settled: " + local.status());
                String published = new String(Files.readAllBytes(a.resolve("big.bin")), StandardCharsets.UTF_8);
                assertEquals("more bytes after the scan", published, "what was published is the settled content");
            }
        }
    }

    @Test
    void anEditJustBeforeStoppingIsCapturedOnClose() throws Exception {
        Path a = Files.createDirectories(dir.resolve("a"));
        Log log = new Log();
        LocalSync.Settings slow = new LocalSync.Settings(
                Duration.ofSeconds(30),
                Duration.ofMinutes(1),
                Duration.ofHours(1),
                Duration.ofHours(1),
                Duration.ofHours(1));
        try (Workspace wa = init(a, "local-close")) {
            LocalSync local = LocalSync.start(wa, slow, log);
            long deadline = System.currentTimeMillis() + DEADLINE_MS;
            while (local.status().lastScan().equals(java.time.Instant.EPOCH) && System.currentTimeMillis() < deadline) {
                Thread.sleep(20); // the startup scan runs first, as LOCAL-STATE.md asks
            }
            Files.writeString(a.resolve("last.txt"), "typed, then Ctrl-C", StandardCharsets.UTF_8);
            while (local.status().pending() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertTrue(local.status().pending() > 0, "the watcher signalled: " + local.status());
            assertEquals(0, log.commits(), "the quiet period has not passed");
            local.close();
            assertEquals(1, log.commits(), "closing captures what was pending: " + log.notes);
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(wa).publish().state());
        }
    }

    @Test
    void whenWatchingIsImpossibleScansStillPublish() throws Exception {
        Path a = Files.createDirectories(dir.resolve("a"));
        Log log = new Log();
        Watcher.Registrar broken = (d, s) -> {
            throw new IOException("User limit of inotify watches reached");
        };
        try (Workspace wa = init(a, "local-scan-only");
                LocalSync local = LocalSync.start(wa, FAST, log, Publisher.Hooks.NONE, broken)) {
            assertEquals(Watcher.Mode.SCAN_ONLY, local.status().watcher().mode());
            assertTrue(log.notes.stream().anyMatch(n -> n.startsWith("scan-only mode")), log.notes.toString());
            Files.writeString(a.resolve("hello.txt"), "seen by a scan", StandardCharsets.UTF_8);
            awaitCommits(log, 1);
        }
    }

    /**
     * The periodic scan is five minutes away in these settings, so a publication that arrives
     * within the deadline was retried for its own sake: no edit, no scan and no person asked.
     */
    @Test
    void aPublicationTheStorageRefusedIsRetriedOnceTheStorageAnswers() throws Exception {
        Path a = Files.createDirectories(dir.resolve("a"));
        ProviderFaults faults = new ProviderFaults();
        Log log = new Log();
        try (Workspace wa = init(a, "local-outage", faults)) {
            Files.writeString(a.resolve("hello.txt"), "written during the outage", StandardCharsets.UTF_8);
            faults.arm(ProviderFaults.Fault.PARTITION, ProviderFaults.Operation.PUT);
            try (LocalSync local = LocalSync.start(wa, FAST, log)) {
                await(() -> faults.hits() > 0, "the outage was met");
                assertEquals(0, log.commits(), log.published.toString());
                faults.heal();
                awaitCommits(log, 1);
                assertEquals(0, local.status().pending());
            }
        }
    }

    /** A full or throttled server is asked again at growing intervals, never at every quiet period. */
    @Test
    void aRefusalThatLastsIsRetriedAtGrowingIntervals() throws Exception {
        Path a = Files.createDirectories(dir.resolve("a"));
        ProviderFaults faults = new ProviderFaults();
        Log log = new Log();
        try (Workspace wa = init(a, "local-quota", faults)) {
            Files.writeString(a.resolve("hello.txt"), "does not fit", StandardCharsets.UTF_8);
            faults.arm(ProviderFaults.Fault.QUOTA, ProviderFaults.Operation.PUT);
            try (LocalSync local = LocalSync.start(wa, FAST, log)) {
                await(() -> !log.notes.isEmpty(), "the refusal was reported");
                Thread.sleep(6_000); // thirty quiet periods
                long attempts = log.notes.stream()
                        .filter(n -> n.startsWith("capture failed"))
                        .count();
                assertTrue(attempts <= 3, attempts + " attempts in six seconds: " + log.notes);
                faults.heal();
                local.retryNow();
                awaitCommits(log, 1);
            }
        }
    }

    private static void await(java.util.function.BooleanSupplier ok, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + DEADLINE_MS;
        while (!ok.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(ok.getAsBoolean(), what);
    }

    private static Workspace init(Path root, String store, ProviderFaults faults) {
        return Workspace.init(
                root,
                "memory",
                Map.of("store", store),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.of(List.of(faults.wrap(new MemoryStorageProviderFactory()))));
    }
}
