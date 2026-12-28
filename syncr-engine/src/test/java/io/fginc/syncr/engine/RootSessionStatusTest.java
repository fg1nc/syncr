package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.storage.spi.Providers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A status read reports on the root's work; it must never wait for it. The web interface polls
 * status every two seconds, and the first sync of a newly added folder holds the root's lock for
 * the length of its upload. A status call that queued behind that sync parked one of the four
 * request threads per poll, so within seconds the whole interface stopped answering — buttons,
 * the other folders and static assets alike — until the sync finished.
 */
class RootSessionStatusTest {

    @TempDir
    Path dir;

    private static final LocalSync.Settings QUIET = new LocalSync.Settings(
            Duration.ofSeconds(5),
            Duration.ofSeconds(5),
            Duration.ofMinutes(5),
            Duration.ofSeconds(5),
            Duration.ofHours(1));

    private static final RemoteSync.Settings RARELY =
            new RemoteSync.Settings(Duration.ofMinutes(5), 0.2, Duration.ofSeconds(5));

    @Test
    void statusAnswersWhileASyncHoldsTheRootLock() throws Exception {
        Path root = Files.createDirectories(dir.resolve("a"));
        Workspace ws = Workspace.init(
                root,
                "memory",
                Map.of("store", "status-" + dir.getFileName()),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover());
        Files.writeString(root.resolve("notes.txt"), "hello");
        new Publisher(ws).publish();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // A daemon thread: a regression leaves this one parked on the lock, and a parked
        // non-daemon thread would hang the test JVM instead of failing the test.
        ExecutorService poller = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "status-poll");
            thread.setDaemon(true);
            return thread;
        });
        try (RootSession session = RootSession.start(ws, QUIET, RARELY, RootSession.Listener.NONE)) {
            ReentrantLock lock = session.coordinatorLock();
            Thread sync = new Thread(
                    () -> {
                        lock.lock();
                        try {
                            held.countDown();
                            release.await();
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        } finally {
                            lock.unlock();
                        }
                    },
                    "stands-in-for-a-sync");
            sync.setDaemon(true);
            sync.start();
            try {
                assertTrue(held.await(10, TimeUnit.SECONDS), "the stand-in never took the lock");

                Future<RootSession.Status> polled = poller.submit(session::status);
                // Two seconds is the interface's own polling interval: any slower and one poll is
                // still outstanding when the next fires, which is how the page ran out of threads.
                RootSession.Status status = polled.get(2, TimeUnit.SECONDS);
                assertEquals(root, status.root());
                assertEquals(0, status.conflicts());

                // The page reads these while a large file uploads.
                var listing = poller.submit(() -> session.browse(java.util.Optional.empty()))
                        .get(2, TimeUnit.SECONDS);
                assertEquals("notes.txt", listing.entries().getFirst().name());
                assertEquals(
                        1,
                        poller.submit(() -> session.history(new RepositoryPath("notes.txt")))
                                .get(2, TimeUnit.SECONDS)
                                .size());
                assertEquals(
                        java.util.List.of(), poller.submit(session::conflicts).get(2, TimeUnit.SECONDS));
            } finally {
                // Before the session is closed: closing a root takes the same lock, so a failure
                // above would otherwise deadlock the teardown rather than report itself.
                release.countDown();
                sync.join(10_000);
                poller.shutdownNow();
            }

            // With the lock free the count is read again rather than repeated from the last read.
            assertEquals(0, session.status().conflicts());
        }
    }
}
