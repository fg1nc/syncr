package io.fginc.syncr.benchmark;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;

/**
 * The highest heap occupancy seen while something ran. Sampling cannot see between its samples
 * and counts garbage the collector has not got to yet, so a number from here is an upper bound on
 * what was needed, never a live-set measurement. It is reported as such, and the claim that the
 * engine is actually bounded is made by {@link StreamingProbe}, where a heap too small is fatal
 * rather than merely high.
 */
final class Peak {

    private static final long INTERVAL_MS = 20;

    private final Thread sampler;
    private volatile boolean running = true;
    private volatile long peak;

    private Peak() {
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        System.gc();
        this.peak = memory.getHeapMemoryUsage().getUsed();
        this.sampler = Thread.ofVirtual().start(() -> {
            while (running) {
                peak = Math.max(peak, memory.getHeapMemoryUsage().getUsed());
                try {
                    Thread.sleep(INTERVAL_MS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
    }

    static Peak sampling() {
        return new Peak();
    }

    long stop() throws InterruptedException {
        running = false;
        sampler.join(1000);
        return peak;
    }
}
