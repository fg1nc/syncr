package io.fginc.syncr.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.Applier;
import io.fginc.syncr.engine.Indexer;
import io.fginc.syncr.engine.Publisher;
import io.fginc.syncr.engine.Workspace;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * SYN-029: what fixed-size objects and continuous sync actually cost, measured on the real engine
 * through a provider that counts what it is asked to do.
 *
 * <p>[COST-MODEL.md](../../../../../../../docs/COST-MODEL.md) predicts these numbers from the
 * code; every scenario here reports the measurement beside the prediction it belongs to, because
 * a model that is never checked against a run is an assertion with arithmetic in it.
 *
 * <p>Opt-in: {@code SYNCR_BENCHMARK=1 ./gradlew :spikes:benchmark:test}. The corpora are a tenth
 * of the cost model's, so a run is minutes; the shapes and the ratios are what carry over, and
 * every scenario reports its own corpus so a larger run can be compared with it.
 */
@Tag("benchmark")
class Benchmarks {

    private static final int KIB = 1024;
    private static final int MIB = 1024 * KIB;

    @TempDir
    Path dir;

    @AfterAll
    static void publish() throws IOException {
        Report.write(Path.of("build", "benchmark.json"));
    }

    /**
     * Tiny files are the worst case for a format whose objects are all one size: the question is
     * how much of a 1 MiB object a 2 KiB file ends up costing once packing has done its work.
     */
    @Test
    void tinyFilesArePackedRatherThanPaddedToAnObjectEach() throws IOException {
        Harness harness = new Harness(dir);
        long source;
        try (Workspace ws = harness.init(new WireSize(MIB))) {
            source = Harness.writeCorpus(harness.folder(), 2000, 2 * KIB, 29L);
            CountingProvider.Counts before = harness.counts();
            long nanos = timed(() -> publishOnce(ws));
            CountingProvider.Counts spent = harness.counts().minus(before);
            Report.add("tiny-files", corpus(2000, 2 * KIB, source, MIB, spent, nanos));
        }
    }

    /**
     * The cost model's corpus shape, at a tenth of its size: mixed sizes with tails that packing
     * has to place. Its prediction of objects written is the number to compare this against.
     */
    @Test
    void theCostModelsCorpusShapeMeasuredRatherThanPredicted() throws IOException {
        Harness harness = new Harness(dir);
        long source = 0;
        try (Workspace ws = harness.init(new WireSize(MIB))) {
            Path folder = harness.folder();
            source += Harness.writeCorpus(folder.resolve("a"), 600, 2 * KIB, 1L);
            source += Harness.writeCorpus(folder.resolve("b"), 250, 64 * KIB, 2L);
            source += Harness.writeCorpus(folder.resolve("c"), 130, 512 * KIB, 3L);
            source += Harness.writeCorpus(folder.resolve("d"), 19, MIB, 4L);
            source += Harness.writeLargeFile(folder.resolve("e/one.bin"), 1200L * KIB, 5L);
            CountingProvider.Counts before = harness.counts();
            long nanos = timed(() -> publishOnce(ws));
            CountingProvider.Counts spent = harness.counts().minus(before);
            Map<String, Object> values = corpus(1000, 0, source, MIB, spent, nanos);
            values.put("corpus", "cost-model shape at 10%: 600x2KiB, 250x64KiB, 130x512KiB, 19x1MiB, 1x1200KiB");
            Report.add("model-corpus", values);
        }
    }

    /**
     * A one-byte edit in a large file. Fixed-size chunking means the cost is a chunk and the
     * manifest, not the file — this measures how much of that promise survives the real path.
     */
    @Test
    void asingleByteEditCostsAChunkAndNotAFile() throws IOException {
        Harness harness = new Harness(dir);
        try (Workspace ws = harness.init(new WireSize(MIB))) {
            Path file = harness.folder().resolve("large.bin");
            long source = Harness.writeLargeFile(file, 64L * MIB, 6L);
            CountingProvider.Counts beforeFirst = harness.counts();
            long firstNanos = timed(() -> publishOnce(ws));
            CountingProvider.Counts first = harness.counts().minus(beforeFirst);
            Report.add("large-file-first-publication", corpus(1, 64 * MIB, source, MIB, first, firstNanos));

            Harness.editOneByte(file);
            CountingProvider.Counts beforeEdit = harness.counts();
            long editNanos = timed(() -> publishOnce(ws));
            CountingProvider.Counts edit = harness.counts().minus(beforeEdit);
            Map<String, Object> values = corpus(1, 1, 1, MIB, edit, editNanos);
            values.put("note", "one byte changed in a 64 MiB file, already published");
            Report.add("one-byte-edit", values);
            assertEquals(4, edit.puts(), "one changed DATA, continuation page, changeset and commit");
            assertEquals(68, edit.gets(), "65 parent reads plus 3 fresh dependency readbacks");

            // Replacing every segment pays for the comparisons without gaining a single hit.
            Harness.writeLargeFile(file, source, 7L);
            CountingProvider.Counts beforeRewrite = harness.counts();
            long rewriteNanos = timed(() -> publishOnce(ws));
            CountingProvider.Counts rewrite = harness.counts().minus(beforeRewrite);
            Report.add("large-file-full-rewrite", corpus(1, 64 * MIB, source, MIB, rewrite, rewriteNanos));
            assertEquals(first.puts(), rewrite.puts());
            assertEquals(9, rewrite.gets() - first.gets(), "comparison backoff on a full rewrite");
        }
    }

    /**
     * What a poll costs when nothing has changed, and what a device that has never seen the
     * repository pays to catch up with it. Both are per-provider request counts in the model.
     */
    @Test
    void pollingAndAfreshClientCostWhatTheModelCounts() throws IOException {
        Harness harness = new Harness(dir);
        Identifier repository;
        long source;
        try (Workspace ws = harness.init(new WireSize(MIB))) {
            repository = ws.config().repoId();
            source = Harness.writeCorpus(harness.folder(), 200, 16 * KIB, 7L);
            publishOnce(ws);
            // Ten commits of history, so a poll has something to enumerate.
            for (int i = 0; i < 9; i++) {
                Files.writeString(harness.folder().resolve("edited-" + i + ".txt"), "commit " + i);
                publishOnce(ws);
            }
            CountingProvider.Counts before = harness.counts();
            long nanos = timed(() -> {
                Indexer.PollReport report = new Indexer(ws).poll();
                return report.discovered();
            });
            CountingProvider.Counts spent = harness.counts().minus(before);
            Map<String, Object> values = requests(spent, nanos);
            values.put("commits_in_repository", 10);
            values.put("note", "a poll by the client that wrote every commit: nothing new to fetch");
            Report.add("warm-poll", values);
        }

        Path second = dir.resolve("second");
        CountingProvider.Counts beforeFresh = harness.counts();
        long freshNanos;
        int applied;
        try (Workspace other = harness.connect(second, repository)) {
            long start = System.nanoTime();
            new Indexer(other).poll();
            Applier.Report report = new Applier(other).apply();
            freshNanos = System.nanoTime() - start;
            applied = report.applied();
        }
        CountingProvider.Counts fresh = harness.counts().minus(beforeFresh);
        Map<String, Object> values = requests(fresh, freshNanos);
        values.put("files_applied", applied);
        values.put("source_bytes", source);
        values.put("note", "a device that has never seen this repository, catching up with 10 commits");
        Report.add("fresh-client", values);
    }

    /**
     * B is fixed for a repository at init, so its cost is a decision made once. 256 KiB, the 1 MiB
     * default and 4 MiB, over the same corpus: the trade is small-edit floor against request count.
     */
    @Test
    void objectSizeChangesTheFloorAndTheRequestCount() throws IOException {
        for (int size : new int[] {256 * KIB, MIB, 4 * MIB}) {
            Path base = Files.createDirectories(dir.resolve("b-" + size));
            Harness harness = new Harness(base);
            try (Workspace ws = harness.init(new WireSize(size))) {
                long source = Harness.writeCorpus(harness.folder(), 500, 8 * KIB, 8L);
                CountingProvider.Counts beforeFirst = harness.counts();
                long nanos = timed(() -> publishOnce(ws));
                CountingProvider.Counts spent = harness.counts().minus(beforeFirst);
                Report.add("object-size-" + (size / KIB) + "KiB", corpus(500, 8 * KIB, source, size, spent, nanos));

                Files.writeString(harness.folder().resolve("dir-0/file-0.bin"), "one small edit");
                CountingProvider.Counts beforeEdit = harness.counts();
                long editNanos = timed(() -> publishOnce(ws));
                CountingProvider.Counts edit = harness.counts().minus(beforeEdit);
                Map<String, Object> values = requests(edit, editNanos);
                values.put("object_bytes", size);
                values.put("note", "one small file rewritten in a published corpus");
                Report.add("small-edit-at-" + (size / KIB) + "KiB", values);
            }
        }
    }

    /**
     * Whether the engine streams a file or buffers it, settled by giving it a heap smaller than
     * the file and seeing whether it survives. A publication and a receipt of 256 MiB, in a child
     * JVM per heap, smallest first: the answer is the smallest heap that came back with the bytes.
     */
    @Test
    void alargeFileIsPublishedAndReceivedInAheapSmallerThanItself() throws Exception {
        int megabytes = 256;
        List<Integer> heaps = List.of(48, 64, 96, 128);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("file_mib", megabytes);
        values.put("object_bytes", MIB);
        Integer smallest = null;
        for (int heap : heaps) {
            Path base = Files.createDirectories(dir.resolve("ceiling-" + heap));
            long start = System.nanoTime();
            boolean survived = runProbe(base, "file", megabytes, heap);
            values.put("heap_" + heap + "m", survived ? "ok" : "died");
            values.put("heap_" + heap + "m_seconds", Math.round((System.nanoTime() - start) / 1e6) / 1000.0);
            if (survived && smallest == null) {
                smallest = heap;
            }
        }
        values.put("smallest_heap_mib", smallest == null ? "none of " + heaps : smallest);
        values.put(
                "note",
                "a child JVM per heap publishes and then receives the file on a second client;"
                        + " ok means the bytes came back equal");
        Report.add("streaming-ceiling", values);
    }

    /**
     * Peak heap while a folder of many files is scanned and published. Sampled, so it is an upper
     * bound that includes garbage not yet collected rather than a live-set measurement — which is
     * the honest shape of the claim: the ceiling above is what proves boundedness.
     */
    @Test
    void peakHeapWhileScanningAndPublishingManyFiles() throws IOException, InterruptedException {
        Harness harness = new Harness(dir);
        try (Workspace ws = harness.init(new WireSize(MIB))) {
            long source = Harness.writeCorpus(harness.folder(), 20_000, 512, 12L);
            Peak peak = Peak.sampling();
            long nanos = timed(() -> publishOnce(ws));
            long bytes = peak.stop();
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("files", 20_000);
            values.put("source_bytes", source);
            values.put("peak_heap_bytes", bytes);
            values.put("seconds", Math.round(nanos / 1e6) / 1000.0);
            values.put("note", "sampled every 20 ms; an upper bound including uncollected garbage");
            Report.add("scan-and-publish-peak-heap", values);
        }
    }

    /**
     * What history costs. A repository keeps every version, so the question is what fifty small
     * commits add to a backend that holds 4 MiB of live content.
     */
    @Test
    void retentionGrowsWithHistoryNotWithContent() throws IOException {
        Harness harness = new Harness(dir);
        try (Workspace ws = harness.init(new WireSize(MIB))) {
            long source = Harness.writeCorpus(harness.folder(), 500, 8 * KIB, 13L);
            publishOnce(ws);
            long afterFirst = harness.storeBytes();
            Path edited = harness.folder().resolve("dir-0/file-0.bin");
            for (int commit = 0; commit < 50; commit++) {
                Files.writeString(edited, "edit " + commit);
                publishOnce(ws);
            }
            long afterFifty = harness.storeBytes();
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("files", 500);
            values.put("source_bytes", source);
            values.put("store_bytes_after_first_commit", afterFirst);
            values.put("store_bytes_after_fifty_more", afterFifty);
            values.put("bytes_per_small_commit", (afterFifty - afterFirst) / 50);
            values.put("store_objects", harness.storeObjects());
            values.put("note", "each commit rewrites one 8 KiB file of a 4 MiB corpus");
            Report.add("retention-growth", values);
        }
    }

    /**
     * The other memory shape: twenty thousand files of 512 bytes, published and received whole,
     * in a heap a fraction of the inventory they produce.
     */
    @Test
    void afolderOfManySmallFilesIsPublishedAndReceivedInAsmallHeap() throws Exception {
        int files = 5_000;
        List<Integer> heaps = List.of(96, 128, 192);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("files", files);
        values.put("bytes_each", 512);
        Integer smallest = null;
        for (int heap : heaps) {
            Path base = Files.createDirectories(dir.resolve("corpus-ceiling-" + heap));
            long start = System.nanoTime();
            boolean survived = runProbe(base, "corpus", files, heap);
            values.put("heap_" + heap + "m", survived ? "ok" : "died");
            values.put("heap_" + heap + "m_seconds", Math.round((System.nanoTime() - start) / 1e6) / 1000.0);
            if (survived && smallest == null) {
                smallest = heap;
            }
        }
        values.put("smallest_heap_mib", smallest == null ? "none of " + heaps : smallest);
        values.put("note", "published and received on a second client; ok means every file came back");
        Report.add("corpus-ceiling", values);
    }

    /** Runs {@link StreamingProbe} in its own JVM, and reports whether it came back. */
    private static boolean runProbe(Path base, String shape, int count, int heapMegabytes) throws Exception {
        String jvm = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("benchmark.classpath", System.getProperty("java.class.path"));
        Process child = new ProcessBuilder(
                        jvm,
                        "-Xmx" + heapMegabytes + "m",
                        "-cp",
                        classpath,
                        StreamingProbe.class.getName(),
                        base.toString(),
                        shape,
                        Integer.toString(count))
                .redirectErrorStream(true)
                .start();
        String output = new String(child.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        boolean ok = child.waitFor() == 0 && output.contains("ok ");
        if (!ok) {
            // The first Exception or Error line, not the last stack frame: what killed it, and
            // where, decides whether a heap that died says anything about streaming at all.
            String reason = output.lines()
                    .filter(line -> line.contains("Exception") || line.contains("Error"))
                    .findFirst()
                    .orElse(output.lines().reduce((first, last) -> last).orElse("no output"));
            String where = output.lines()
                    .filter(line -> line.contains("at io.fginc"))
                    .findFirst()
                    .map(String::strip)
                    .orElse("");
            System.out.println("[benchmark] " + heapMegabytes + "m died: " + reason.strip() + "  " + where);
        }
        return ok;
    }

    private static int publishOnce(Workspace ws) throws IOException {
        Publisher.Outcome outcome = new Publisher(ws).publish();
        if (!outcome.published() && outcome.files() == 0 && outcome.tombstones() == 0) {
            throw new IllegalStateException("nothing was published: " + outcome.state() + " " + outcome.notes());
        }
        return outcome.files();
    }

    /** Wall time around the measured call; the engine's checked failures travel out untouched. */
    private interface Measured {
        int run() throws IOException;
    }

    private static long timed(Measured work) throws IOException {
        long start = System.nanoTime();
        work.run();
        return System.nanoTime() - start;
    }

    static Map<String, Object> requests(CountingProvider.Counts counts, long nanos) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("puts", counts.puts());
        values.put("bytes_written", counts.bytesWritten());
        values.put("gets", counts.gets());
        values.put("bytes_read", counts.bytesRead());
        values.put("gets_by_namespace", counts.getsByNamespace());
        values.put("lists", counts.lists());
        values.put("listed_entries", counts.listedEntries());
        values.put("seconds", Math.round(nanos / 1e6) / 1000.0);
        return values;
    }

    private static Map<String, Object> corpus(
            int files, int bytesEach, long sourceBytes, int objectBytes, CountingProvider.Counts counts, long nanos) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("files", files);
        if (bytesEach > 0) {
            values.put("bytes_each", bytesEach);
        }
        values.put("source_bytes", sourceBytes);
        values.put("object_bytes", objectBytes);
        values.putAll(requests(counts, nanos));
        // The two ratios the format is judged by: what the wire carried for each byte of content,
        // and how many objects a file cost once packing had placed the tails.
        values.put("amplification", round(counts.bytesWritten() / (double) Math.max(1, sourceBytes)));
        values.put("objects_per_file", round(counts.puts() / (double) Math.max(1, files)));
        values.put("source_mib_per_second", round(sourceBytes / (double) MIB / Math.max(0.001, nanos / 1e9)));
        return values;
    }

    private static double round(double value) {
        return Math.round(value * 1000) / 1000.0;
    }
}
