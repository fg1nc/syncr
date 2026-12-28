package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.engine.peer.PeerIdentity;
import io.fginc.syncr.engine.peer.PeerTrustStore;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.RepositoryPath;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@SuppressWarnings("try")
class PeerReplicationProcessTest {
    @TempDir
    Path dir;

    @Test
    @Timeout(90)
    void abruptReceiverCrashesAfterObjectAndCompleteRetentionResumeWithoutFreshPublication() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path rootA = dir.resolve("air"), rootB = dir.resolve("mini");
        Path deviceA = dir.resolve("device-air"), deviceB = dir.resolve("device-mini");
        String sourceDevice, receiverActor, receiverGeneration;
        Map<String, String> exact;
        try (var a = Workspace.initPeer(rootA, Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE);
                var b = Workspace.joinPeer(
                        rootB,
                        Corpus.PASSPHRASE.toCharArray(),
                        a.provider().getBytes(Workspace.BOOTSTRAP, Corpus.SIZE.b()));
                var trustA = new PeerTrustStore(deviceA);
                var trustB = new PeerTrustStore(deviceB)) {
            Files.writeString(rootA.resolve("note.txt"), "first retained history");
            new Publisher(a).publish(Scanner.HashPolicy.ALL);
            Files.writeString(rootA.resolve("note.txt"), "second retained history");
            new Publisher(a).publish(Scanner.HashPolicy.ALL);
            var identityA = PeerIdentity.create(deviceA.resolve("identity"));
            var identityB = PeerIdentity.create(deviceB.resolve("identity"));
            sourceDevice = identityA.deviceId();
            receiverActor = b.actor().hex();
            receiverGeneration = b.retainedStore().orElseThrow().generation().hex();
            trustA.approve(
                    identityB.deviceId(),
                    a.config().repoId().hex(),
                    rootA,
                    a.actor().hex(),
                    b.actor().hex());
            trustB.approve(
                    identityA.deviceId(),
                    b.config().repoId().hex(),
                    rootB,
                    b.actor().hex(),
                    a.actor().hex());
            PrivateFiles.write(deviceA.resolve("secret"), Corpus.PASSPHRASE);
            PrivateFiles.write(deviceB.resolve("secret"), Corpus.PASSPHRASE);
            exact = exactObjects(rootA);
        }
        Process server = start(rootA.toString(), deviceA.toString(), "listen");
        try (BufferedReader output =
                new BufferedReader(new InputStreamReader(server.getInputStream(), StandardCharsets.UTF_8))) {
            String ready = output.readLine();
            assertNotNull(ready);
            assertTrue(ready.startsWith("READY "), ready);
            String port = ready.substring(6);
            for (String mode : List.of("crash-object", "crash-retained", "finish")) {
                Process receiver = start(rootB.toString(), deviceB.toString(), mode, port, sourceDevice);
                try {
                    assertTrue(receiver.waitFor(25, TimeUnit.SECONDS), "receiver process did not finish " + mode);
                    String result = new String(receiver.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                    int expectedExit = mode.equals("crash-object") ? 71 : mode.equals("crash-retained") ? 72 : 0;
                    assertEquals(expectedExit, receiver.exitValue(), result);
                    assertEquals(
                            switch (mode) {
                                case "crash-object" -> "OBJECT_DURABLE";
                                case "crash-retained" -> "HISTORY_DURABLE";
                                default -> "COMPLETE " + receiverActor + " " + receiverGeneration;
                            },
                            result);
                } finally {
                    receiver.destroyForcibly();
                }
            }
            assertEquals("second retained history", Files.readString(rootB.resolve("note.txt")));
            assertEquals(exact, exactObjects(rootB));
            try (var recovered = Workspace.openPeer(rootB, Corpus.PASSPHRASE.toCharArray())) {
                assertEquals(
                        2,
                        new History(recovered)
                                .list(new RepositoryPath("note.txt"))
                                .size());
                assertEquals(receiverActor, recovered.actor().hex());
                assertEquals(
                        receiverGeneration,
                        recovered.retainedStore().orElseThrow().generation().hex());
            }
            server.getOutputStream().write('\n');
            server.getOutputStream().flush();
            assertTrue(server.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, server.exitValue());
        } finally {
            server.destroyForcibly();
        }
    }

    private static Map<String, String> exactObjects(Path root) throws Exception {
        Path objects = Config.stateDirectory(root).resolve("retained/objects");
        Map<String, String> result = new TreeMap<>();
        try (var paths = Files.walk(objects)) {
            for (Path path : paths.filter(Files::isRegularFile).toList())
                result.put(objects.relativize(path).toString(), Sha256.hex(Sha256.of(Files.readAllBytes(path))));
        }
        return result;
    }

    private static Process start(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(
                ProcessHandle.current().info().command().orElseThrow(),
                "-Xmx512m",
                "-cp",
                System.getProperty("probe.classpath"),
                PeerReplicationProcessNode.class.getName()));
        command.addAll(List.of(args));
        return new ProcessBuilder(command).redirectErrorStream(true).start();
    }
}
