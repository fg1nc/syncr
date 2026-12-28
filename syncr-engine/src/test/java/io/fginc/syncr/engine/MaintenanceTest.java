package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SYN-031: known-member acknowledgement reports work, but incomplete enrollment knowledge prevents physical sweep. */
class MaintenanceTest {

    private static final String ROTATED = "rotated passphrase";

    @TempDir
    Path dir;

    private long clock = System.currentTimeMillis() + 60_000;

    private void write(Path root, String name, String text) throws IOException {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(clock += 2_000));
    }

    private Workspace init(Path root) {
        return Workspace.init(
                root,
                "filesystem",
                Map.of("root", dir.resolve("store").toString()),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover());
    }

    private Workspace connect(Path root, Identifier repoId, String passphrase) {
        return Workspace.connect(
                root,
                "filesystem",
                Map.of("root", dir.resolve("store").toString()),
                repoId,
                passphrase.toCharArray(),
                Providers.discover());
    }

    /** Uploads objects and dies before the commit: those objects reference nothing. */
    private static void orphan(Workspace ws, Path root, String name, String text) throws IOException {
        Files.writeString(root.resolve(name), text, StandardCharsets.UTF_8);
        try {
            new Publisher(ws, point -> {
                        if (point.equals("after-verified")) {
                            throw new PublisherRecoveryTest.Killed(point);
                        }
                    })
                    .publish();
            throw new AssertionError("hook did not fire");
        } catch (PublisherRecoveryTest.Killed expected) {
            // died with objects uploaded and no commit
        }
    }

    @Test
    void proposalsTrackKnownAcknowledgementsButNeverAuthorizePhysicalDeletion() throws IOException {
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Identifier repoId;
        Identifier actorB;
        try (Workspace wa = init(a)) {
            repoId = wa.config().repoId();
            write(a, "notes.txt", "v1");
            new Publisher(wa).publish();
        }
        try (Workspace wb = connect(b, repoId, Corpus.PASSPHRASE)) {
            actorB = wb.actor();
            new Indexer(wb).poll();
            new Applier(wb).apply();
            write(b, "b.txt", "from b");
            new Publisher(wb).publish();
        }
        // A: a crashed upload leaves orphans; the resumed job is abandoned so the orphans stay unreferenced.
        try (Workspace wa = init2(a)) {
            new Indexer(wa).poll();
            orphan(wa, a, "orphan.bin", "y".repeat(Corpus.SIZE.payloadCapacity() + 7));
        }
        try (Workspace wa = init2(a)) {
            Maintenance maintenance = new Maintenance(wa);
            assertTrue(maintenance.status().pending().isEmpty());
            // A's own interrupted job is in flight: it must finish before A can even acknowledge.
            assertTrue(new Publisher(wa).publish().published(), "resumes the interrupted job");
            assertEquals(
                    0,
                    new Collector(wa).run(false).candidates(),
                    "the resumed job's objects are referenced by its commit now");
            orphan(wa, a, "orphan2.bin", "z".repeat(Corpus.SIZE.payloadCapacity() + 7));
            Collector.Report before = new Collector(wa).run(false);
            assertTrue(before.candidates() >= 2, before.toString());
            // The proposer's own unfinished job holds its acknowledgment back, then it abandons... no: it must
            // resume it. A publication in flight is the whole point of the barrier.
            Maintenance.Proposed proposed = maintenance.propose();
            assertEquals(1, proposed.seq());
            assertEquals(before.candidates(), proposed.candidates());
            assertThrows(EngineException.class, maintenance::propose, "one proposal at a time");
            String held = maintenance.acknowledgeIfQuiet().orElseThrow();
            assertTrue(held.contains("in flight"), held);
            Maintenance.Status status = maintenance.status();
            assertEquals(2, status.outstanding().size(), "nobody acknowledged yet: " + status);
            assertThrows(EngineException.class, maintenance::sweep, "nothing is deleted before the acknowledgments");
            assertTrue(new Publisher(wa).publish().published(), "A finishes its job: orphan2 becomes referenced");
            String acked = maintenance.acknowledgeIfQuiet().orElseThrow();
            assertTrue(acked.startsWith("acknowledged sweep 1"), acked);
            assertTrue(maintenance.acknowledgeIfQuiet().isEmpty(), "once is enough");
            status = maintenance.status();
            assertEquals(List.of(actorB), List.copyOf(status.outstanding()), "B has not synced since");
            EngineException waiting = assertThrows(EngineException.class, maintenance::sweep);
            assertTrue(waiting.getMessage().contains("physical deletion is disabled"), waiting.getMessage());
        }
        // B has an interrupted publication of its own: no acknowledgment until it completes.
        try (Workspace wb = Workspace.open(b, Corpus.PASSPHRASE.toCharArray(), Providers.discover())) {
            new Indexer(wb).poll();
            new Applier(wb).apply();
            write(b, "late.txt", "uploaded after the proposal");
            try {
                new Publisher(wb, point -> {
                            if (point.equals("after-object-1")) {
                                throw new PublisherRecoveryTest.Killed(point);
                            }
                        })
                        .publish();
                throw new AssertionError("hook did not fire");
            } catch (PublisherRecoveryTest.Killed expected) {
                // mid-upload
            }
            String held = new Maintenance(wb).acknowledgeIfQuiet().orElseThrow();
            assertTrue(held.contains("in flight"), held);
            assertTrue(new Publisher(wb).publish().published(), "B resumes and completes");
            assertTrue(new Maintenance(wb).acknowledgeIfQuiet().orElseThrow().startsWith("acknowledged"));
        }
        // A new orphan after the proposal is not named by it and survives this sweep.
        try (Workspace wa = init2(a)) {
            orphan(wa, a, "orphan3.bin", "w".repeat(Corpus.SIZE.payloadCapacity() + 7));
            assertTrue(new Publisher(wa).publish().published(), "resume so A's own outbox is quiet again");
            Maintenance maintenance = new Maintenance(wa);
            assertTrue(maintenance.status().ready(), maintenance.status().toString());
            int onStoreBefore = new Collector(wa).run(false).candidates();
            assertThrows(EngineException.class, maintenance::sweep);
            assertTrue(
                    maintenance.status().pending().isPresent(), "intent stays diagnostic until safe deletion exists");
            assertEquals(onStoreBefore, new Collector(wa).run(false).candidates(), "objects are unchanged");
            assertTrue(new Verifier(wa).verify().ok());
        }
    }

    /** Opens A again (the repository exists); named so the flow above reads as a sequence of process lifetimes. */
    private static Workspace init2(Path root) {
        return Workspace.open(root, Corpus.PASSPHRASE.toCharArray(), Providers.discover());
    }

    @Test
    void retiredMembersLeaveTheReportButEvenFullyAcknowledgedGarbageIsRetained() throws IOException {
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Path c = Files.createDirectories(dir.resolve("c"));
        Identifier repoId;
        Identifier actorC;
        try (Workspace wa = init(a)) {
            repoId = wa.config().repoId();
            write(a, "notes.txt", "v1");
            new Publisher(wa).publish();
        }
        try (Workspace wb = connect(b, repoId, Corpus.PASSPHRASE)) {
            new Indexer(wb).poll();
            new Applier(wb).apply();
            write(b, "b.txt", "from b");
            new Publisher(wb).publish();
        }
        // C publishes once, then its upload dies before the commit and the device is never seen again:
        // those objects are true garbage, and C will never acknowledge anything.
        try (Workspace wc = connect(c, repoId, Corpus.PASSPHRASE)) {
            actorC = wc.actor();
            write(c, "c.txt", "from c");
            new Publisher(wc).publish();
            orphan(wc, c, "garbage.bin", "g".repeat(Corpus.SIZE.payloadCapacity() + 7));
        }
        try (Workspace wa = init2(a)) {
            new Indexer(wa).poll();
            new Applier(wa).apply();
            Maintenance.Proposed proposed = new Maintenance(wa).propose();
            assertTrue(proposed.candidates() >= 2, proposed.toString());
            new Maintenance(wa).acknowledgeIfQuiet().orElseThrow();
            assertEquals(2, new Maintenance(wa).status().outstanding().size(), "B and C");
            // C's device is lost: it will never acknowledge. Retiring it fences it and lifts the wait.
            new Members(wa).retire(List.of(actorC), ROTATED.toCharArray());
        }
        try (Workspace wb = Workspace.open(b, ROTATED.toCharArray(), Providers.discover())) {
            new Indexer(wb).poll();
            assertTrue(new Maintenance(wb).acknowledgeIfQuiet().orElseThrow().startsWith("acknowledged"));
        }
        try (Workspace wa = Workspace.open(a, ROTATED.toCharArray(), Providers.discover())) {
            new Indexer(wa).poll();
            Maintenance maintenance = new Maintenance(wa);
            Maintenance.Status status = maintenance.status();
            assertTrue(status.retired().contains(actorC));
            assertFalse(status.outstanding().contains(actorC), "retired members are not waited for");
            assertTrue(status.ready(), status.toString());
            int before = new Collector(wa).run(false).objectsOnStore();
            assertThrows(EngineException.class, maintenance::sweep);
            assertEquals(before, new Collector(wa).run(false).objectsOnStore(), "all objects remain");
            assertTrue(new Collector(wa).run(false).candidates() >= 2, "unreachable objects remain protected");
            assertTrue(new Verifier(wa).verify(true).ok(), "every commit still verifies after the refused sweep");
            assertEquals("from c", Files.readString(a.resolve("c.txt")), "C's accepted history is untouched");
        }
    }
}
