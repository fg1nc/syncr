package io.fginc.syncr.engine;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/** Live work only. Delivery evidence belongs to Destination, never to a progress meter. */
final class TransferActivity {
    private final List<Batch> active = new ArrayList<>();
    private final LongSupplier nanos;

    TransferActivity() {
        this(System::nanoTime);
    }

    TransferActivity(LongSupplier nanos) {
        this.nanos = nanos;
    }

    synchronized Batch start(String destination, String phase, String unit, int total, long bytes) {
        Batch task = new Batch(destination, phase, unit, total, bytes);
        active.add(task);
        return task;
    }

    Batch unknown(String destination, String phase) {
        return start(destination, phase, "", -1, -1);
    }

    synchronized String json() {
        return active.stream().map(Batch::json).collect(Collectors.joining(",", "[", "]"));
    }

    final class Batch implements AutoCloseable {
        private final String destination, phase, unit;
        private final int total;
        private final long bytes;
        private final long start = nanos.getAsLong();
        private final Set<Object> completed = new HashSet<>();
        private long done;

        private Batch(String destination, String phase, String unit, int total, long bytes) {
            this.destination = destination;
            this.phase = phase;
            this.unit = unit;
            this.total = total;
            this.bytes = bytes;
        }

        synchronized void finished(Object key, long length) {
            if (completed.add(key)) done += length;
        }

        synchronized String json() {
            long elapsed = nanos.getAsLong() - start;
            long rate = elapsed < 1_000_000_000L ? 0 : (long) (done * 1.0e9 / elapsed);
            long left = Math.max(0, bytes - done);
            return "{\"destination\":" + Daemon.quote(destination) + ",\"phase\":" + Daemon.quote(phase)
                    + ",\"unit\":" + Daemon.quote(unit) + ",\"total\":" + (total < 0 ? "null" : total)
                    + ",\"remaining\":" + (total < 0 ? "null" : total - completed.size())
                    + ",\"bytes\":" + (bytes < 0 ? "null" : left)
                    + ",\"rate\":" + (rate == 0 ? "null" : rate)
                    + ",\"eta\":" + (rate == 0 || bytes < 0 ? "null" : (long) Math.ceil((double) left / rate)) + "}";
        }

        @Override
        public void close() {
            synchronized (TransferActivity.this) {
                active.remove(this);
            }
        }
    }
}
