package io.fginc.syncr.benchmark;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.Applier;
import io.fginc.syncr.engine.Indexer;
import io.fginc.syncr.engine.Publisher;
import io.fginc.syncr.engine.Workspace;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Publishes a large file and receives it again on a second client, in a JVM whose heap the caller
 * chooses. Whether the engine streams or buffers is not a matter of opinion once the heap is
 * smaller than the file: either this prints {@code ok} or the JVM dies of it.
 *
 * <p>Run as {@code StreamingProbe <directory> file <megabytes>} for one large file, or
 * {@code StreamingProbe <directory> corpus <files>} for many small ones — a folder of 20,000
 * files is a different memory shape from a single stream, and both have to be bounded. The
 * caller sets {@code -Xmx}.
 */
public final class StreamingProbe {

    private StreamingProbe() {}

    public static void main(String[] args) throws Exception {
        Path base = Path.of(args[0]);
        String shape = args[1];
        long count = Long.parseLong(args[2]);
        Harness harness = new Harness(base);
        Identifier repository;
        long bytes;
        int files;
        try (Workspace ws = harness.init(new WireSize(1 << 20))) {
            repository = ws.config().repoId();
            if (shape.equals("corpus")) {
                files = (int) count;
                bytes = Harness.writeCorpus(harness.folder(), files, 512, 12L);
            } else {
                files = 1;
                bytes = Harness.writeLargeFile(harness.folder().resolve("large.bin"), count << 20, 11L);
            }
            Publisher.Outcome outcome = new Publisher(ws).publish();
            if (!outcome.published()) {
                throw new IllegalStateException("nothing published: " + outcome.state());
            }
        }
        Path second = base.resolve("second");
        try (Workspace other = harness.connect(second, repository)) {
            new Indexer(other).poll();
            Applier.Report report = new Applier(other).apply();
            if (report.applied() != files) {
                throw new IllegalStateException("expected " + files + " files applied, got " + report.applied());
            }
        }
        long received;
        try (var walk = Files.walk(second)) {
            received = walk.filter(Files::isRegularFile)
                    .filter(file -> !file.toString().contains("/.syncr"))
                    .mapToLong(file -> {
                        try {
                            return Files.size(file);
                        } catch (java.io.IOException unreadable) {
                            return -1;
                        }
                    })
                    .sum();
        }
        if (received != bytes) {
            throw new IllegalStateException("received " + received + " bytes of " + bytes);
        }
        // Only after the bytes are back, and equal: a probe that prints ok for an empty file
        // would be measuring nothing at all.
        System.out.println("ok " + bytes);
    }
}
