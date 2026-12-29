package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Memory that is short when the daemon starts delays its folders: each one is reported with the
 * reason, opens once there is room, and its direct devices then connect without a restart. The
 * daemon runs in a JVM of its own, whose heap the node fills.
 */
class PeerLowMemoryProcessTest {

    @TempDir
    Path dir;

    @Test
    @Timeout(180)
    void foldersThatLackedMemoryAtStartOpenLaterAndReachTheirDevices() throws Exception {
        Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "retained peer storage requires POSIX file attribute views");
        Process daemon = new ProcessBuilder(List.of(
                        ProcessHandle.current().info().command().orElseThrow(),
                        "-XX:+UseG1GC",
                        "-Xmx" + PeerLowMemoryProcessNode.HEAP_MIB + "m",
                        "-cp",
                        System.getProperty("probe.classpath"),
                        PeerLowMemoryProcessNode.class.getName(),
                        dir.toString()))
                .redirectErrorStream(true)
                .start();
        String output = new String(daemon.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(daemon.waitFor(10, TimeUnit.SECONDS), "the daemon process did not finish");
        assertEquals(0, daemon.exitValue(), output);
        assertTrue(output.contains("RECOVERED"), output);
    }
}
