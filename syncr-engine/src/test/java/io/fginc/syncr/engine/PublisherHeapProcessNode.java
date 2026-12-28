package io.fginc.syncr.engine;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** Publishes one file of the requested size under whatever heap the launcher gave this JVM. */
public final class PublisherHeapProcessNode {
    private PublisherHeapProcessNode() {}

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Path location = Path.of(args[1]);
        long bytes = Long.parseLong(args[2]);
        Files.createDirectories(root);
        byte[] chunk = new byte[1 << 20];
        try (OutputStream out = Files.newOutputStream(root.resolve("large.bin"))) {
            for (long written = 0; written < bytes; written += chunk.length) {
                chunk[0] = (byte) written; // not all-equal, not random: cheap to produce, distinct segments
                out.write(chunk, 0, (int) Math.min(chunk.length, bytes - written));
            }
        }
        try (Workspace ws = Corpus.init(root, location)) {
            Publisher.Outcome outcome = new Publisher(ws).publish();
            System.out.println((outcome.published() ? "PUBLISHED " : "FAILED ") + outcome);
            System.out.flush();
        }
    }
}
