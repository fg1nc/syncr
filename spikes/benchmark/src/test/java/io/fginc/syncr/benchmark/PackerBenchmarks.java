package io.fginc.syncr.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.KeyHierarchy;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.crypto.SecretBytes;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.format.ByteSource;
import io.fginc.syncr.format.DataPacker;
import io.fginc.syncr.format.ObjectSealer;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * What packing tiny files costs the heap, with no filesystem, spool or provider around it: files
 * come from arrays and the sink retains nothing.
 *
 * <p>Three different figures, not to be read for one another. {@code allocated_*} is cumulative:
 * every byte the calling thread asked for in one round, dead or alive. {@code gc_*} is what the
 * collectors reported over all the timed rounds. {@code live_heap_*} is occupancy right after a
 * requested full collection, with the finished packer and its handles still reachable, compared
 * with the same reading before packing.
 */
@Tag("benchmark")
class PackerBenchmarks {

    private static final int FILES = 2_000;
    private static final int FILE_BYTES = 512;
    private static final int WARM_UP_ROUNDS = 5;
    private static final int TIMED_ROUNDS = 20;

    private record Packed(DataPacker packer, List<DataPacker.Handle> handles) {}

    @AfterAll
    static void publish() throws IOException {
        Report.write(Path.of("build", "benchmark.json"));
    }

    @Test
    void tinyFilesAreNotChargedAnObjectSizedBufferEach() throws IOException {
        assumeTrue(
                ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean bean
                        && bean.isThreadAllocatedMemorySupported(),
                "this JVM does not count allocated bytes per thread");
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        threads.setThreadAllocatedMemoryEnabled(true);

        WireSize size = WireSize.defaults();
        RandomSource random = RandomSource.seeded(302);
        Identifier repository = Identifier.random(random);
        ObjectSealer sealer =
                new ObjectSealer(KeyHierarchy.forEpoch(repository, SecretBytes.adopt(random.bytes(32))), size, random);
        List<ByteSource> corpus = new ArrayList<>();
        Random contents = new Random(302);
        for (int i = 0; i < FILES; i++) {
            byte[] bytes = new byte[FILE_BYTES];
            contents.nextBytes(bytes);
            corpus.add(ByteSource.of(bytes));
        }

        for (int i = 0; i < WARM_UP_ROUNDS; i++) {
            pack(sealer, corpus);
        }

        long allocatedBefore = threads.getCurrentThreadAllocatedBytes();
        pack(sealer, corpus);
        long allocated = threads.getCurrentThreadAllocatedBytes() - allocatedBefore;

        long[] gcBefore = collections();
        long start = System.nanoTime();
        for (int i = 0; i < TIMED_ROUNDS; i++) {
            pack(sealer, corpus);
        }
        long nanos = System.nanoTime() - start;
        long[] gcAfter = collections();

        long liveBefore = liveHeap();
        Packed kept = pack(sealer, corpus);
        long liveAfter = liveHeap();
        assertEquals(FILES, kept.handles().size());
        assertEquals(
                FILE_BYTES, kept.handles().getLast().manifest().fileLength(), "the packer and its handles stay live");
        java.lang.ref.Reference.reachabilityFence(kept.packer());

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("files", FILES);
        values.put("bytes_each", FILE_BYTES);
        values.put("source_bytes", (long) FILES * FILE_BYTES);
        values.put("segment_capacity", size.payloadCapacity());
        values.put("allocated_bytes_one_round", allocated);
        values.put("allocated_bytes_per_file", allocated / FILES);
        values.put("timed_rounds", TIMED_ROUNDS);
        values.put("timed_seconds", Math.round(nanos / 1e6) / 1000.0);
        values.put("gc_collections", gcAfter[0] - gcBefore[0]);
        values.put("gc_millis", gcAfter[1] - gcBefore[1]);
        values.put("live_heap_before_bytes", liveBefore);
        values.put("live_heap_after_bytes", liveAfter);
        values.put(
                "note",
                "allocated is cumulative on the calling thread; gc covers the timed rounds;"
                        + " live heap is occupancy after a requested full collection, the last packer still reachable");
        Report.add("tiny-file-packing-heap", values);
    }

    private static Packed pack(ObjectSealer sealer, List<ByteSource> corpus) throws IOException {
        DataPacker packer = new DataPacker(sealer, object -> {});
        List<DataPacker.Handle> handles = new ArrayList<>(corpus.size());
        for (ByteSource source : corpus) {
            handles.add(packer.addFile(source));
        }
        packer.finish();
        return new Packed(packer, handles);
    }

    /** Count and accumulated milliseconds over every collector; a collector may leave either undefined. */
    private static long[] collections() {
        long count = 0;
        long millis = 0;
        for (GarbageCollectorMXBean collector : ManagementFactory.getGarbageCollectorMXBeans()) {
            count += Math.max(0, collector.getCollectionCount());
            millis += Math.max(0, collector.getCollectionTime());
        }
        return new long[] {count, millis};
    }

    private static long liveHeap() {
        System.gc();
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }
}
