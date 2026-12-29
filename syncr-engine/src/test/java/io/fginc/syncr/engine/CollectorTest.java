package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SYN-031: reachability and age reports remain available, but physical deletion is refused. */
class CollectorTest {

    @TempDir
    Path dir;

    private long clock = System.currentTimeMillis() + 60_000;

    private void write(Path root, String name, String text) throws IOException {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(clock += 2_000));
    }

    private static Workspace init(Path root) {
        return Workspace.init(
                root,
                "filesystem",
                Map.of("root", root.resolveSibling("store").toString()),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover());
    }

    @Test
    void unreferencedObjectsAreReportedAfterGraceButPhysicalDeletionRemainsDisabled() throws IOException {
        Path a = Files.createDirectories(dir.resolve("a"));
        AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
        try (Workspace wa = init(a)) {
            write(a, "notes.txt", "v1");
            write(a, "big.bin", "x".repeat(Corpus.SIZE.payloadCapacity() * 2 + 100));
            new Publisher(wa).publish();
            write(a, "notes.txt", "v2");
            new Publisher(wa).publish();
            new Checkpoints(wa).write().orElseThrow();
            Collector collector = new Collector(wa, now::get, Duration.ofDays(7));
            Collector.Report clean = collector.run(false);
            assertEquals(2, clean.commitsWalked());
            assertEquals(1, clean.checkpointsWalked());
            assertEquals(0, clean.candidates(), "everything on a healthy store is reachable: " + clean);
            assertEquals(clean.objectsOnStore(), clean.reachable());

            // A publication dies after its objects went up but before its commit: those objects reference nothing.
            write(a, "orphan.bin", "y".repeat(Corpus.SIZE.payloadCapacity() + 7));
            try {
                new Publisher(wa, point -> {
                            if (point.equals("after-verified")) {
                                throw new PublisherRecoveryTest.Killed(point);
                            }
                        })
                        .publish();
                throw new AssertionError("hook did not fire");
            } catch (PublisherRecoveryTest.Killed expected) {
                // the process died with objects uploaded and no commit
            }
            Collector.Report first = collector.run(false);
            assertTrue(
                    first.candidates() >= 2, "the orphaned data objects and changeset page are unreferenced: " + first);
            assertEquals(first.candidates(), first.newCandidates());
            assertEquals(0, first.deletable());
            assertThrows(EngineException.class, () -> collector.run(true));
            Collector.Report tooEarly = collector.run(false);
            assertEquals(0, tooEarly.deleted(), "within the grace period nothing goes: " + tooEarly);
            assertEquals(0, tooEarly.newCandidates(), "already known");

            // The publisher resumes days later: it re-uploads from its spool before publishing the root.
            now.set(now.get().plus(Duration.ofDays(8)));
            assertThrows(EngineException.class, () -> collector.run(true));
            Collector.Report late = collector.run(false);
            assertEquals(0, late.deleted(), "elapsed grace cannot prove all-writer quiescence");
            assertEquals(first.objectsOnStore(), late.objectsOnStore(), "all bytes stay present");
            assertTrue(new Verifier(wa).verify(true).ok(), "every commit still verifies after the refused sweep");
        }
        // A fresh workspace on the same folder resumes the interrupted job; its objects remained protected meanwhile.
        try (Workspace again = Corpus.open(a)) {
            ws(again).transaction(tx -> {
                // Make the job look old enough for re-verification.
                try (var p = tx.connection()
                        .prepareStatement("UPDATE outbox SET created_at = DATEADD('DAY', -8, CURRENT_TIMESTAMP)")) {
                    p.executeUpdate();
                }
                return null;
            });
            Publisher.Outcome resumed = new Publisher(again).publish();
            assertTrue(resumed.published(), resumed.toString());
            assertEquals(3, resumed.seq().orElseThrow());
            assertTrue(new Verifier(again).verify().ok(), "the resumed commit's objects are back on the store");
            Collector.Report after = new Collector(again, Instant::now, Duration.ofDays(7)).run(false);
            assertEquals(0, after.candidates(), "nothing unreferenced remains: " + after);
        }
    }

    private static io.fginc.syncr.state.h2.StateStore ws(Workspace w) {
        return w.state();
    }

    @Test
    void allCheckpointRootsRemainProtectedWhenPhysicalCollectionIsDisabled() throws IOException {
        Path a = Files.createDirectories(dir.resolve("a"));
        try (Workspace wa = init(a)) {
            for (int i = 1; i <= 5; i++) {
                write(a, "notes.txt", "v" + i);
                new Publisher(wa).publish();
                new Checkpoints(wa).write().orElseThrow();
            }
            assertEquals(5, new Checkpoints(wa).available().size());
            Collector collector = new Collector(wa, Instant::now, Duration.ofDays(7));
            Collector.Report dry = collector.run(false);
            assertEquals(5, dry.checkpointsWalked());
            assertThrows(EngineException.class, () -> collector.run(true));
            assertEquals(5, new Checkpoints(wa).available().size(), "every checkpoint remains");
            assertEquals(
                    5, new Checkpoints(wa).available().getFirst().checkpoint().lastSeq(), "the newest comes first");
            Collector.Report next = collector.run(false);
            assertEquals(0, next.candidates(), "every retained checkpoint remains a root: " + next);
            assertEquals(next.objectsOnStore() - next.reachable(), next.candidates());
            Identifier repo = wa.config().repoId();
            assertTrue(repo != null);
        }
    }
}
