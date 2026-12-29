package io.fginc.syncr.probes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Process-kill recovery evidence. The OS and device remain powered throughout this test. */
class DatabaseDurabilityProbeTest {
    private static final int STALLED_SECONDS = 45;
    private static final String ENDED = "writer output ended";

    @TempDir
    Path dir;

    @ParameterizedTest
    @EnumSource(DatabaseProfile.class)
    @Timeout(600)
    void committedPrefixSurvivesAccordingToTheConfiguredAcknowledgement(DatabaseProfile profile) throws Exception {
        for (int count : new int[] {1, 127, 3000}) {
            Path path = dir.resolve(profile.name() + "-" + count);
            // Persist the empty schema first: the experiment measures rows, not whether CREATE TABLE survived.
            try (Connection c = profile.open(path);
                    Statement s = c.createStatement()) {
                s.execute("CREATE TABLE seq (n BIGINT PRIMARY KEY, payload VARCHAR(64))");
                profile.shutdown(c);
            }
            killWriter(profile, path, count);
            try (Connection c = profile.openAfterForcedTermination(path);
                    Statement s = c.createStatement()) {
                long rows = 0;
                try (ResultSet rs = s.executeQuery("SELECT n, payload FROM seq ORDER BY n")) {
                    while (rs.next()) {
                        rows++;
                        assertEquals(rows, rs.getLong(1), "recovered rows must be a gapless prefix");
                        assertEquals("row-" + rows, rs.getString(2), "committed payload must be intact");
                    }
                }
                assertTrue(rows <= count, "the uncommitted row must not survive");
                if (profile.zeroDelay) {
                    assertEquals(count, rows, "every acknowledged commit must survive a process kill");
                }
                System.out.printf(
                        "%s Java=%s ack=%d recovered=%d lost=%d uncommitted=absent%n",
                        profile, Runtime.version(), count, rows, count - rows);
                profile.shutdown(c);
            }
        }
    }

    private static void killWriter(DatabaseProfile profile, Path path, int count) throws Exception {
        String java = ProcessHandle.current().info().command().orElseThrow();
        String classpath = System.getProperty("probe.classpath", System.getProperty("java.class.path"));
        Process child = new ProcessBuilder(
                        java,
                        "-cp",
                        classpath,
                        DatabaseWriter.class.getName(),
                        profile.name(),
                        path.toString(),
                        Integer.toString(count))
                .redirectErrorStream(true)
                .start();
        BlockingQueue<String> output = new LinkedBlockingQueue<>();
        Thread reader = Thread.ofVirtual().start(() -> {
            try (BufferedReader lines =
                    new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = lines.readLine()) != null) output.add(line);
            } catch (IOException e) {
                output.add(e.toString());
            }
            output.add(ENDED);
        });
        try {
            awaitReady(output, count);
        } finally {
            // Kill before closing stdout. Otherwise a blocked reader/pipe can delay the actual kill.
            child.destroyForcibly();
            assertTrue(child.waitFor(10, TimeUnit.SECONDS), "writer must exit after forced termination");
            reader.join(10_000);
            assertTrue(!reader.isAlive(), "writer output reader must terminate");
        }
    }

    /** A synchronous commit waits for the disk, so the time is bounded between two signs of progress, not in total. */
    private static void awaitReady(BlockingQueue<String> output, int count) throws InterruptedException {
        List<String> seen = new ArrayList<>();
        while (true) {
            String line = output.poll(STALLED_SECONDS, TimeUnit.SECONDS);
            if (line == null) fail("writer made no progress for " + STALLED_SECONDS + " s; it said " + seen);
            if (line.equals(ENDED)) fail("writer died before ready; it said " + seen);
            if (line.equals("ready " + count)) return;
            seen.add(line);
        }
    }
}
