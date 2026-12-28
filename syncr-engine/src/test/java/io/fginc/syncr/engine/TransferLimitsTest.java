package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.storage.spi.ReplayableSource;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class TransferLimitsTest {
    @Test
    void concurrentTransfersShareOneBudgetInEachDirection() throws Exception {
        byte[] data = new byte[16384];
        new java.util.Random(1).nextBytes(data);
        var source = ReplayableSource.of(data);
        assertSame(source, new TransferLimits.Budget(0).source(source));
        var upload = new TransferLimits.Budget(64).source(source);
        var download = new TransferLimits.Budget(64);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            record Sample(byte[] bytes, long finished) {}
            long start = System.nanoTime();
            var tasks = java.util.stream.IntStream.range(0, 4)
                    .mapToObj(i -> pool.submit(() -> {
                        if (i < 2) {
                            try (var in = upload.open()) {
                                return new Sample(in.readAllBytes(), System.nanoTime());
                            }
                        }
                        var out = new ByteArrayOutputStream();
                        download.destination(out).write(data);
                        return new Sample(out.toByteArray(), System.nanoTime());
                    }))
                    .toList();
            for (int i = 0; i < 4; i += 2) {
                Sample first = tasks.get(i).get(), second = tasks.get(i + 1).get();
                assertArrayEquals(data, first.bytes());
                assertArrayEquals(data, second.bytes());
                long elapsed = Math.max(first.finished(), second.finished()) - start;
                double kibPerSecond = 32e9 / elapsed;
                System.out.println((i == 0 ? "Upload" : "Download") + " aggregate KiB/s " + kibPerSecond);
                assertTrue(kibPerSecond <= 65, "two transfers exceeded 64 KiB/s plus timing tolerance");
            }
        }
    }

    @Test
    void cancelledTransferPreservesInterrupt() {
        var budget = new TransferLimits.Budget(1);
        Thread.currentThread().interrupt();
        try {
            org.junit.jupiter.api.Assertions.assertThrows(java.io.InterruptedIOException.class, () -> budget.pace(64));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
