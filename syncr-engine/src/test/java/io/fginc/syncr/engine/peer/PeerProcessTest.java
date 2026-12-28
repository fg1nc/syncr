package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.engine.PrivateFiles;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@SuppressWarnings("try")
class PeerProcessTest {
    @TempDir
    Path dir;

    @Test
    @Timeout(60)
    void independentProcessesAuthenticateWithPersistedExplicitPairingAfterBothRestart() throws Exception {
        Path rootA, rootB, configA, configB;
        String deviceA, deviceB, actorB, generationB;
        try (var f = new PeerTestSupport(dir)) {
            rootA = f.rootA;
            rootB = f.rootB;
            configA = f.configA;
            configB = f.configB;
            deviceA = f.identityA.deviceId();
            deviceB = f.identityB.deviceId();
            actorB = f.repoB.open().actorId();
            generationB = f.repoB.open().storeGeneration();
            PrivateFiles.write(configA.resolve("secret"), PeerTestSupport.PASSPHRASE);
            PrivateFiles.write(configB.resolve("secret"), PeerTestSupport.PASSPHRASE);
            PrivateFiles.write(configA.resolve("generation"), f.repoA.open().storeGeneration());
            PrivateFiles.write(configB.resolve("generation"), generationB);
        }
        String expected = "PASS " + deviceB + " " + actorB + " " + generationB;
        for (int restart = 0; restart < 2; restart++) {
            Process server = start(rootA.toString(), configA.toString(), "listen");
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(server.getInputStream()))) {
                String ready = lines.readLine();
                assertNotNull(ready);
                assertTrue(ready.startsWith("READY "), ready);
                String port = ready.substring(6);
                Process client = start(rootB.toString(), configB.toString(), "connect", port, deviceA);
                try {
                    assertTrue(client.waitFor(20, TimeUnit.SECONDS), "client process hung");
                    String output = new String(
                                    client.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                            .trim();
                    assertEquals(0, client.exitValue(), output);
                    assertEquals(expected, output);
                    assertEquals("AUTHENTICATED true", lines.readLine());
                } finally {
                    client.destroyForcibly();
                }
                server.getOutputStream().write('\n');
                server.getOutputStream().flush();
                assertTrue(server.waitFor(10, TimeUnit.SECONDS));
                assertEquals(0, server.exitValue());
            } finally {
                server.destroyForcibly();
            }
        }
    }

    private static Process start(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(
                ProcessHandle.current().info().command().orElseThrow(),
                "-Xmx512m",
                "-cp",
                System.getProperty("probe.classpath"),
                PeerProcessNode.class.getName()));
        command.addAll(List.of(args));
        return new ProcessBuilder(command).redirectErrorStream(true).start();
    }
}
