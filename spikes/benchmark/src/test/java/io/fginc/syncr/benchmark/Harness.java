package io.fginc.syncr.benchmark;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.Workspace;
import io.fginc.syncr.storage.local.LocalStorageProviderFactory;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * One measured repository: a folder, a filesystem backend behind the counting provider, and the
 * corpus generators the scenarios share. The filesystem provider is the reference implementation
 * every other backend is compared against, and it is the only one that needs no credentials — so
 * request counts measured here are the ones a live provider would receive, without the network in
 * the way of the arithmetic.
 */
final class Harness implements AutoCloseable {

    static final String PASSPHRASE = "benchmark passphrase, not a secret";

    private final Path base;
    private final CountingProvider.Meter meter = new CountingProvider.Meter();
    private final Providers providers;

    Harness(Path base) {
        this.base = base;
        this.providers = Providers.of(List.of(new CountingProvider.Factory(new LocalStorageProviderFactory(), meter)));
    }

    Workspace reopen() {
        return Workspace.open(folder(), PASSPHRASE.toCharArray(), providers);
    }

    Path folder() {
        return base.resolve("folder");
    }

    CountingProvider.Counts counts() {
        return meter.snapshot();
    }

    Workspace init(WireSize size) throws IOException {
        Files.createDirectories(folder());
        Files.createDirectories(base.resolve("store"));
        return Workspace.init(
                folder(),
                LocalStorageProviderFactory.ID,
                Map.of("root", base.resolve("store").toString()),
                PASSPHRASE.toCharArray(),
                size,
                providers);
    }

    /** A second client of the same repository: what a fresh device pays to catch up. */
    Workspace connect(Path into, io.fginc.syncr.crypto.Identifier repository) throws IOException {
        Files.createDirectories(into);
        return Workspace.connect(
                into,
                LocalStorageProviderFactory.ID,
                Map.of("root", base.resolve("store").toString()),
                repository,
                PASSPHRASE.toCharArray(),
                providers);
    }

    /** What the backend holds, as a filesystem backend holds it: every object, padded to B. */
    long storeBytes() throws IOException {
        try (var walk = Files.walk(base.resolve("store"))) {
            return walk.filter(Files::isRegularFile)
                    .mapToLong(file -> {
                        try {
                            return Files.size(file);
                        } catch (IOException unreadable) {
                            return 0;
                        }
                    })
                    .sum();
        }
    }

    long storeObjects() throws IOException {
        try (var walk = Files.walk(base.resolve("store"))) {
            return walk.filter(Files::isRegularFile).count();
        }
    }

    /**
     * Incompressible bytes, deterministically: a corpus of zeros would measure the compressor,
     * not the format, and a corpus that changes between runs cannot be compared with the last one.
     */
    static long writeCorpus(Path folder, int files, int bytesEach, long seed) throws IOException {
        Random random = new Random(seed);
        byte[] buffer = new byte[bytesEach];
        long total = 0;
        for (int i = 0; i < files; i++) {
            Path file = folder.resolve("dir-" + (i / 100)).resolve("file-" + i + ".bin");
            Files.createDirectories(file.getParent());
            random.nextBytes(buffer);
            Files.write(file, buffer);
            total += buffer.length;
        }
        return total;
    }

    /** One large file, written in chunks so the harness itself does not need it all in memory. */
    static long writeLargeFile(Path file, long bytes, long seed) throws IOException {
        Random random = new Random(seed);
        byte[] chunk = new byte[1 << 20];
        Files.createDirectories(file.getParent());
        try (OutputStream out = Files.newOutputStream(file)) {
            long written = 0;
            while (written < bytes) {
                random.nextBytes(chunk);
                int length = (int) Math.min(chunk.length, bytes - written);
                out.write(chunk, 0, length);
                written += length;
            }
        }
        return bytes;
    }

    /** Flips one byte in the middle: the smallest edit a user can make to a large file. */
    static void editOneByte(Path file) throws IOException {
        try (var channel = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE)) {
            long at = channel.size() / 2;
            java.nio.ByteBuffer one = java.nio.ByteBuffer.wrap("!".getBytes(StandardCharsets.US_ASCII));
            channel.write(one, at);
        }
    }

    @Override
    public void close() {
        // The folder and the store are the caller's temporary directory; nothing else is held.
    }
}
