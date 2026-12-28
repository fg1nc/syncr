package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * TEST-STRATEGY.md: a transfer completes within the heap budget, demonstrating
 * streaming rather than file-sized buffering. The publisher runs in a JVM whose
 * heap, sized for Argon2 and little else, is a third of the one file it publishes.
 */
class PublisherHeapProcessTest {

    private static final long FILE_BYTES = 320L << 20;
    private static final String HEAP = "-Xmx112m";

    @TempDir
    Path dir;

    @Test
    @Timeout(120)
    void aFileLargerThanTheHeapPublishesInOneCommit() throws Exception {
        Path root = dir.resolve("root");
        Path location = dir.resolve("provider");
        List<String> command = new ArrayList<>(List.of(
                ProcessHandle.current().info().command().orElseThrow(),
                HEAP,
                "-cp",
                System.getProperty("probe.classpath"),
                PublisherHeapProcessNode.class.getName(),
                root.toString(),
                location.toString(),
                Long.toString(FILE_BYTES)));
        Process publisher =
                new ProcessBuilder(command).redirectErrorStream(true).start();
        StringBuilder output = new StringBuilder();
        try (BufferedReader reader =
                new BufferedReader(new InputStreamReader(publisher.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append('\n');
            }
        }
        assertTrue(publisher.waitFor(100, TimeUnit.SECONDS), "publisher process did not finish");
        assertEquals(0, publisher.exitValue(), output.toString());
        assertTrue(output.toString().contains("PUBLISHED "), output.toString());
        try (Workspace ws = Corpus.open(root)) {
            assertEquals(1, new Indexer(ws).index().commits().size(), "exactly one commit");
            assertTrue(new Verifier(ws).verify().ok());
        }
    }
}
