package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;

/** A demonstrator corpus and the comparison that proves byte-exact restoration. */
final class Corpus {

    static final WireSize SIZE = new WireSize(WireSize.MIN);
    static final String PASSPHRASE = "correct horse battery staple";

    private Corpus() {}

    /** Empty, tiny, P-sized, multi-segment and nested files plus an empty directory. */
    static void write(Path root) throws IOException {
        int p = SIZE.payloadCapacity();
        Files.createDirectories(root.resolve("docs/deep/er"));
        Files.createDirectories(root.resolve("empty-dir"));
        Files.write(root.resolve("empty.txt"), new byte[0]);
        Files.writeString(root.resolve("hello.txt"), "hello, world\n", StandardCharsets.UTF_8);
        Files.write(root.resolve("docs/exact.bin"), bytes(1, p));
        Files.write(root.resolve("docs/deep/er/big.bin"), bytes(2, 2 * p + 4321));
        Files.write(root.resolve("docs/small.bin"), bytes(3, 777));
        Files.writeString(root.resolve("café.txt"), "accents\n", StandardCharsets.UTF_8);
        Files.writeString(root.resolve(".syncrignore"), "*.log\n", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("noise.log"), "ignored\n", StandardCharsets.UTF_8);
    }

    static byte[] bytes(long seed, int length) {
        byte[] out = new byte[length];
        new Random(seed).nextBytes(out);
        return out;
    }

    /** Relative path to SHA-256 for every regular file, plus directories with an empty value. */
    static Map<String, String> snapshot(Path root, boolean includeIgnored) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.toList()) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (rel.isEmpty() || rel.equals(".syncrignore") || rel.startsWith(".syncr")) {
                    continue;
                }
                if (!includeIgnored && rel.endsWith(".log")) {
                    continue;
                }
                if (Files.isDirectory(p)) {
                    out.put(rel, "");
                } else {
                    out.put(
                            rel,
                            io.fginc.syncr.format.Sha256.hex(io.fginc.syncr.format.Sha256.of(Files.readAllBytes(p))));
                }
            }
        }
        return out;
    }

    static Workspace init(Path root, Path location) {
        return Workspace.init(
                root,
                "filesystem",
                Map.of("root", location.toString()),
                PASSPHRASE.toCharArray(),
                SIZE,
                Providers.discover());
    }

    static Workspace open(Path root) {
        return Workspace.open(root, PASSPHRASE.toCharArray(), Providers.discover());
    }

    static Workspace openWith(Path root, String providerId) {
        return Workspace.open(root, PASSPHRASE.toCharArray(), Providers.discover());
    }
}
