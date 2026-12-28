package io.fginc.syncr.testkit;

/** Simulated time in abstract ticks; only the harness advances it. */
public final class VirtualClock {

    private volatile long now;

    public long now() {
        return now;
    }

    public synchronized void advance(long ticks) {
        if (ticks < 0) {
            throw new IllegalArgumentException("time only moves forward");
        }
        now += ticks;
    }
}
