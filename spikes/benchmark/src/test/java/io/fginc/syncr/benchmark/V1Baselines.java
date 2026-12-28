package io.fginc.syncr.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.Applier;
import io.fginc.syncr.engine.Browser;
import io.fginc.syncr.engine.Daemon;
import io.fginc.syncr.engine.Indexer;
import io.fginc.syncr.engine.Publisher;
import io.fginc.syncr.engine.RootSession;
import io.fginc.syncr.engine.Roots;
import io.fginc.syncr.model.RepositoryPath;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

@Tag("benchmark")
@EnabledIfEnvironmentVariable(named = "SYNCR_V1_PROFILE", matches = "smoke|full")
class V1Baselines {
    private static final boolean FULL = "full".equals(System.getenv("SYNCR_V1_PROFILE"));
    private static final int MIB = 1 << 20;

    @TempDir
    Path dir;

    @AfterAll
    static void save() throws IOException {
        Report.write(Path.of("build", "v1-baseline.json"));
    }

    @FunctionalInterface
    interface Operation {
        void run() throws Exception;
    }

    private void measure(Harness h, String scenario, long bytes, Operation operation) throws Exception {
        var before = h.counts();
        Peak peak = Peak.sampling();
        long start = System.nanoTime();
        try {
            operation.run();
        } finally {
            var values = Benchmarks.requests(h.counts().minus(before), System.nanoTime() - start);
            values.put("peak_heap_bytes", peak.stop());
            values.put("source_bytes", bytes);
            values.put("profile", FULL ? "full" : "smoke");
            Report.add(scenario, values);
        }
    }

    @Test
    void directoryAndIdle() throws Exception {
        var h = new Harness(dir);
        try (var ws = h.init(new WireSize(MIB))) {
            for (int files : new int[] {100, FULL ? 100_000 : 1000}) {
                long size = Harness.writeCorpus(h.folder(), files, 512, 42);
                measure(
                        h,
                        "publish-" + files,
                        size,
                        () -> assertTrue(new Publisher(ws).publish().published()));
                var browser = new Browser(ws);
                var path = Optional.of(new RepositoryPath("dir-0"));
                measure(h, "list-100-children-20-times-at-" + files, size, () -> {
                    for (int i = 0; i < 20; i++)
                        assertEquals(100, browser.list(path).entries().size());
                });
            }
            var before = h.counts();
            measure(
                    h,
                    "idle-publish",
                    0,
                    () -> assertFalse(new Publisher(ws).publish().published()));
            assertEquals(0, h.counts().minus(before).bytesWritten());
        }
        var config = dir.resolve("config");
        var roots = Roots.load(config);
        var pass = Files.writeString(dir.resolve("pass"), Harness.PASSPHRASE);
        roots.put(new Roots.Entry(h.folder(), Optional.of(pass), Optional.empty()));
        try (var daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE);
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(60)));
            assertEquals(1, daemon.sessions().size());
            var client = Daemon.connect(config).orElseThrow();
            Harness.writeLargeFile(h.folder().resolve("load.bin"), 32L * MIB, 4);
            var sync =
                    executor.submit(() -> Daemon.connect(config).orElseThrow().call("sync"));
            var samples = new ArrayList<Long>();
            do {
                long start = System.nanoTime();
                assertTrue(client.call("status-json").getFirst().startsWith("OK"));
                samples.add((System.nanoTime() - start) / 1_000_000);
                Thread.sleep(25);
            } while (!sync.isDone());
            assertTrue(sync.get().getFirst().startsWith("OK"));
            Collections.sort(samples);
            Report.add(
                    "status-during-sync",
                    java.util.Map.of(
                            "samples",
                            samples.size(),
                            "median_ms",
                            samples.get(samples.size() / 2),
                            "max_ms",
                            samples.getLast(),
                            "over_1s",
                            samples.stream().filter(n -> n >= 1000).count()));
        }
    }

    @Test
    void oneByteEdit() throws Exception {
        var h = new Harness(dir);
        try (var ws = h.init(new WireSize(MIB))) {
            var file = h.folder().resolve("large.bin");
            long bytes = Harness.writeLargeFile(file, FULL ? 1_000_000_000L : 16L * MIB, 22);
            assertTrue(new Publisher(ws).publish().published());
            try (var edit = new RandomAccessFile(file.toFile(), "rw")) {
                edit.seek(bytes / 2);
                int old = edit.readUnsignedByte();
                edit.seek(bytes / 2);
                edit.write(old ^ 1);
            }
            measure(
                    h,
                    "one-byte-edit",
                    bytes,
                    () -> assertTrue(new Publisher(ws).publish().published()));
        }
    }

    @Test
    void interruptedTransfer() throws Exception {
        var h = new Harness(dir);
        long bytes = FULL ? 100_000_000_000L : 32L * MIB;
        assertTrue(
                Files.getFileStore(dir).getUsableSpace() > 5 * bytes,
                "allow five times the corpus size on the temporary volume");
        Path file = h.folder().resolve("source.bin");
        try (var ws = h.init(new WireSize(4 * MIB))) {
            Harness.writeLargeFile(file, bytes, 66);
            String boundary = "after-object-" + (bytes / (8 * MIB));
            var crash = new IllegalStateException("simulated interruption");
            measure(
                    h,
                    "before-interruption",
                    bytes,
                    () -> assertEquals(
                            crash,
                            assertThrows(
                                    IllegalStateException.class,
                                    () -> new Publisher(ws, point -> {
                                                if (point.equals(boundary)) throw crash;
                                            })
                                            .publish())));
        }
        // Prove the reopened publisher can finish using the frozen spool alone.
        var original = Files.move(file, dir.resolve("original"));
        try (var ws = h.reopen()) {
            measure(
                    h,
                    "resume-from-spool",
                    bytes,
                    () -> assertTrue(new Publisher(ws).resume().orElseThrow().published()));
            Path client = dir.resolve("other");
            measure(h, "restore-on-fresh-client", bytes, () -> {
                try (var other = h.connect(client, ws.config().repoId())) {
                    new Indexer(other).poll();
                    new Applier(other).apply();
                }
            });
            assertEquals(-1, Files.mismatch(original, client.resolve("source.bin")));
        }
    }

    @Test
    void idlePeerReads() throws Exception {
        try (var ws = io.fginc.syncr.engine.Workspace.initPeer(
                        dir.resolve("peer"), Harness.PASSPHRASE.toCharArray(), new WireSize(MIB));
                var recording = new jdk.jfr.Recording()) {
            Path file = ws.root().resolve("idle.bin");
            Harness.writeLargeFile(file, 32L * MIB, 123);
            assertTrue(new Publisher(ws).publish().published());
            var peer = new io.fginc.syncr.engine.PeerReplicator(ws);
            peer.apply();
            Path trace = dir.resolve("idle.jfr");
            recording.enable("jdk.FileRead").withThreshold(Duration.ZERO).withoutStackTrace();
            recording.start();
            // Positive control distinguishes an empty trace from zero idle reads.
            try (var input = Files.newInputStream(file)) {
                assertEquals(32, input.readNBytes(32).length);
            }
            long start = System.nanoTime();
            for (int i = 0; i < 3; i++) peer.apply();
            long elapsed = System.nanoTime() - start;
            recording.stop();
            recording.dump(trace);
            long bytes = 0;
            try (var events = new jdk.jfr.consumer.RecordingFile(trace)) {
                while (events.hasMoreEvents()) {
                    var event = events.readEvent();
                    if (event.getEventType().getName().equals("jdk.FileRead")
                            && file.toString().equals(event.getString("path"))) bytes += event.getLong("bytesRead");
                }
            }
            Report.add(
                    "idle-peer",
                    java.util.Map.of(
                            "passes", 3, "control_bytes", 32, "idle_bytes", bytes - 32, "elapsed_ns", elapsed));
            assertEquals(32, bytes);
        }
    }
}
