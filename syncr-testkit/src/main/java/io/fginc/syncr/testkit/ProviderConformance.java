package io.fginc.syncr.testkit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The contract every provider passes before it ships (STORAGE-PLUGINS.md,
 * "Provider acceptance"). A provider module extends this class and returns a
 * fresh, empty session from {@link #open()} and a second session on that same
 * repository from {@link #openPeer()}; the tests then pin the minimum contract
 * and every advertised capability.
 *
 * <p>Fault behaviour (partial visibility, lost responses, stale listings) is
 * exercised by the simulator against {@link FaultyProvider}; real providers
 * additionally run their protocol-specific integration suites.
 */
public abstract class ProviderConformance {

    protected static final String NS = "commits";
    private static final int MAX = 64 * 1024 * 1024;
    private static final int RACE_WRITERS = 4;
    private static final int RACE_ROUNDS = 25;
    private static final int RACE_WAIT_SECONDS = 2;

    private StorageProvider provider;

    /** A fresh session on an empty repository. */
    protected abstract StorageProvider open();

    /** Another, independent session on the repository the latest {@link #open()} returned. */
    protected abstract StorageProvider openPeer();

    protected StorageProvider provider() {
        return provider;
    }

    @BeforeEach
    void openProvider() {
        provider = open();
    }

    @AfterEach
    void closeProvider() {
        provider.close();
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private List<String> listAll(String namespace) {
        List<String> names = new ArrayList<>();
        Optional<String> token = Optional.empty();
        int pages = 0;
        do {
            ListPage page = provider.list(namespace, token);
            names.addAll(page.names());
            token = page.nextToken();
            pages++;
            assertTrue(pages < 10_000, "pagination never ends");
        } while (token.isPresent());
        return names;
    }

    @Test
    public void capabilitiesAreDeclared() {
        assertNotNull(provider.capabilities());
    }

    @Test
    public void emptyNamespaceListsNothing() {
        assertTrue(listAll("never-used").isEmpty());
    }

    @Test
    public void roundTripIsByteExact() {
        ObjectKey key = new ObjectKey(NS, "k1");
        assertEquals(PutOutcome.CONFIRMED, provider.put(key, bytes("payload")));
        assertArrayEquals(bytes("payload"), provider.getBytes(key, MAX));
        assertEquals(List.of("k1"), listAll(NS));
    }

    @Test
    public void emptyObjectRoundTrips() {
        ObjectKey key = new ObjectKey(NS, "empty");
        assertEquals(PutOutcome.CONFIRMED, provider.put(key, new byte[0]));
        assertEquals(0, provider.getBytes(key, MAX).length);
        assertTrue(listAll(NS).contains("empty"));
    }

    @Test
    public void largeObjectStreamsBothWays() {
        byte[] big = new byte[3 * 1024 * 1024 + 17];
        new Random(7).nextBytes(big);
        ObjectKey key = new ObjectKey(NS, "big");
        assertEquals(PutOutcome.CONFIRMED, provider.put(key, big));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertEquals(big.length, provider.get(key, out, MAX));
        assertArrayEquals(big, out.toByteArray());
    }

    @Test
    public void paginationCoversEveryNameAfterDeduplication() {
        Set<String> expected = new TreeSet<>();
        for (int i = 0; i < 25; i++) {
            String name = "obj-" + String.format("%03d", i);
            provider.put(new ObjectKey(NS, name), bytes("v" + i));
            expected.add(name);
        }
        List<String> listed = listAll(NS);
        assertEquals(expected, new TreeSet<>(new LinkedHashSet<>(listed)), "every name appears at least once");
    }

    @Test
    public void paginationCoversEveryChildNamespaceAfterDeduplication() {
        Set<String> expected = new TreeSet<>();
        for (int i = 0; i < 25; i++) {
            String actor = "actor-" + String.format("%03d", i);
            provider.put(new ObjectKey(NS + "/" + actor + "/0", "commit"), bytes("v" + i));
            expected.add(actor);
        }
        // A backend may paginate folders together with files, in any order.
        provider.put(new ObjectKey(NS, "a-direct-object"), bytes("first"));
        provider.put(new ObjectKey(NS, "z-direct-object"), bytes("last"));
        Set<String> children = new TreeSet<>();
        Set<String> names = new TreeSet<>();
        Optional<String> token = Optional.empty();
        int pages = 0;
        do {
            ListPage page = provider.list(NS, token);
            children.addAll(page.childNamespaces());
            names.addAll(page.names());
            token = page.nextToken();
            assertTrue(++pages < 10_000, "pagination never ends");
        } while (token.isPresent());
        assertEquals(expected, children, "every actor is discoverable, including folders on continuation pages");
        assertEquals(Set.of("a-direct-object", "z-direct-object"), names);
    }

    @Test
    public void missingObjectIsNotFound() {
        StorageException e =
                assertThrows(StorageException.class, () -> provider.getBytes(new ObjectKey(NS, "missing"), MAX));
        assertEquals(FailureKind.NOT_FOUND, e.kind());
        assertTrue(e.kind().isTransient(), "absence may be temporary on a weak store");
    }

    /** The engine runs this many transfers at once, over namespaces that nobody has created yet. */
    @Test
    public void transfersOverlapAsFarAsTheProviderAllows() throws Exception {
        int width = provider.parallelTransfers();
        assertTrue(width >= 1, "a provider serves at least one transfer: " + width);
        int objects = width * 6;
        List<Future<byte[]>> stored = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(width)) {
            for (int i = 0; i < objects; i++) {
                byte[] content = new byte[100_000];
                new java.util.Random(i).nextBytes(content);
                ObjectKey key = new ObjectKey("objects/n" + i % 5, "o" + i);
                stored.add(pool.submit(() -> {
                    assertEquals(PutOutcome.CONFIRMED, provider.put(key, content));
                    assertArrayEquals(content, provider.getBytes(key, MAX));
                    return content;
                }));
            }
            for (int i = 0; i < objects; i++) {
                assertArrayEquals(
                        stored.get(i).get(), provider.getBytes(new ObjectKey("objects/n" + i % 5, "o" + i), MAX));
            }
        }
    }

    @Test
    public void identicalRetryIsAccepted() {
        ObjectKey key = new ObjectKey(NS, "retry");
        provider.put(key, bytes("same"));
        PutOutcome again = provider.put(key, bytes("same"));
        assertTrue(again == PutOutcome.CONFIRMED || again == PutOutcome.UNKNOWN, "retry is never a failure: " + again);
        assertArrayEquals(bytes("same"), provider.getBytes(key, MAX));
    }

    @Test
    public void differentBytesUnderAnExistingNameAreRefused() {
        ObjectKey key = new ObjectKey(NS, "fixed");
        provider.put(key, bytes("first"));
        StorageException e = assertThrows(StorageException.class, () -> provider.put(key, bytes("second")));
        assertEquals(FailureKind.INTEGRITY_FAILURE, e.kind());
        assertArrayEquals(bytes("first"), provider.getBytes(key, MAX), "the original object is untouched");
    }

    /** What a put does about a name another session stores while the put is running. */
    protected enum RacingWriters {
        /** Never replaced, however close the two are: one writer wins and the others are told. */
        EXCLUDED,
        /** Respected when it was stored before this put publishes; two publications at one instant can both succeed. */
        DETECTED,
        /** Possibly replaced, or reported as some other failure. Correctness rests on unique names alone. */
        NOT_GUARANTEED
    }

    /**
     * What this provider guarantees against its test server. The default demands the full contract.
     * Override it only to declare a limitation, say why, and record it in STORAGE-PLUGINS.md: the
     * cases it excuses then still check that the name holds one writer's complete bytes.
     */
    protected RacingWriters racingWriters() {
        return RacingWriters.EXCLUDED;
    }

    /** Runs {@code action} the first time the source is opened, when the provider has already looked for the name. */
    private static ReplayableSource onFirstOpen(byte[] content, Action action) {
        AtomicBoolean opened = new AtomicBoolean();
        return () -> {
            if (opened.compareAndSet(false, true)) {
                action.run();
            }
            return new ByteArrayInputStream(content);
        };
    }

    private static boolean confirms(java.util.function.Supplier<PutOutcome> put) {
        try {
            return put.get() == PutOutcome.CONFIRMED;
        } catch (StorageException refused) {
            return false;
        }
    }

    @FunctionalInterface
    private interface Action {
        void run() throws IOException;
    }

    @Test
    public void aNameStoredByAnotherSessionDuringAPutKeepsItsFirstBytes() {
        ObjectKey key = new ObjectKey(NS, "contended");
        byte[] first = {1};
        byte[] second = {2};
        try (StorageProvider peer = openPeer()) {
            AtomicBoolean peerStored = new AtomicBoolean();
            ReplayableSource source = onFirstOpen(second, () -> peerStored.set(confirms(() -> peer.put(key, first))));
            if (racingWriters() != RacingWriters.NOT_GUARANTEED) {
                StorageException e = assertThrows(StorageException.class, () -> provider.put(key, source, 1));
                assertEquals(FailureKind.INTEGRITY_FAILURE, e.kind(), e.getMessage());
                assertTrue(peerStored.get(), "the other session stored its bytes");
                assertArrayEquals(first, provider.getBytes(key, MAX), "the first object is untouched");
                assertArrayEquals(first, peer.getBytes(key, MAX));
            } else {
                boolean stored = confirms(() -> provider.put(key, source, 1));
                assertTrue(stored || peerStored.get(), "one of the two gets through");
                assertEquals(1, provider.getBytes(key, MAX).length);
            }
            assertEquals(List.of("contended"), listAll(NS));
        }
    }

    @Test
    public void identicalBytesStoredByAnotherSessionDuringAPutAreARetry() {
        ObjectKey key = new ObjectKey(NS, "contended");
        byte[] content = bytes("the same bytes");
        try (StorageProvider peer = openPeer()) {
            AtomicBoolean peerStored = new AtomicBoolean();
            ReplayableSource source =
                    onFirstOpen(content, () -> peerStored.set(confirms(() -> peer.put(key, content))));
            if (racingWriters() != RacingWriters.NOT_GUARANTEED) {
                assertEquals(PutOutcome.CONFIRMED, provider.put(key, source, content.length));
                assertTrue(peerStored.get(), "the other session stored its bytes");
            } else {
                boolean stored = confirms(() -> provider.put(key, source, content.length));
                assertTrue(stored || peerStored.get(), "one of the two gets through");
            }
            assertArrayEquals(content, provider.getBytes(key, MAX));
            assertEquals(List.of("contended"), listAll(NS));
        }
    }

    /** Independent sessions that all looked for the name, found nothing and hold different bytes. */
    @Test
    public void simultaneousWritersOfDifferentBytesHaveOneWinner() throws Exception {
        int objects = 0;
        for (int round = 0; round < RACE_ROUNDS; round++) {
            ObjectKey key = new ObjectKey(NS, "race-" + round);
            List<byte[]> contents = new ArrayList<>();
            for (int writer = 0; writer < RACE_WRITERS; writer++) {
                byte[] content = new byte[40_000];
                java.util.Arrays.fill(content, (byte) (writer + 1));
                contents.add(content);
            }
            List<Optional<FailureKind>> results = race(key, contents);
            if (racingWriters() == RacingWriters.NOT_GUARANTEED && !results.contains(Optional.<FailureKind>empty())) {
                continue; // each was turned away by another's upload in progress
            }
            byte[] stored = provider.getBytes(key, MAX);
            int winner = stored.length == 0 ? -1 : stored[0] - 1;
            assertTrue(winner >= 0 && winner < RACE_WRITERS, "somebody's bytes are stored");
            assertArrayEquals(contents.get(winner), stored, "one writer's complete bytes, never a mixture");
            objects++;
            if (racingWriters() == RacingWriters.EXCLUDED) {
                for (int writer = 0; writer < RACE_WRITERS; writer++) {
                    assertEquals(
                            writer == winner ? Optional.empty() : Optional.of(FailureKind.INTEGRITY_FAILURE),
                            results.get(writer),
                            "round " + round + ", writer " + writer + ", winner " + winner);
                }
            }
        }
        assertEquals(objects, new TreeSet<>(listAll(NS)).size(), "no upload is left in the listing");
    }

    @Test
    public void simultaneousWritersOfIdenticalBytesAllSucceed() throws Exception {
        byte[] content = new byte[40_000];
        new Random(3).nextBytes(content);
        int stored = 0;
        for (int round = 0; round < RACE_ROUNDS; round++) {
            ObjectKey key = new ObjectKey(NS, "race-" + round);
            List<Optional<FailureKind>> results = race(key, java.util.Collections.nCopies(RACE_WRITERS, content));
            if (racingWriters() != RacingWriters.NOT_GUARANTEED) {
                assertEquals(java.util.Collections.nCopies(RACE_WRITERS, Optional.empty()), results);
            } else if (!results.contains(Optional.<FailureKind>empty())) {
                continue; // each was turned away by another's upload in progress
            }
            assertArrayEquals(content, provider.getBytes(key, MAX));
            stored++;
        }
        assertEquals(stored, new TreeSet<>(listAll(NS)).size(), "no upload is left in the listing");
    }

    /** One put per content, each on its own session, released together; the failure of each, empty when confirmed. */
    private List<Optional<FailureKind>> race(ObjectKey key, List<byte[]> contents) throws Exception {
        CyclicBarrier together = new CyclicBarrier(contents.size());
        List<Future<Optional<FailureKind>>> puts = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(contents.size())) {
            for (byte[] content : contents) {
                puts.add(pool.submit(() -> {
                    try (StorageProvider session = openPeer()) {
                        ReplayableSource source = onFirstOpen(content, () -> {
                            try {
                                together.await(RACE_WAIT_SECONDS, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                throw new IOException(e);
                            } catch (BrokenBarrierException | TimeoutException e) {
                                // A server that locks names turned a writer away before it got here.
                            }
                        });
                        assertEquals(PutOutcome.CONFIRMED, session.put(key, source, content.length));
                        return Optional.empty();
                    } catch (StorageException e) {
                        return Optional.of(e.kind());
                    }
                }));
            }
            List<Optional<FailureKind>> results = new ArrayList<>();
            for (Future<Optional<FailureKind>> put : puts) {
                results.add(put.get());
            }
            return results;
        }
    }

    @Test
    public void declaredLengthMustMatchTheSource() {
        ObjectKey key = new ObjectKey(NS, "short");
        StorageException e = assertThrows(
                StorageException.class,
                () -> provider.put(key, io.fginc.syncr.storage.spi.ReplayableSource.of(bytes("abc")), 5));
        assertEquals(FailureKind.INTEGRITY_FAILURE, e.kind());
        assertFalse(listAll(NS).contains("short"), "nothing was stored under the name");
    }

    @Test
    public void boundedReadRefusesAnOversizedObject() {
        ObjectKey key = new ObjectKey(NS, "oversized");
        provider.put(key, bytes("0123456789"));
        StorageException e = assertThrows(StorageException.class, () -> provider.getBytes(key, 4));
        assertEquals(FailureKind.INTEGRITY_FAILURE, e.kind());
        assertArrayEquals(bytes("0123456789"), provider.getBytes(key, 10), "exactly the bound is fine");
    }

    @Test
    public void namespacesAreIsolated() {
        provider.put(new ObjectKey("objects", "shared-name"), bytes("data"));
        provider.put(new ObjectKey(NS, "shared-name"), bytes("commit"));
        assertArrayEquals(bytes("data"), provider.getBytes(new ObjectKey("objects", "shared-name"), MAX));
        assertArrayEquals(bytes("commit"), provider.getBytes(new ObjectKey(NS, "shared-name"), MAX));
        assertEquals(List.of("shared-name"), listAll("objects"));
    }

    @Test
    public void unadvertisedLongPollFailsClearly() {
        if (provider.capabilities().longPoll()) {
            return;
        }
        assertTrue(provider.changeCursor(NS).isEmpty());
        StorageException e =
                assertThrows(StorageException.class, () -> provider.awaitChange("cursor", Duration.ofMillis(1)));
        assertEquals(FailureKind.UNSUPPORTED, e.kind(), e.getMessage());
    }

    @Test
    public void deleteFollowsTheAdvertisedCapability() {
        ObjectKey key = new ObjectKey(NS, "doomed");
        provider.put(key, bytes("x"));
        if (provider.capabilities().delete()) {
            provider.delete(key);
            StorageException e = assertThrows(StorageException.class, () -> provider.getBytes(key, MAX));
            assertEquals(FailureKind.NOT_FOUND, e.kind());
            assertFalse(listAll(NS).contains("doomed"));
        } else {
            StorageException e = assertThrows(StorageException.class, () -> provider.delete(key));
            assertEquals(FailureKind.UNSUPPORTED, e.kind());
            assertArrayEquals(bytes("x"), provider.getBytes(key, MAX));
        }
    }

    @Test
    public void changeTokenMovesWhenADirectChildAppearsIfSupported() throws InterruptedException {
        Optional<String> before = provider.changeToken("probed");
        provider.put(new ObjectKey("probed", "one"), bytes("1"));
        Optional<String> after = provider.changeToken("probed");
        if (before.isEmpty() && after.isEmpty()) {
            return; // the backend cannot tell cheaply; callers enumerate instead
        }
        assertTrue(after.isPresent(), "once a namespace exists its token is known");
        assertNotEquals(before, after, "creating the first entry moves the token");
        Optional<String> unrelated = provider.changeToken("probed");
        assertEquals(after, unrelated, "nothing changed, same token");
        Thread.sleep(1_100); // some backends stamp directories in whole seconds
        provider.put(new ObjectKey("probed", "two"), bytes("2"));
        assertNotEquals(after, provider.changeToken("probed"), "a second entry moves it again");
        assertEquals(
                provider.changeToken("elsewhere"), provider.changeToken("elsewhere"), "absent namespaces are stable");
    }

    @Test
    public void closeIsIdempotent() {
        provider.close();
        provider.close();
    }

    @Test
    public void childNamespacesAreListed() {
        provider.put(new ObjectKey("commits/actor1/0", "00000000000000000001"), bytes("c"));
        provider.put(new ObjectKey("commits/actor2/0", "00000000000000000001"), bytes("c"));
        provider.put(new ObjectKey("commits", "stray"), bytes("s"));
        ListPage top = provider.list("commits", Optional.empty());
        assertEquals(
                List.of("actor1", "actor2"),
                top.childNamespaces().stream().sorted().toList());
        assertEquals(List.of("stray"), top.names());
        assertEquals(
                List.of("0"), provider.list("commits/actor1", Optional.empty()).childNamespaces());
        assertTrue(provider.list("commits/actor1/0", Optional.empty())
                .childNamespaces()
                .isEmpty());
    }
}
