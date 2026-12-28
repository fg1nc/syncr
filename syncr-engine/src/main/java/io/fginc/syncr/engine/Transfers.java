package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * Runs one step over many objects, several at a time when the provider says it can take it. On a
 * remote backend an object costs a few round trips and the bytes are the small part, so waiting
 * for them one object after the other is most of what a publication takes.
 */
final class Transfers {

    /**
     * The bytes that may be held at once: a readback keeps a whole object in memory, and B can be
     * 64 MiB. Above this the width shrinks, down to one object, which is what a pass holds anyway.
     */
    static final int BUDGET_BYTES = 16 << 20;

    private Transfers() {}

    /** How many objects to move at once: what the provider allows, within {@link #BUDGET_BYTES}. */
    static int width(StorageProvider provider, WireSize size) {
        return Math.max(1, Math.min(provider.parallelTransfers(), BUDGET_BYTES / size.b()));
    }

    /**
     * True when {@code step} accepted every item. The first refusal or exception stops new items
     * from starting; the ones in flight finish before this returns, so nothing of this call is
     * still running on the provider afterwards. An exception travels out as it was thrown, with
     * any later one suppressed under it.
     *
     * <p>With a width of one, items run in order on the calling thread. Otherwise {@code step} is
     * called from several threads, in no particular order.
     */
    static <T> boolean all(List<T> items, int width, Predicate<T> step) {
        int workers = Math.min(width, items.size());
        if (workers <= 1) {
            for (T item : items) {
                if (!step.test(item)) {
                    return false;
                }
            }
            return true;
        }
        AtomicInteger next = new AtomicInteger();
        AtomicBoolean stopped = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int worker = 0; worker < workers; worker++) {
                pool.execute(() -> {
                    int index;
                    while (!stopped.get() && (index = next.getAndIncrement()) < items.size()) {
                        try {
                            if (!step.test(items.get(index))) {
                                stopped.set(true);
                            }
                        } catch (RuntimeException | Error e) {
                            stopped.set(true);
                            if (!failure.compareAndSet(null, e) && failure.get() != e) {
                                failure.get().addSuppressed(e);
                            }
                        }
                    }
                });
            }
        }
        switch (failure.get()) {
            case null -> {}
            case RuntimeException e -> throw e;
            case Error e -> throw e;
            case Throwable impossible -> throw new AssertionError(impossible);
        }
        return !stopped.get();
    }
}
