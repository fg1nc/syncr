package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.testkit.MemoryStores;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A folder with direct devices and a storage sends a local change to the storage at once: the
 * device may go to sleep long before the next scheduled pass, which here is an hour away.
 */
class HybridPromptDeliveryTest {

    private static final long PATIENCE_SECONDS = 30;

    private static final LocalSync.Settings ON_SIGNAL = new LocalSync.Settings(
            Duration.ofMillis(50),
            Duration.ofMillis(500),
            Duration.ofHours(1),
            Duration.ofMillis(200),
            Duration.ofHours(1));

    private static final RemoteSync.Settings HOURLY =
            new RemoteSync.Settings(Duration.ofHours(1), 0, Duration.ofHours(1), Duration.ofHours(1));

    @TempDir
    Path dir;

    private Path root;
    private String store;
    private Identifier repoId;
    private final AtomicInteger published = new AtomicInteger();

    @BeforeEach
    void createFolder() throws IOException {
        Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "retained history requires POSIX file attribute views");
        root = Files.createDirectories(dir.resolve("root"));
        store = "prompt-" + dir.getFileName();
    }

    @AfterEach
    void forgetStore() {
        MemoryStores.intercept(store, MemoryStores.Interceptor.NONE);
        MemoryStores.forget(store);
    }

    private RootSession start(boolean longPoll) throws IOException {
        Map<String, String> config = Map.of("store", store, "longPoll", Boolean.toString(longPoll));
        try (Workspace ws = Workspace.initPeer(root, Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE)) {
            repoId = ws.config().repoId();
        }
        Workspace.attachBackend(
                        root,
                        "memory",
                        config,
                        Corpus.PASSPHRASE.toCharArray(),
                        Providers.discover(),
                        Credentials.none())
                .close();
        return RootSession.start(open(), ON_SIGNAL, HOURLY, new RootSession.Listener() {
            @Override
            public void published(Workspace ws, Publisher.Outcome outcome) {
                if (outcome.published()) published.incrementAndGet();
            }
        });
    }

    private Workspace open() {
        return Workspace.open(root, Corpus.PASSPHRASE.toCharArray(), Providers.discover(), Credentials.none());
    }

    private static void await(String what, java.util.function.BooleanSupplier reached) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
        while (!reached.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "timed out waiting for " + what);
            Thread.sleep(10);
        }
    }

    private boolean delivered(RootSession session, int commits) {
        return published.get() >= commits
                && session.status().backend().orElseThrow().complete();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aLocalChangeReachesTheStorageWithoutWaitingForTheNextPass(boolean longPoll) throws Exception {
        Files.writeString(root.resolve("first.txt"), "one");
        try (RootSession session = start(longPoll)) {
            await("the first delivery", () -> delivered(session, 1));
            if (longPoll) {
                await(
                        "the storage's own wait",
                        () -> session.status().remote().detection().equals("long polling"));
            }
            Thread.sleep(500); // the loop is asleep, or blocked on the storage's wait

            Files.writeString(root.resolve("second.txt"), "two");
            await("the second delivery", () -> delivered(session, 2));

            Path other = Files.createDirectories(dir.resolve("other"));
            try (Workspace ws = Workspace.connect(
                    other,
                    "memory",
                    Map.of("store", store),
                    repoId,
                    Corpus.PASSPHRASE.toCharArray(),
                    Providers.discover())) {
                new Indexer(ws).poll();
                new Applier(ws).apply();
            }
            assertEquals("two", Files.readString(other.resolve("second.txt")));
        }
    }

    @Test
    void closingDoesNotWaitForTheStoragesOwnWait() throws Exception {
        Files.writeString(root.resolve("first.txt"), "one");
        RootSession session = start(true);
        await("the first delivery", () -> delivered(session, 1));
        await(
                "the storage's own wait",
                () -> session.status().remote().detection().equals("long polling"));
        Thread.sleep(500);
        long before = System.nanoTime();
        session.close();
        long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - before);
        assertTrue(seconds < 8, "closing took " + seconds + " s");
    }

    @Test
    void whatTheStorageRefusedGoesUpWithTheNextChange() throws Exception {
        Files.writeString(root.resolve("first.txt"), "one");
        try (RootSession session = start(false)) {
            await("the first delivery", () -> delivered(session, 1));
            MemoryStores.intercept(store, (request, key) -> {
                throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "the storage is away");
            });
            Files.writeString(root.resolve("second.txt"), "two");
            await(
                    "the commit to be owed",
                    () -> published.get() >= 2
                            && session.status().backend().orElseThrow().detail() != null);
            assertEquals(1, session.status().backend().orElseThrow().pending());

            MemoryStores.intercept(store, MemoryStores.Interceptor.NONE);
            Files.writeString(root.resolve("third.txt"), "three");
            await("everything owed", () -> delivered(session, 3));
        }
    }

    @Test
    void editsDuringAnOutageLeaveTheBackoffAlone() throws Exception {
        start(false).close();
        ReentrantLock lock = new ReentrantLock();
        try (Workspace ws = open();
                RemoteSync remote = RemoteSync.start(ws, lock, HOURLY, RemoteSync.Listener.NONE)) {
            await("the first pass", () -> remote.status().lastPoll().isAfter(Instant.EPOCH));
            lock.lock();
            try {
                remote.fail("the storage is away");
                Files.writeString(root.resolve("first.txt"), "one");
                assertTrue(new Publisher(ws).publish().published());
            } finally {
                lock.unlock();
            }
            remote.deliverSoon();
            Thread.sleep(500);
            assertEquals(1, pending(ws, lock), "a queued commit must wait for the backoff");
            remote.syncNow();
            await("the pass a person asked for", () -> pending(ws, lock) == 0);
        }
    }

    private static long pending(Workspace ws, ReentrantLock lock) {
        lock.lock();
        try {
            return new BackendDelivery(ws).status().pending();
        } finally {
            lock.unlock();
        }
    }

    /** More commits than one bounded turn takes, retained while nothing was delivering. */
    @Test
    void aBacklogGoesUpWithTheNextLocalChange() throws Exception {
        try (RootSession session = start(false)) {
            await("the first pass", () -> session.status().remote().lastPoll().isAfter(Instant.EPOCH));
            session.coordinatorLock().lock();
            try {
                for (int i = 0; i < 20; i++) {
                    Files.writeString(root.resolve("file-" + i), "content " + i);
                    assertTrue(new Publisher(session.workspace()).publish().published());
                }
            } finally {
                session.coordinatorLock().unlock();
            }
            Files.writeString(root.resolve("last.txt"), "last");
            await("the backlog", () -> delivered(session, 1));
            assertEquals(1, session.status().remote().polls(), "delivery lists nothing");
        }
    }
}
