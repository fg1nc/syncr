package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.format.SealedObject;
import io.fginc.syncr.format.Sha256;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Frozen ciphertext for one publication: every sealed object as a file under
 * {@code .syncr/spool/<seq>/}, fsynced, plus an {@code index} listing them in
 * upload order with their hashes. A retry reads these exact bytes; nothing is
 * ever re-encrypted (PROTOCOL.md section 6).
 */
final class Spool {

    /** One spooled object in upload order. */
    record Item(ObjectKind kind, String namespace, String name, Path file, byte[] hash, long length) {}

    private final Path dir;
    private final boolean retained;

    Spool(Path stateDirectory, long seq) {
        this(stateDirectory, seq, false);
    }

    Spool(Path stateDirectory, long seq, boolean retained) {
        this.dir = stateDirectory.resolve("spool").resolve(Long.toString(seq));
        this.retained = retained;
    }

    Path directory() {
        return dir;
    }

    /**
     * Objects arrive one at a time and each is durable before the next is
     * accepted; the index is written by {@link #complete()} and by nothing
     * else, so its presence means the spool is complete. Closing without
     * completing leaves a partial spool that {@link #discard()} clears.
     */
    final class Writer implements AutoCloseable {
        private final List<String> index = new ArrayList<>();
        private boolean completed;

        private Writer() throws IOException {
            if (retained) {
                RetainedFiles.directory(dir);
            } else {
                Files.createDirectories(dir);
            }
        }

        void add(SealedObject o) throws IOException {
            if (completed) {
                throw new IllegalStateException("spool already complete");
            }
            Path file = dir.resolve(String.format("%06d.obj", index.size()));
            byte[] bytes = o.bytes();
            write(file, bytes);
            index.add(o.kind() + "\t" + o.namespace() + "\t" + o.name() + "\t" + file.getFileName() + "\t"
                    + Sha256.hex(o.hash()) + "\t" + bytes.length);
        }

        void complete() throws IOException {
            write(
                    dir.resolve("index.tmp"),
                    String.join("\n", index).concat("\n").getBytes(StandardCharsets.UTF_8));
            Files.move(
                    dir.resolve("index.tmp"),
                    dir.resolve("index"),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            if (retained) {
                RetainedFiles.force(dir);
            }
            completed = true;
        }

        @Override
        public void close() {}
    }

    Writer open() throws IOException {
        return new Writer();
    }

    /** Writes every object then the index, for a publication small enough to be held in memory. */
    void freeze(List<SealedObject> uploadOrder) throws IOException {
        try (Writer writer = open()) {
            for (SealedObject o : uploadOrder) {
                writer.add(o);
            }
            writer.complete();
        }
    }

    /** Empty when the spool was never completed; a partial spool is discarded by the caller. */
    Optional<List<Item>> read() throws IOException {
        Path index = dir.resolve("index");
        if (retained) {
            RetainedFiles.check(index);
        }
        if (!Files.isRegularFile(index)) {
            return Optional.empty();
        }
        List<Item> items = new ArrayList<>();
        for (String line : Files.readAllLines(index, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            String[] f = line.split("\t");
            if (f.length != 6 || !f[3].matches("[0-9]{6}\\.obj")) {
                throw new IOException("invalid frozen publication index; preserve for repair");
            }
            Path file = dir.resolve(f[3]);
            if (retained) {
                RetainedFiles.check(file);
            }
            byte[] hash = java.util.HexFormat.of().parseHex(f[4]);
            long length = Long.parseLong(f[5]);
            if (!Files.isRegularFile(file)
                    || retained
                            && (length < io.fginc.syncr.crypto.WireSize.MIN
                                    || length > io.fginc.syncr.crypto.WireSize.MAX)
                    || Files.size(file) != length
                    || !java.util.Arrays.equals(Sha256.of(Files.readAllBytes(file)), hash)) {
                throw new IOException("spool object " + file + " is missing or corrupt");
            }
            items.add(new Item(ObjectKind.valueOf(f[0]), f[1], f[2], file, hash, length));
        }
        return Optional.of(items);
    }

    private void write(Path file, byte[] bytes) throws IOException {
        if (retained) {
            RetainedFiles.write(file, bytes);
        } else {
            writeDurably(file, bytes);
        }
    }

    void discard() throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path p : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static void writeDurably(Path file, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(
                file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            channel.write(java.nio.ByteBuffer.wrap(bytes));
            channel.force(true);
        }
    }
}
