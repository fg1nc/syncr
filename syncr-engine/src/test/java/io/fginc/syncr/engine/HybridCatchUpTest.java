package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageProviderFactory;
import io.fginc.syncr.testkit.ProviderFaults;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What a backend buys a P2P folder (SYN-050). A direct route needs both devices awake at once, so
 * a folder that only has peers stops moving the moment one of them sleeps. The backend is the
 * destination that holds the same commits until the other device comes back, and these are the two
 * properties that claim rests on: a device collects from the server with the sender gone, and an
 * unreachable server owes work rather than losing it.
 */
class HybridCatchUpTest {
    private static final String PASSPHRASE = "hybrid catch up protected local input";

    @TempDir
    Path dir;

    @BeforeEach
    void retainedStorageIsSupported() {
        Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "retained history requires POSIX file attribute views");
    }

    @Test
    void aSecondDeviceCollectsFromTheServerWhileTheSenderIsShutDown() throws Exception {
        Path root = Files.createDirectories(dir.resolve("notes"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        hybrid(root, backend, ws -> {
            Files.writeString(root.resolve("note.txt"), "written while the other slept", StandardCharsets.UTF_8);
            assertEquals("LOCAL_COMMITTED", publish(ws).state());
            assertTrue(drain(new BackendDelivery(ws)).complete(), "the server has it");
        });

        // The sender is not merely idle: it is closed for the whole of what follows, which is the
        // thing a direct route cannot do.
        Path second = dir.resolve("second");
        try (Workspace ws = Workspace.connect(
                second,
                "filesystem",
                Map.of("root", backend.toString()),
                repositoryOf(root),
                PASSPHRASE.toCharArray(),
                Providers.discover())) {
            new Indexer(ws).poll();
            new Applier(ws).apply();
            assertEquals(
                    "written while the other slept",
                    Files.readString(second.resolve("note.txt"), StandardCharsets.UTF_8));
        }
    }

    @Test
    void anUnreachableServerOwesTheWorkAcrossARestartAndNeedsNoNewEditToFinishIt() throws Exception {
        Path root = Files.createDirectories(dir.resolve("notes"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        ProviderFaults faults = new ProviderFaults();
        Providers providers = Providers.of(java.util.List.of(faults.wrap(filesystem())));

        try (Workspace ws = Workspace.initPeer(root, PASSPHRASE.toCharArray(), new WireSize(WireSize.MIN))) {
            assertTrue(ws.retainedStore().isPresent());
        }
        try (Workspace ws = Workspace.attachBackend(
                root,
                "filesystem",
                Map.of("root", backend.toString()),
                PASSPHRASE.toCharArray(),
                providers,
                Credentials.none())) {
            Files.writeString(root.resolve("first.txt"), "delivered while it was up", StandardCharsets.UTF_8);
            assertEquals("LOCAL_COMMITTED", publish(ws).state());
            assertTrue(drain(new BackendDelivery(ws)).complete());
        }

        long owed;
        try (Workspace ws = Workspace.open(root, PASSPHRASE.toCharArray(), providers, Credentials.none())) {
            faults.arm(ProviderFaults.Fault.PARTITION, ProviderFaults.Operation.PUT);
            Files.writeString(root.resolve("second.txt"), "captured with the server down", StandardCharsets.UTF_8);
            // Capture and the peer half are unaffected: retention comes first, and the backend is
            // a destination rather than a gate.
            assertEquals("LOCAL_COMMITTED", publish(ws).state());
            BackendDelivery.Status stalled = new BackendDelivery(ws).deliver();
            assertFalse(stalled.complete(), stalled.toString());
            assertFalse(stalled.detail().isBlank(), "the reason is kept where status can report it");
            owed = stalled.pending();
            assertTrue(owed > 0);
        }

        // Reopened, the root still knows what it owes. The watermark is durable, so nothing about
        // the outage depends on the process that saw it.
        try (Workspace ws = Workspace.open(root, PASSPHRASE.toCharArray(), providers, Credentials.none())) {
            assertEquals(owed, new BackendDelivery(ws).status().pending(), "what is owed survives a restart");
        }

        faults.arm(ProviderFaults.Fault.NONE, ProviderFaults.Operation.PUT);
        try (Workspace ws = Workspace.open(root, PASSPHRASE.toCharArray(), providers, Credentials.none())) {
            // No new edit and no new commit: the same work resumes because it was never lost.
            assertTrue(drain(new BackendDelivery(ws)).complete(), "delivery resumes on its own");
        }

        Path second = dir.resolve("second");
        try (Workspace ws = Workspace.connect(
                second,
                "filesystem",
                Map.of("root", backend.toString()),
                repositoryOf(root),
                PASSPHRASE.toCharArray(),
                Providers.discover())) {
            new Indexer(ws).poll();
            new Applier(ws).apply();
            assertEquals(
                    "captured with the server down",
                    Files.readString(second.resolve("second.txt"), StandardCharsets.UTF_8),
                    "what was owed during the outage reached the server afterwards");
        }
    }

    private static StorageProviderFactory filesystem() {
        return Providers.discover().factory("filesystem").orElseThrow();
    }

    @Test
    void aFullServerKeepsTheHistoryAndSaysWhatIsWrong() throws Exception {
        Path root = Files.createDirectories(dir.resolve("notes"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        ProviderFaults faults = new ProviderFaults();
        Providers providers = Providers.of(java.util.List.of(faults.wrap(filesystem())));

        try (Workspace ws = Workspace.initPeer(root, PASSPHRASE.toCharArray(), new WireSize(WireSize.MIN))) {
            assertTrue(ws.retainedStore().isPresent());
        }
        try (Workspace ws = Workspace.attachBackend(
                root,
                "filesystem",
                Map.of("root", backend.toString()),
                PASSPHRASE.toCharArray(),
                providers,
                Credentials.none())) {
            assertTrue(ws.config().hybrid());
        }

        try (Workspace ws = Workspace.open(root, PASSPHRASE.toCharArray(), providers, Credentials.none())) {
            faults.arm(ProviderFaults.Fault.QUOTA, ProviderFaults.Operation.PUT);
            Files.writeString(root.resolve("note.txt"), "must survive a full server", StandardCharsets.UTF_8);

            // Running out of room on somebody else's disk is not a reason to lose a version of
            // your own file. Capture and retention happen before delivery and do not consult it.
            assertEquals("LOCAL_COMMITTED", publish(ws).state());
            BackendDelivery.Status stalled = new BackendDelivery(ws).deliver();
            assertFalse(stalled.complete(), stalled.toString());
            assertTrue(
                    stalled.detail().toLowerCase(java.util.Locale.ROOT).contains("quota")
                            || stalled.detail()
                                    .toLowerCase(java.util.Locale.ROOT)
                                    .contains("space"),
                    "the reason names the problem rather than the exception: " + stalled.detail());

            // The durable history is whole: it verifies, and the version is there to be read.
            assertTrue(new Verifier(ws).verify().ok(), new Verifier(ws).verify().toString());
            assertEquals(
                    1,
                    new History(ws)
                            .list(new io.fginc.syncr.model.RepositoryPath("note.txt"))
                            .size());
            assertEquals(
                    "must survive a full server", Files.readString(root.resolve("note.txt"), StandardCharsets.UTF_8));
        }

        faults.arm(ProviderFaults.Fault.NONE, ProviderFaults.Operation.PUT);
        try (Workspace ws = Workspace.open(root, PASSPHRASE.toCharArray(), providers, Credentials.none())) {
            assertTrue(drain(new BackendDelivery(ws)).complete(), "and room on the server finishes it");
        }
    }

    @Test
    void aFolderOpensAndKeepsWorkingWhenTheServerCannotBeOpenedAtAll() throws Exception {
        Path root = Files.createDirectories(dir.resolve("notes"));
        Path backend = Files.createDirectories(dir.resolve("backend"));
        hybrid(root, backend, ws -> {
            Files.writeString(root.resolve("first.txt"), "while the server was there", StandardCharsets.UTF_8);
            assertEquals("LOCAL_COMMITTED", publish(ws).state());
            assertTrue(drain(new BackendDelivery(ws)).complete());
        });

        // Not a failing put but a location that cannot be opened at all, which is what a dead
        // host, a wrong path or an expired credential looks like to the provider.
        deleteTree(backend);
        Files.writeString(backend, "not a directory", StandardCharsets.UTF_8);

        try (Workspace ws = open(root)) {
            // Opening is the property. The retained half is local, so a server that cannot be
            // reached must not stop the folder being opened, captured into, verified or served.
            assertTrue(ws.config().hybrid());
            assertTrue(ws.retainedStore().isPresent());

            Files.writeString(root.resolve("second.txt"), "captured with no server", StandardCharsets.UTF_8);
            assertEquals("LOCAL_COMMITTED", publish(ws).state());
            assertTrue(new Verifier(ws).verify().ok(), new Verifier(ws).verify().toString());
            assertEquals(
                    2,
                    new History(ws)
                                    .list(new io.fginc.syncr.model.RepositoryPath("second.txt"))
                                    .size()
                            + 1,
                    "the new version is in history");

            BackendDelivery.Status owed = new BackendDelivery(ws).deliver();
            assertFalse(owed.complete(), owed.toString());
            assertFalse(owed.detail().isBlank(), "and the server is reported as the thing that is wrong");
            // One classification and one piece of advice. Re-raising the provider's formatted
            // message would tell a reader to check the configuration and the network at once.
            assertEquals(
                    1,
                    owed.detail().split("cannot create", -1).length - 1,
                    "the reason is not wrapped twice: " + owed.detail());
        }

        // The server comes back at the same location, with what it already had.
        Files.delete(backend);
        Files.createDirectories(backend);
        try (Workspace ws = open(root)) {
            // Nothing needs re-capturing: what was owed is delivered, controls included.
            assertTrue(drain(new BackendDelivery(ws)).complete(), "delivery finishes once it can be opened");
        }
    }

    private interface Work {
        void run(Workspace ws) throws Exception;
    }

    /** A folder with both destinations, as {@code syncr peer init} then {@code peer backend} leaves it. */
    private void hybrid(Path root, Path backend, Work work) throws Exception {
        try (Workspace ws = Workspace.initPeer(root, PASSPHRASE.toCharArray(), new WireSize(WireSize.MIN))) {
            assertTrue(ws.retainedStore().isPresent());
        }
        try (Workspace ws = Workspace.attachBackend(
                root,
                "filesystem",
                Map.of("root", backend.toString()),
                PASSPHRASE.toCharArray(),
                Providers.discover(),
                Credentials.none())) {
            work.run(ws);
        }
    }

    private static void deleteTree(Path path) throws IOException {
        try (java.util.stream.Stream<Path> walk = Files.walk(path)) {
            for (Path entry : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(entry);
            }
        }
    }

    private Workspace open(Path root) {
        return Workspace.open(root, PASSPHRASE.toCharArray(), Providers.discover(), Credentials.none());
    }

    private io.fginc.syncr.crypto.Identifier repositoryOf(Path root) {
        return Config.loadReadOnly(root).repoId();
    }

    private static Publisher.Outcome publish(Workspace ws) throws IOException {
        return new Publisher(ws).publish(Scanner.HashPolicy.ALL);
    }

    private static BackendDelivery.Status drain(BackendDelivery delivery) {
        BackendDelivery.Status status = delivery.status();
        for (int i = 0; i < 16 && !status.complete(); i++) {
            status = delivery.deliver();
        }
        return status;
    }
}
