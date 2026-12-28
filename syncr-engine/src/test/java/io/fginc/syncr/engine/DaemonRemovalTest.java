package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Removing a folder ends its synchronization whatever the daemon was doing with it: opening it,
 * waiting to retry it, publishing from it or shutting down. Every interleaving is held by latches,
 * and each case checks the saved registry and what the repository holds afterwards.
 */
class DaemonRemovalTest {

    /** Where the history of the folder under test goes. */
    enum Mode {
        STORE,
        HYBRID,
        PEER
    }

    private static final long PATIENCE_SECONDS = 60;

    private Path dir;
    private Path config;
    private Path root;
    private Path pass;
    private String store;
    private Identifier repoId;

    @BeforeEach
    void createDirectories() throws IOException {
        // Unix-domain socket paths are limited to about 100 bytes, so the tree lives under /tmp when it exists
        // and the configuration directory has a short name: a Windows service account's own is 60 bytes long.
        Path tmp = Path.of("/tmp");
        dir = (Files.isDirectory(tmp)
                        ? Files.createTempDirectory(tmp, "syncr-r")
                        : Files.createTempDirectory("syncr-r"))
                .toRealPath();
        config = dir.resolve("c");
        root = Files.createDirectories(dir.resolve("root"));
        pass = Files.writeString(dir.resolve("pass"), Corpus.PASSPHRASE);
        store = "removal-" + dir.getFileName();
    }

    @AfterEach
    void cleanUp() throws IOException {
        MemoryStores.intercept(store, MemoryStores.Interceptor.NONE);
        MemoryStores.forget(store);
        deleteTree(dir);
    }

    private static void deleteTree(Path tree) throws IOException {
        try (Stream<Path> walk = Files.walk(tree)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        }
    }

    /** A point one thread reaches and stays at until the test lets it go. */
    private static final class Hold {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        void enter() {
            entered.countDown();
            boolean interrupted = false;
            while (true) {
                try {
                    if (!released.await(PATIENCE_SECONDS, TimeUnit.SECONDS)) {
                        throw new AssertionError("never released");
                    }
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }

        void awaitEntered() throws InterruptedException {
            assertTrue(entered.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the held point was never reached");
        }

        void release() {
            released.countDown();
        }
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

    private Roots.Entry withFile() {
        return new Roots.Entry(root, Optional.of(pass), Optional.empty());
    }

    private Roots register(Roots.Entry entry) throws IOException {
        Roots roots = Roots.load(config);
        roots.put(entry);
        roots.save();
        return roots;
    }

    /** Registered without a passphrase file, so opening it asks the daemon's passphrase source. */
    private Roots registerPrompting() throws IOException {
        return register(new Roots.Entry(root, Optional.empty(), Optional.empty()));
    }

    private static Daemon.PassphraseSource prompt(Hold hold) {
        return entry -> {
            hold.enter();
            return Optional.of(Corpus.PASSPHRASE.toCharArray());
        };
    }

    private static <T> CompletableFuture<T> async(Callable<T> work) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try {
                result.complete(work.call());
            } catch (Throwable e) {
                result.completeExceptionally(e);
            }
        });
        thread.setDaemon(true);
        thread.start();
        return result;
    }

    private static <T> T get(CompletableFuture<T> future) throws Exception {
        return future.get(PATIENCE_SECONDS, TimeUnit.SECONDS);
    }

    private void assertUnregistered() throws IOException {
        assertEquals(List.of(), Roots.load(config).entries(), "the saved registry");
    }

    /**
     * What a device that never met this one finds in the repository, by path. It opens the removed
     * folder first, which also proves that nobody holds its database any more.
     */
    private void assertPublished(Mode mode, long sequence, String... files) throws IOException {
        try (Workspace ws = open()) {
            assertEquals(sequence, ws.state().lastReserved(), "the last sequence this folder reserved");
            if (mode != Mode.STORE) {
                RetainedStore retained = ws.retainedStore().orElseThrow();
                assertEquals(
                        sequence,
                        retained.inventory(retained.generation(), 0, null, 100, 65_536).entries().stream()
                                .filter(e -> e.root().key().namespace().startsWith("commits/"))
                                .count(),
                        "the commits this folder offers its peers");
            }
        }
        if (mode == Mode.PEER) return;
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
        try (Stream<Path> found = Files.list(other)) {
            assertEquals(
                    Stream.of(files).sorted().toList(),
                    found.map(p -> p.getFileName().toString())
                            .filter(n -> !n.startsWith(".syncr"))
                            .sorted()
                            .toList(),
                    "the files another device receives");
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aFolderRemovedWhileItOpensAtStartupIsNeverHosted(Mode mode) throws Exception {
        init(mode);
        Hold passphrase = new Hold();
        try (Daemon daemon = Daemon.start(config, registerPrompting(), prompt(passphrase), RootSession.Listener.NONE)) {
            passphrase.awaitEntered();
            // Over the control socket, which has to keep answering while somebody types a passphrase.
            Daemon.Client client = Daemon.connect(config).orElseThrow();
            assertTrue(client.call("remove " + root).getFirst().startsWith("OK no longer hosting"));
            assertUnregistered();
            Files.writeString(root.resolve("after.txt"), "13 bytes long");

            passphrase.release();
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(PATIENCE_SECONDS)));

            assertEquals(List.of(), daemon.sessions());
            assertEquals(List.of(), daemon.unopened());
            assertEquals(List.of(), daemon.log().known(), "the event log still counts the folder");
            assertUnregistered();
            assertPublished(mode, 0);
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aFolderAddedAgainWhileItsFirstOpenIsStuckIsHostedOnce(Mode mode) throws Exception {
        init(mode);
        Hold passphrase = new Hold();
        try (Daemon daemon = Daemon.start(config, registerPrompting(), prompt(passphrase), RootSession.Listener.NONE)) {
            passphrase.awaitEntered();
            assertTrue(daemon.removeRoot(root));
            assertUnregistered();
            Files.writeString(root.resolve("after.txt"), "published once");

            RootSession added = get(async(() -> daemon.addRoot(withFile())));
            passphrase.release();
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(PATIENCE_SECONDS)));

            assertSame(added, daemon.session(root).orElseThrow(), "the stale open replaced the new session");
            assertEquals(List.of(), daemon.unopened(), "the stale open reported a failure of its own");
            added.syncNow();
            added.syncNow();
            assertEquals(List.of(withFile()), Roots.load(config).entries());
        }
        assertPublished(mode, 1, "after.txt");
    }

    /** The first open already holds the folder's database, so the new one has to wait for it to let go. */
    @Test
    void aFolderAddedAgainWaitsForTheSupersededOpenToReleaseIt() throws Exception {
        init(Mode.STORE);
        Hold bootstrap = holdNext(MemoryStores.Request.GET);
        try (Daemon daemon =
                Daemon.start(config, register(withFile()), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            bootstrap.awaitEntered();
            assertTrue(get(async(() -> daemon.removeRoot(root))), "removal waited for a slow open");
            assertUnregistered();

            CompletableFuture<RootSession> added = async(() -> daemon.addRoot(withFile()));
            bootstrap.release();
            RootSession session = get(added);

            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(PATIENCE_SECONDS)));
            assertEquals(List.of(session), daemon.sessions());
            assertEquals(List.of(), daemon.unopened());
            assertEquals(List.of(withFile()), Roots.load(config).entries());
        }
        assertPublished(Mode.STORE, 0);
    }

    @Test
    void aFolderRemovedWhileItIsBeingAddedIsNotHosted() throws Exception {
        init(Mode.STORE);
        Roots roots = Roots.load(config);
        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(PATIENCE_SECONDS)));
            Hold bootstrap = holdNext(MemoryStores.Request.GET);
            CompletableFuture<RootSession> added = async(() -> daemon.addRoot(withFile()));
            bootstrap.awaitEntered();
            assertTrue(get(async(() -> daemon.removeRoot(root))));
            Files.writeString(root.resolve("after.txt"), "13 bytes long");
            bootstrap.release();

            java.util.concurrent.ExecutionException refused =
                    assertThrows(java.util.concurrent.ExecutionException.class, () -> get(added));
            assertTrue(refused.getCause().getMessage().contains("was removed"), refused.toString());
            assertEquals(List.of(), daemon.sessions());
            assertUnregistered();
            assertPublished(Mode.STORE, 0);
        }
    }

    @Test
    void aFolderRemovedDuringItsRetryIsNotHosted() throws Exception {
        init(Mode.STORE);
        Hold retried = new Hold();
        AtomicInteger requests = new AtomicInteger();
        MemoryStores.intercept(store, (request, key) -> {
            int number = requests.getAndIncrement();
            if (number == 0) throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "offline at login");
            if (number == 1) retried.enter();
        });
        try (Daemon daemon =
                Daemon.start(config, register(withFile()), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            retried.awaitEntered();
            assertTrue(get(async(() -> daemon.removeRoot(root))), "removal waited for the retry");
            assertUnregistered();
            Files.writeString(root.resolve("after.txt"), "13 bytes long");
            retried.release();
        }
        // Closing the daemon waited for the retry, so its outcome is final here.
        assertUnregistered();
        assertPublished(Mode.STORE, 0);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aDaemonClosedWhileAFolderWaitsForItsPassphraseNeverHostsIt(Mode mode) throws Exception {
        init(mode);
        Hold passphrase = new Hold();
        Daemon daemon = Daemon.start(config, registerPrompting(), prompt(passphrase), RootSession.Listener.NONE);
        try {
            passphrase.awaitEntered();
            get(async(() -> {
                daemon.close();
                return null;
            }));
            Files.writeString(root.resolve("after.txt"), "13 bytes long");
        } finally {
            passphrase.release();
            daemon.close();
        }
        assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(PATIENCE_SECONDS)));
        assertEquals(List.of(), daemon.sessions());
        assertTrue(daemon.peerRuntime().isEmpty(), "peers were started on a closed daemon");
        assertEquals(1, Roots.load(config).entries().size(), "closing the daemon is not a removal");
        assertPublished(mode, 0);
    }

    @Test
    void aDaemonClosedWhileAFolderOpensLetsTheFolderGo() throws Exception {
        init(Mode.STORE);
        Files.writeString(root.resolve("before.txt"), "waits for the next daemon");
        Hold bootstrap = holdNext(MemoryStores.Request.GET);
        Daemon daemon =
                Daemon.start(config, register(withFile()), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE);
        bootstrap.awaitEntered();
        daemon.stop();
        CompletableFuture<Void> closed = async(() -> {
            daemon.close();
            return null;
        });
        bootstrap.release();
        get(closed);
        assertEquals(List.of(), daemon.sessions());
        assertEquals(1, Roots.load(config).entries().size(), "closing the daemon is not a removal");
        assertPublished(Mode.STORE, 0);
    }

    /**
     * A removal lets the publication in progress finish, and refuses the one queued behind it. The
     * listener is told of a publication while the root's lock is still held, which is where it stays.
     */
    @ParameterizedTest
    @EnumSource(Mode.class)
    void removalWaitsForThePublicationInProgressAndRefusesTheQueuedOne(Mode mode) throws Exception {
        init(mode);
        Files.writeString(root.resolve("before.txt"), "published");
        Hold publishing = new Hold();
        RootSession.Listener listener = new RootSession.Listener() {
            @Override
            public void published(Workspace ws, Publisher.Outcome outcome) {
                publishing.enter();
            }
        };
        try (Daemon daemon = Daemon.start(config, register(withFile()), Daemon.PassphraseSource.NONE, listener)) {
            publishing.awaitEntered();
            RootSession session = daemon.session(root).orElseThrow();
            Queued sync = new Queued(session, session::syncNow);
            Optional<Queued> turn = session.peerReplicator().map(replicator -> new Queued(session, replicator::apply));
            CompletableFuture<Boolean> removed = async(() -> daemon.removeRoot(root));
            // Closing refuses new work before it reports the local loop as stopped.
            until(() -> !session.status().local().running());
            assertFalse(removed.isDone(), "removal answered while the folder was still publishing");
            assertUnregistered();

            publishing.release();
            assertTrue(get(removed));
            Files.writeString(root.resolve("after.txt"), "13 bytes long");
            sync.assertRefused();
            turn.ifPresent(Queued::assertRefused);
            assertThrows(EngineException.class, session::syncNow);
            // A hybrid folder still owes this commit to its server; its peers can already have it.
            assertPublished(mode, 1, mode == Mode.HYBRID ? new String[0] : new String[] {"before.txt"});
        }
    }

    /** A publication too long to wait for stops between two objects, and the next session finishes it. */
    @Test
    void closingCutsALongPublicationAndTheNextSessionResumesIt() throws Exception {
        init(Mode.STORE);
        Files.write(root.resolve("large.bin"), Corpus.bytes(7, 3 * Corpus.SIZE.payloadCapacity()));
        Hold upload = holdNext(MemoryStores.Request.PUT);
        RootSession.Listener listener = new RootSession.Listener() {
            @Override
            public void note(Workspace ws, String note) {
                if (note.startsWith("closing: cut")) upload.release();
            }
        };
        RootSession session =
                RootSession.start(open(), LocalSync.Settings.defaults(), RemoteSync.Settings.defaults(), listener);
        upload.awaitEntered();
        session.close(Duration.ofMillis(500));

        assertPublished(Mode.STORE, 1);
        try (Workspace ws = open()) {
            Publisher.Outcome resumed = new Publisher(ws).publish();
            assertEquals(Optional.of(1L), resumed.seq());
            assertTrue(resumed.published(), resumed.toString());
        }
        deleteTree(dir.resolve("other"));
        assertPublished(Mode.STORE, 1, "large.bin");
    }

    /** Work that has joined the queue for the root's lock behind whoever holds it. */
    private static final class Queued {
        private final CompletableFuture<Throwable> outcome = new CompletableFuture<>();

        Queued(RootSession session, Callable<?> work) {
            Thread thread = new Thread(() -> {
                try {
                    work.call();
                    outcome.complete(null);
                } catch (Throwable e) {
                    outcome.complete(e);
                }
            });
            thread.setDaemon(true);
            thread.start();
            until(() -> session.coordinatorLock().hasQueuedThread(thread));
        }

        void assertRefused() {
            Throwable refusal =
                    outcome.orTimeout(PATIENCE_SECONDS, TimeUnit.SECONDS).join();
            assertInstanceOf(EngineException.class, refusal, "the queued work ran after the removal");
            assertTrue(refusal.getMessage().contains("no longer hosted"), refusal.toString());
        }
    }

    /** For a state no latch can report; it yields rather than sleeps, and fails when it never comes. */
    private static void until(java.util.function.BooleanSupplier reached) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
        while (!reached.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "the expected state never came");
            Thread.yield();
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void onlyTheCurrentGenerationMayChangeThePauseMarker(Mode mode) throws Exception {
        init(mode);
        new Pause(root).set();
        try (Daemon daemon =
                Daemon.start(config, register(withFile()), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(PATIENCE_SECONDS)));
            RootSession before = daemon.session(root).orElseThrow();
            assertEquals(Pause.Phase.PAUSED, before.phase());
            Files.writeString(root.resolve("held.txt"), "never publish while paused");
            assertTrue(daemon.removeRoot(root));
            assertEquals(Pause.Phase.REMOVED, before.phase());
            RootSession after = daemon.addRoot(withFile());
            assertEquals(Pause.Phase.PAUSED, after.phase());
            assertThrows(EngineException.class, before::resume);
            assertThrows(EngineException.class, before::syncNow);
            assertTrue(Pause.recorded(root));
            assertSame(after, daemon.session(root).orElseThrow());
        }
        assertPublished(mode, 0);
    }

    @Test
    void blockedUploadKeepsStatusAndAnotherRootResponsiveAndLimitsQueuedWork() throws Exception {
        init(Mode.STORE);
        Path other = Files.createDirectory(dir.resolve("independent"));
        String secondStore = store + "-other";
        Workspace.init(
                        other,
                        "memory",
                        Map.of("store", secondStore),
                        Corpus.PASSPHRASE.toCharArray(),
                        Corpus.SIZE,
                        Providers.discover())
                .close();
        register(withFile());
        Roots roots = register(new Roots.Entry(other, Optional.of(pass), Optional.empty()));
        new Pause(root).set();
        new Pause(other).set();
        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(PATIENCE_SECONDS)));
            var first = daemon.session(root).orElseThrow();
            var client = Daemon.connect(config).orElseThrow();
            Files.writeString(root.resolve("slow.txt"), "slow");
            Files.writeString(other.resolve("fast.txt"), "fast");
            Hold upload = holdNext(MemoryStores.Request.PUT);
            var requests = new java.util.ArrayList<CompletableFuture<List<String>>>();
            requests.add(async(() -> client.call("sync " + root)));
            try {
                upload.awaitEntered();
                for (int i = 1; i < ControlRequests.PER_ROOT; i++) {
                    requests.add(async(() -> client.call("sync " + root)));
                }
                until(() -> first.manualSyncs() == ControlRequests.PER_ROOT);
                assertTrue(client.send("sync " + root).getFirst().contains("BUSY"));
                String status = client.call("status-json").getLast();
                assertTrue(status.contains("\"manualSyncs\":" + ControlRequests.PER_ROOT), status);
                String response = client.call("sync-json " + other).getLast();
                assertTrue(response.contains("\"state\":\"COMPLETE\""), response);
                assertTrue(requests.stream().noneMatch(CompletableFuture::isDone));
            } finally {
                upload.release();
            }
            for (var request : requests) assertTrue(get(request).getFirst().startsWith("OK"));
            assertEquals(0, first.manualSyncs());
        } finally {
            MemoryStores.forget(secondStore);
        }
        assertPublished(Mode.STORE, 1, "slow.txt");
    }

    @Test
    void shutdownReleasesAnIncompleteSocketRequest() throws Exception {
        try (Daemon daemon = Daemon.start(
                        config, Roots.load(config), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE);
                var stalled = java.nio.channels.SocketChannel.open(
                        java.net.UnixDomainSocketAddress.of(config.resolve(Daemon.SOCKET)))) {
            assertTrue(stalled.isConnected());
            var client = Daemon.connect(config).orElseThrow();
            assertEquals("OK stopping", client.call("stop").getFirst());
            daemon.awaitStop();
        }
    }

    /** Holds the next request of this kind the store receives, and only that one. */
    private Hold holdNext(MemoryStores.Request kind) {
        Hold hold = new Hold();
        AtomicBoolean armed = new AtomicBoolean(true);
        MemoryStores.intercept(store, (request, key) -> {
            if (request == kind && armed.compareAndSet(true, false)) hold.enter();
        });
        return hold;
    }

    private Workspace open() {
        return Workspace.open(root, Corpus.PASSPHRASE.toCharArray(), Providers.discover(), Credentials.none());
    }
}
