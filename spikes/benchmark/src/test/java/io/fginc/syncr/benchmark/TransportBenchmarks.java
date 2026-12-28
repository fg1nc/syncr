package io.fginc.syncr.benchmark;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.Applier;
import io.fginc.syncr.engine.Indexer;
import io.fginc.syncr.engine.Publisher;
import io.fginc.syncr.engine.Workspace;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * What the engine costs when a round trip costs something: the same four things a user waits for,
 * against WebDAV, SFTP and FTP servers at 0, 20 and 80 ms.
 *
 * <p>Needs the servers of {@code docker/compose.yaml} as well as the opt-in:
 *
 * <pre>
 * docker compose -f docker/compose.yaml up -d ssh apache-dav
 * SYNCR_BENCHMARK=1 ./gradlew :spikes:benchmark:test --tests '*TransportBenchmarks*'
 * </pre>
 */
@Tag("benchmark")
class TransportBenchmarks {

    private static final int KIB = 1024;
    private static final int MIB = 1024 * KIB;

    @TempDir
    Path dir;

    @AfterAll
    static void publish() throws IOException {
        Report.write(Path.of("build", "benchmark-transport.json"));
    }

    @ParameterizedTest(name = "{0} at {1} ms")
    @CsvSource({
        "WEBDAV,0", "WEBDAV,20", "WEBDAV,80",
        "SFTP,0", "SFTP,20", "SFTP,80",
        "FTP,0", "FTP,20", "FTP,80"
    })
    void whatDistanceCosts(RemoteBackend.Kind kind, int roundTripMillis) throws Exception {
        double measured = DelayedLink.calibrate(roundTripMillis);
        Report.add("link-" + roundTripMillis + "ms", Map.of("round_trip_ms", roundTripMillis, "measured_ms", measured));
        // A relay that adds a different delay from the one it reports measures the machine instead.
        assertTrue(
                measured < roundTripMillis * 1.25 + 2, () -> "asked for " + roundTripMillis + " ms, got " + measured);
        try (RemoteBackend backend = RemoteBackend.open(kind, roundTripMillis, dir)) {
            CountingProvider.Meter meter = new CountingProvider.Meter();
            Providers providers = Providers.of(List.of(new CountingProvider.Factory(backend.factory(), meter)));
            String name = kind.name().toLowerCase(java.util.Locale.ROOT) + "-" + roundTripMillis + "ms";
            Path first = Files.createDirectories(dir.resolve("first"));
            Identifier repository;
            try (Workspace ws = Workspace.init(
                    first,
                    backend.factory().id(),
                    backend.config(),
                    Harness.PASSPHRASE.toCharArray(),
                    new WireSize(MIB),
                    providers,
                    backend.credentials())) {
                repository = ws.config().repoId();
                Harness.writeLargeFile(first.resolve("large.bin"), 24L * MIB, 1L);
                Harness.writeCorpus(first, 200, 16 * KIB, 2L);
                measure(name + "-publish", backend, roundTripMillis, meter, () -> publish(ws));

                Files.writeString(first.resolve("dir-0/file-0.bin"), "one small edit");
                measure(name + "-small-edit", backend, roundTripMillis, meter, () -> publish(ws));

                measure(name + "-warm-poll", backend, roundTripMillis, meter, () -> new Indexer(ws).poll());
            }
            Path second = Files.createDirectories(dir.resolve("second"));
            try (Workspace other = Workspace.connect(
                    second,
                    backend.factory().id(),
                    backend.config(),
                    repository,
                    Harness.PASSPHRASE.toCharArray(),
                    providers,
                    backend.credentials())) {
                measure(name + "-fresh-client", backend, roundTripMillis, meter, () -> {
                    new Indexer(other).poll();
                    int applied = new Applier(other).apply().applied();
                    if (applied != 201) {
                        throw new IllegalStateException("expected 201 files, applied " + applied);
                    }
                });
            }
            // Outside the timed region, check the bytes including the edited file.
            checkFile(first, second, "large.bin");
            for (int i = 0; i < 200; i++) {
                checkFile(first, second, "dir-" + i / 100 + "/file-" + i + ".bin");
            }
        }
    }

    private static void checkFile(Path first, Path second, String name) throws IOException {
        if (Files.mismatch(first.resolve(name), second.resolve(name)) != -1) {
            throw new IllegalStateException("fresh client has different bytes for " + name);
        }
    }

    private interface Work {
        void run() throws IOException;
    }

    private static void publish(Workspace ws) throws IOException {
        Publisher.Outcome outcome = new Publisher(ws).publish();
        if (!outcome.published()) {
            throw new IllegalStateException("not published: " + outcome.state() + " " + outcome.notes());
        }
    }

    private static void measure(
            String name, RemoteBackend backend, int roundTripMillis, CountingProvider.Meter meter, Work work)
            throws IOException {
        CountingProvider.Counts before = meter.snapshot();
        long start = System.nanoTime();
        work.run();
        double seconds = (System.nanoTime() - start) / 1e9;
        CountingProvider.Counts spent = meter.snapshot().minus(before);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("backend", backend.label());
        values.put("round_trip_ms", roundTripMillis);
        values.put("puts", spent.puts());
        values.put("bytes_written", spent.bytesWritten());
        values.put("gets", spent.gets());
        values.put("bytes_read", spent.bytesRead());
        values.put("lists", spent.lists());
        values.put("seconds", Math.round(seconds * 1000) / 1000.0);
        if (roundTripMillis > 0) {
            // How many times the work waited for the far end, end to end: the number that says
            // whether a scenario is paying for bytes or for distance.
            values.put("round_trips_of_wall_time", Math.round(seconds * 1000 / roundTripMillis));
        }
        Report.add(name, values);
    }
}
