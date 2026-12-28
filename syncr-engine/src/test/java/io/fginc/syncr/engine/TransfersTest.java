package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class TransfersTest {

    private static final List<Integer> ITEMS = IntStream.range(0, 40).boxed().toList();

    @Test
    void aWidthOfOneKeepsTheOrderAndTheThread() {
        List<Integer> seen = new ArrayList<>();
        Thread caller = Thread.currentThread();
        assertTrue(Transfers.all(ITEMS, 1, item -> {
            assertSame(caller, Thread.currentThread());
            return seen.add(item);
        }));
        assertEquals(ITEMS, seen);
    }

    /** Each step waits for three others, so this ends only if four really overlap. */
    @Test
    void stepsOverlapUpToTheWidthAndEveryItemRunsOnce() {
        CyclicBarrier four = new CyclicBarrier(4);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        Set<Integer> seen = ConcurrentHashMap.newKeySet();
        assertTrue(Transfers.all(ITEMS, 4, item -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                four.await(20, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            } finally {
                running.decrementAndGet();
            }
            return seen.add(item);
        }));
        assertEquals(Set.copyOf(ITEMS), seen);
        assertEquals(4, most.get());
    }

    @Test
    void aRefusalStopsTheRestAndNothingIsLeftRunning() {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger started = new AtomicInteger();
        assertFalse(Transfers.all(ITEMS, 4, item -> {
            started.incrementAndGet();
            running.incrementAndGet();
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            running.decrementAndGet();
            return item != 5;
        }));
        assertEquals(0, running.get());
        assertTrue(started.get() < ITEMS.size(), "started " + started.get());
    }

    @Test
    void anExceptionTravelsOutAsItWasThrown() {
        IllegalStateException thrown = new IllegalStateException("quota");
        assertSame(
                thrown,
                assertThrows(
                        IllegalStateException.class,
                        () -> Transfers.all(ITEMS, 4, item -> {
                            if (item == 3) {
                                throw thrown;
                            }
                            return true;
                        })));
    }
}
