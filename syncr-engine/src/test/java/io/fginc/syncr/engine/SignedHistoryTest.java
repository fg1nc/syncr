package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.format.Commit;
import io.fginc.syncr.format.ObjectSealer;
import io.fginc.syncr.format.SealedObject;
import io.fginc.syncr.format.SignedRecord;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What a device does with history it must not believe (a commit another member
 * wrote in someone's name) and with history it cannot read yet (a commit from
 * a newer version of syncr): the first is refused for good, the second waits.
 */
class SignedHistoryTest {

    @TempDir
    Path dir;

    private Workspace init(String name) throws IOException {
        return Corpus.init(Files.createDirectories(dir.resolve(name)), dir.resolve("store"));
    }

    private Workspace connect(String name, Identifier repoId) throws IOException {
        return Workspace.connect(
                Files.createDirectories(dir.resolve(name)),
                "filesystem",
                Map.of("root", dir.resolve("store").toString()),
                repoId,
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover());
    }

    private static void write(Workspace ws, String name, String text) throws IOException {
        Files.writeString(ws.root().resolve(name), text);
    }

    private static ObjectKey commitKey(Identifier actor, long seq) {
        return new ObjectKey(ObjectSealer.commitNamespace(actor, seq), ObjectSealer.commitName(seq));
    }

    private static byte[] stored(Workspace ws, ObjectKey key) {
        return ws.provider().getBytes(key, Corpus.SIZE.b());
    }

    private static void replace(Workspace ws, ObjectKey key, byte[] bytes) {
        ws.provider().delete(key);
        ws.provider().put(key, bytes);
    }

    /** The stored commit as a later version would have written it, with a feature this one does not have. */
    private static byte[] withUnknownFeature(Workspace author, ObjectKey key, byte[] wire) {
        byte[] payload = author.sealer().open(ObjectKind.COMMIT, key.namespace(), key.name(), wire);
        byte[] record = SignedRecord.open(ObjectKind.COMMIT, payload).record();
        ByteBuffer.wrap(record).putInt(18, 2);
        return author.sealer()
                .sealAt(
                        ObjectKind.COMMIT,
                        key.namespace(),
                        key.name(),
                        SignedRecord.sign(author.state().actorKey(), ObjectKind.COMMIT, record))
                .bytes();
    }

    @Test
    void aMemberCannotPublishInTheNameOfAnother() throws IOException {
        try (Workspace victim = init("victim");
                Workspace intruder = connect("intruder", victim.config().repoId());
                Workspace reader = connect("reader", victim.config().repoId())) {
            SealedObject page =
                    intruder.sealer().forAuthor(victim.actor()).seal(ObjectKind.CHANGESET, new byte[] {1, 0, 0, 0, 0});
            Commit commit = new Commit(
                    victim.config().repoId(),
                    1,
                    victim.actor(),
                    1,
                    Optional.empty(),
                    page.ref(),
                    List.of(page.ref()),
                    0);
            SealedObject forged = intruder.sealer()
                    .sealAt(
                            ObjectKind.COMMIT,
                            commit.namespace(),
                            commit.name(),
                            SignedRecord.sign(intruder.state().actorKey(), ObjectKind.COMMIT, commit.encode()));
            for (SealedObject object : List.of(page, forged)) {
                intruder.provider().put(new ObjectKey(object.namespace(), object.name()), object.bytes());
            }
            Indexer.PollReport report = new Indexer(reader).poll();
            assertEquals(0, report.indexed());
            assertEquals(1, report.invalid());
            assertTrue(
                    report.notes().stream().anyMatch(n -> n.contains("was signed by " + intruder.actor())),
                    report.notes().toString());

            write(intruder, "own.txt", "in its own name");
            assertTrue(new Publisher(intruder).publish().published());
            assertEquals(1, new Indexer(reader).poll().indexed(), "the same member is believed as itself");
        }
    }

    @Test
    void aCommitWithAnUnknownFeatureStopsPublicationUntilItCanBeRead() throws IOException {
        waitsForAnUpdate(true);
    }

    @Test
    void aCommitInALaterFormatStopsPublicationUntilItCanBeRead() throws IOException {
        waitsForAnUpdate(false);
    }

    private void waitsForAnUpdate(boolean feature) throws IOException {
        Identifier repoId;
        ObjectKey key;
        byte[] readable;
        try (Workspace updated = init("updated");
                Workspace other = connect("other", updated.config().repoId());
                Workspace old = connect("old", updated.config().repoId())) {
            repoId = updated.config().repoId();
            write(updated, "first.txt", "first");
            assertTrue(new Publisher(updated).publish().published());
            key = commitKey(updated.actor(), 1);
            readable = stored(updated, key);
            byte[] later = readable.clone();
            if (feature) {
                later = withUnknownFeature(updated, key, readable);
            } else {
                ByteBuffer.wrap(later).putShort(8, (short) 3);
            }
            replace(updated, key, later);
            write(other, "other.txt", "from a device that was not updated");
            assertTrue(new Publisher(other).publish().published());

            Indexer.PollReport report = new Indexer(old).poll();
            assertEquals(1, report.pending(), report.notes().toString());
            assertEquals(0, report.invalid(), "it is not damage, so it must stay eligible");
            assertEquals(1, report.indexed(), "the other device's history is still received");
            assertTrue(report.gaps().describe().stream().anyMatch(l -> l.contains("update syncr")));
            new Applier(old).apply();
            assertTrue(Files.exists(old.root().resolve("other.txt")));

            write(old, "mine.txt", "kept here meanwhile");
            Publisher.Outcome stopped = new Publisher(old).publish();
            assertEquals("FENCED", stopped.state());
            assertTrue(stopped.notes().toString().contains("update syncr"), stopped.toString());
            assertThrows(EngineException.class, () -> new Checkpoints(old).write());
            assertThrows(EngineException.class, () -> new Maintenance(old).propose());
        }
        try (Workspace old =
                Workspace.open(dir.resolve("old"), Corpus.PASSPHRASE.toCharArray(), Providers.discover())) {
            assertEquals("FENCED", new Publisher(old).publish().state(), "a restart does not reopen publication");
        }
        assertTrue(problemOfAHostedFolder().contains("update syncr"), "the page and the event log say why");
        try (Workspace old =
                Workspace.open(dir.resolve("old"), Corpus.PASSPHRASE.toCharArray(), Providers.discover())) {
            replace(old, key, readable); // what this device sees once it runs a version that reads the commit
            Indexer.PollReport report = new Indexer(old).poll();
            assertEquals(1, report.indexed(), report.notes().toString());
            assertTrue(report.gaps().none());
            assertTrue(new Publisher(old).publish().published());
        }
        try (Workspace fresh = connect("fresh", repoId)) {
            assertEquals(3, new Indexer(fresh).poll().indexed(), "nothing was lost on the way");
        }
    }

    private String problemOfAHostedFolder() throws IOException {
        CompletableFuture<String> problem = new CompletableFuture<>();
        RootSession.Listener listener = new RootSession.Listener() {
            @Override
            public void happened(Workspace ws, EventLog.Type type, String path, String detail) {
                if (type == EventLog.Type.PROBLEM) problem.complete(detail);
            }
        };
        Workspace ws = Workspace.open(dir.resolve("old"), Corpus.PASSPHRASE.toCharArray(), Providers.discover());
        try (RootSession _ =
                RootSession.start(ws, LocalSync.Settings.defaults(), RemoteSync.Settings.defaults(), listener)) {
            return problem.orTimeout(60, TimeUnit.SECONDS).join();
        }
    }

    @Test
    void aRepositoryInAnotherFormatSaysWhatToDoInsteadOfBlamingThePassphrase() throws IOException {
        Identifier repoId;
        try (Workspace ws = init("a")) {
            repoId = ws.config().repoId();
        }
        Path bootstrap;
        try (var files = Files.walk(dir.resolve("store"))) {
            bootstrap =
                    files.filter(f -> f.endsWith("meta/bootstrap")).findFirst().orElseThrow();
        }
        byte[] bytes = Files.readAllBytes(bootstrap);
        for (int major : new int[] {1, 3}) {
            ByteBuffer.wrap(bytes).putShort(9, (short) major);
            Files.delete(bootstrap);
            Files.write(bootstrap, bytes);
            EngineException joining = assertThrows(EngineException.class, () -> connect("b" + major, repoId));
            EngineException opening = assertThrows(
                    EngineException.class,
                    () -> Workspace.open(dir.resolve("a"), Corpus.PASSPHRASE.toCharArray(), Providers.discover()));
            for (EngineException e : List.of(joining, opening)) {
                assertFalse(e.getMessage().contains("wrong passphrase"), e.getMessage());
                assertTrue(
                        e.getMessage().contains(major == 1 ? "with a new repository" : "update syncr"), e.getMessage());
            }
        }
    }
}
