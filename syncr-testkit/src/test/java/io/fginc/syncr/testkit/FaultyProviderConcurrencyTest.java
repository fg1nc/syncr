package io.fginc.syncr.testkit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.StorageException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The memory fixture is also used by real background threads, outside the single-threaded simulator. */
class FaultyProviderConcurrencyTest {

    private static final int ROUNDS = 256;
    private final SharedStore store = new SharedStore();
    private final VirtualClock clock = new VirtualClock();
    private final FaultStats stats = new FaultStats();

    private FaultyProvider session(long seed) {
        return new FaultyProvider(store, clock, new Random(seed), FaultConfig.none(), stats);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    @Timeout(30)
    void concurrentSessionsCanObserveAndPublishWithoutBreakingImmutability() throws Exception {
        FaultyProvider first = session(1);
        FaultyProvider second = session(2);
        FaultyProvider reader = session(3);
        FaultyProvider waiter = session(4);
        reader.enableLongPoll();
        waiter.enableLongPoll();
        ObjectKey anchor = new ObjectKey("commits", "anchor");
        byte[] stable = bytes("unchanged while other sessions publish");
        first.put(anchor, stable);
        // A populated namespace map makes iteration overlap later insertions rather than only empty-store reads.
        Set<String> expectedChildren = new TreeSet<>();
        for (int i = 0; i < ROUNDS; i++) {
            String namespace = "seed-" + i;
            first.put(new ObjectKey("commits/" + namespace, "value"), bytes(namespace));
            expectedChildren.add(namespace);
        }
        String before = waiter.changeCursor("commits").orElseThrow();
        ExecutorService threads = Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "provider-concurrency-test");
            thread.setDaemon(true);
            return thread;
        });
        try {
            CountDownLatch waiting = new CountDownLatch(1);
            Future<Boolean> changed = threads.submit(() -> {
                waiting.countDown();
                return waiter.awaitChange(before, Duration.ofSeconds(5));
            });
            assertTrue(waiting.await(5, TimeUnit.SECONDS), "the long-poll session started");
            CyclicBarrier round = new CyclicBarrier(3);
            Future<List<Boolean>> firstWrites = threads.submit(() -> write(first, "first", round));
            Future<List<Boolean>> secondWrites = threads.submit(() -> write(second, "second", round));
            Future<Integer> reads = threads.submit(() -> {
                for (int i = 0; i < ROUNDS; i++) {
                    round.await(5, TimeUnit.SECONDS);
                    reader.changeCursor("commits").orElseThrow();
                    reader.list("commits", Optional.empty());
                    assertArrayEquals(stable, reader.getBytes(anchor, 100));
                }
                return ROUNDS;
            });
            List<Boolean> firstResults = firstWrites.get(15, TimeUnit.SECONDS);
            List<Boolean> secondResults = secondWrites.get(15, TimeUnit.SECONDS);
            assertEquals(ROUNDS, reads.get(15, TimeUnit.SECONDS));
            assertTrue(changed.get(5, TimeUnit.SECONDS), "waiting must release the store so writers can publish");
            assertNotEquals(before, reader.changeCursor("commits").orElseThrow());
            for (int i = 0; i < ROUNDS; i++) {
                assertNotEquals(firstResults.get(i), secondResults.get(i), "one immutable writer wins round " + i);
                String winner = firstResults.get(i) ? "first" : "second";
                ObjectKey key = new ObjectKey("commits/actor-" + i, "value");
                byte[] expected = bytes(winner + "-" + i);
                assertArrayEquals(expected, reader.getBytes(key, 100));
                assertEquals(PutOutcome.CONFIRMED, reader.put(key, expected), "identical retries remain accepted");
                expectedChildren.add("actor-" + i);
            }
            Set<String> children = new TreeSet<>();
            Set<String> names = new TreeSet<>();
            Optional<String> token = Optional.empty();
            int pages = 0;
            do {
                ListPage page = reader.list("commits", token);
                children.addAll(page.childNamespaces());
                names.addAll(page.names());
                token = page.nextToken();
                assertTrue(++pages <= ROUNDS + 1, "pagination terminates after the writers join");
            } while (token.isPresent());
            assertEquals(expectedChildren, children, "all published namespaces remain discoverable");
            assertEquals(Set.of("anchor"), names);
            assertEquals(2 * ROUNDS + 1, store.allComplete().size(), "no successful write was lost or duplicated");
        } finally {
            threads.shutdownNow();
            assertTrue(threads.awaitTermination(5, TimeUnit.SECONDS), "all fixture workers stop");
        }
    }

    private static List<Boolean> write(FaultyProvider provider, String value, CyclicBarrier round) throws Exception {
        List<Boolean> results = new ArrayList<>();
        for (int i = 0; i < ROUNDS; i++) {
            round.await(5, TimeUnit.SECONDS);
            try {
                assertEquals(
                        PutOutcome.CONFIRMED,
                        provider.put(new ObjectKey("commits/actor-" + i, "value"), bytes(value + "-" + i)));
                results.add(true);
            } catch (StorageException conflict) {
                assertEquals(FailureKind.INTEGRITY_FAILURE, conflict.kind());
                results.add(false);
            }
        }
        return results;
    }
}
