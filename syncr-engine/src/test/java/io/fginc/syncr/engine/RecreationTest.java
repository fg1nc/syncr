package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * SYN-035: a repository re-created into a fresh namespace carries every
 * retained version, conflict and tombstone; every member is fenced, switches
 * under a fresh actor without losing local files, and the old namespace remains
 * protected even when every known member switched. The export changes wire size and keys.
 */
class RecreationTest {

    private static final String NEW_PASSPHRASE = "a new passphrase";

    @TempDir
    Path dir;

    private long clock = System.currentTimeMillis() + 60_000;

    private void write(Path root, String name, String text) throws IOException {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(clock += 2_000));
    }

    private Path store() {
        return dir.resolve("store");
    }

    private Workspace init(Path root) {
        return Workspace.init(
                root,
                "filesystem",
                Map.of("root", store().toString()),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover());
    }

    private Workspace connect(Path root, Identifier repoId) {
        return Workspace.connect(
                root,
                "filesystem",
                Map.of("root", store().toString()),
                repoId,
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover());
    }

    private static Workspace open(Path root, String passphrase) {
        return Workspace.open(root, passphrase.toCharArray(), Providers.discover());
    }

    private static Set<String> heads(Workspace ws, String path) {
        return new Indexer(ws).snapshot().headsByPath().getOrDefault(new RepositoryPath(path), Set.of());
    }

    private static int versions(Workspace ws, String path) {
        return new History(ws).list(new RepositoryPath(path)).size();
    }

    @Test
    void historyConflictsAndTombstonesSurviveAndEveryMemberSwitches() throws IOException {
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Identifier oldRepo;
        try (Workspace wa = init(a)) {
            oldRepo = wa.config().repoId();
            write(a, "notes.txt", "v1");
            write(a, "docs/guide.md", "guide");
            write(a, "gone.txt", "soon deleted");
            write(a, "big.bin", "x".repeat(Corpus.SIZE.payloadCapacity() * 2 + 100));
            new Publisher(wa).publish();
            write(a, "notes.txt", "v2");
            Files.delete(a.resolve("gone.txt"));
            new Publisher(wa).publish();
            try (Workspace wb = connect(b, oldRepo)) {
                new Indexer(wb).poll();
                new Applier(wb).apply();
                // A conflict: both edit notes.txt from v2.
                write(a, "notes.txt", "v3 by a");
                new Publisher(wa).publish();
                write(b, "notes.txt", "v3 by b");
                new Publisher(wb).publish();
                new Indexer(wa).poll();
                new Applier(wa).apply();
                assertEquals(2, heads(wa, "notes.txt").size(), "a real conflict before the re-creation");
            }
        }
        int notesVersionsBefore;
        Recreation.Result result;
        try (Workspace wa = open(a, Corpus.PASSPHRASE)) {
            notesVersionsBefore = versions(wa, "notes.txt");
            assertEquals(4, notesVersionsBefore);
            Recreation.Plan plan = new Recreation(wa).plan(false);
            assertEquals(5, plan.paths(), "notes, docs, guide, gone, big: " + plan);
            assertEquals(1, plan.conflicts());
            assertEquals(0, plan.skipped());
            WireSize bigger = new WireSize(WireSize.MIN * 2);
            result = new Recreation(wa)
                    .recreate(
                            dir.resolve("config"),
                            NEW_PASSPHRASE.toCharArray(),
                            bigger,
                            false,
                            Providers.discover(),
                            Credentials.none());
            assertEquals(bigger, result.target().size(), "migrated to a new wire size");
            assertFalse(result.target().repoId().equals(oldRepo));
            assertEquals(plan.versions(), result.versions(), result.notes().toString());
            assertTrue(wa.fenced().isPresent(), "the re-creating workspace stops publishing into the old one");
            assertEquals("FENCED", new Publisher(wa).publish().state());
            assertThrows(
                    EngineException.class,
                    () -> new Recreation(wa)
                            .recreate(
                                    dir.resolve("config"),
                                    NEW_PASSPHRASE.toCharArray(),
                                    bigger,
                                    false,
                                    Providers.discover(),
                                    Credentials.none()));
        }
        // B, still on the old repository, learns on its next poll and cannot publish there any more.
        try (Workspace wb = open(b, Corpus.PASSPHRASE)) {
            Indexer.PollReport poll = new Indexer(wb).poll();
            assertTrue(
                    poll.notes().getFirst().contains("re-created"), poll.notes().toString());
            write(b, "late.txt", "written on b before switching");
            assertEquals("FENCED", new Publisher(wb).publish().state());
        }
        // A switches: its files are adopted as they are, history and the conflict came along.
        Recreation.Switched sa = Recreation.switchFolder(
                dir.resolve("config"),
                a,
                Corpus.PASSPHRASE.toCharArray(),
                NEW_PASSPHRASE.toCharArray(),
                Providers.discover(),
                Credentials.none());
        assertEquals(result.target().repoId(), sa.target().repoId());
        assertTrue(sa.rebuilt().adopted() >= 3, "local files already hold the exported heads: " + sa.rebuilt());
        assertTrue(
                sa.rebuilt().installed() <= 1,
                "at most the other side of the conflict is laid out at the path: " + sa.rebuilt());
        try (Workspace wa = open(a, NEW_PASSPHRASE)) {
            assertEquals(result.target().repoId(), wa.config().repoId());
            assertEquals(1, wa.epoch());
            assertEquals(notesVersionsBefore, versions(wa, "notes.txt"), "history came along");
            assertEquals(2, heads(wa, "notes.txt").size(), "the conflict is retained");
            assertEquals(2, versions(wa, "gone.txt"), "the tombstone came along");
            assertTrue(new Indexer(wa).snapshot().presented().get(new RepositoryPath("gone.txt")) == null
                    || new Indexer(wa)
                                    .snapshot()
                                    .presented()
                                    .get(new RepositoryPath("gone.txt"))
                                    .kind()
                            == io.fginc.syncr.model.Kind.TOMBSTONE);
            assertEquals("guide", Files.readString(a.resolve("docs/guide.md")));
            assertTrue(new Verifier(wa).verify().ok(), "the new repository verifies");
            assertTrue(Recreation.previous(a).isPresent(), "the old configuration is kept for --finish");
            // Not everyone switched: the old namespace stays.
            Recreation.Finished early = finish(a, false);
            assertEquals(1, early.outstanding().size(), "B: " + early);
            assertFalse(early.done());
        }
        // The old passphrase opens nothing in the new repository.
        assertThrows(
                EngineException.class,
                () -> Workspace.probe(
                        result.target(), Corpus.PASSPHRASE.toCharArray(), Providers.discover(), Credentials.none()));
        // B switches: its unpublished file survives and reaches A.
        Recreation.Switched sb = Recreation.switchFolder(
                dir.resolve("config"),
                b,
                Corpus.PASSPHRASE.toCharArray(),
                NEW_PASSPHRASE.toCharArray(),
                Providers.discover(),
                Credentials.none());
        assertTrue(sb.published().published(), "late.txt is published into the new repository: " + sb.published());
        assertEquals("written on b before switching", Files.readString(b.resolve("late.txt")));
        try (Workspace wa = open(a, NEW_PASSPHRASE)) {
            new Indexer(wa).poll();
            new Applier(wa).apply();
            assertEquals("written on b before switching", Files.readString(a.resolve("late.txt")));
            assertEquals("x".repeat(Corpus.SIZE.payloadCapacity() * 2 + 100), Files.readString(a.resolve("big.bin")));
        }
        Recreation.Finished report = finish(a, false);
        assertTrue(report.outstanding().isEmpty(), report.toString());
        assertThrows(EngineException.class, () -> finish(a, true));
        Path oldNamespace = store().resolve(oldRepo.encoded());
        assertTrue(Files.isRegularFile(oldNamespace.resolve("meta/bootstrap")), "old recovery material stays");
        assertTrue(
                Files.exists(store().resolve(result.target().repoId().encoded()).resolve("meta")));
    }

    /** What 'syncr repo recreate --finish' does: a scratch join of the old repository from the kept configuration. */
    private Recreation.Finished finish(Path root, boolean delete) throws IOException {
        Config previous = Recreation.previous(root).orElseThrow();
        Path scratch = Config.stateDirectory(root).resolve("finish-test-" + System.nanoTime());
        try (Workspace old = Workspace.rejoin(
                scratch, previous, Corpus.PASSPHRASE.toCharArray(), Providers.discover(), Credentials.none())) {
            return new Recreation(old).finish(delete);
        }
    }

    @Test
    void headsOnlyDropsHistoryAndARetiredDeviceStaysOut() throws IOException {
        Path a = Files.createDirectories(dir.resolve("a"));
        Path c = Files.createDirectories(dir.resolve("c"));
        Identifier oldRepo;
        Identifier actorC;
        try (Workspace wa = init(a)) {
            oldRepo = wa.config().repoId();
            write(a, "notes.txt", "v1");
            new Publisher(wa).publish();
            write(a, "notes.txt", "v2");
            new Publisher(wa).publish();
            try (Workspace wc = connect(c, oldRepo)) {
                actorC = wc.actor();
                write(c, "c.txt", "from c");
                new Publisher(wc).publish();
            }
            new Indexer(wa).poll();
            new Applier(wa).apply();
            new Members(wa).retire(List.of(actorC), "rotated".toCharArray());
        }
        Recreation.Result result;
        try (Workspace wa = open(a, "rotated")) {
            assertEquals(2, versions(wa, "notes.txt"));
            result = new Recreation(wa)
                    .recreate(
                            dir.resolve("config"),
                            NEW_PASSPHRASE.toCharArray(),
                            Corpus.SIZE,
                            true,
                            Providers.discover(),
                            Credentials.none());
            assertEquals(2, result.versions(), "notes.txt and c.txt heads only: " + result);
        }
        Recreation.switchFolder(
                dir.resolve("config"),
                a,
                "rotated".toCharArray(),
                NEW_PASSPHRASE.toCharArray(),
                Providers.discover(),
                Credentials.none());
        try (Workspace wa = open(a, NEW_PASSPHRASE)) {
            assertEquals(1, versions(wa, "notes.txt"), "history dropped");
            assertEquals("v2", Files.readString(a.resolve("notes.txt")));
            assertEquals("from c", Files.readString(a.resolve("c.txt")), "the retired device's accepted work stays");
            assertTrue(wa.membership().isEmpty(), "a fresh repository: epoch 1, nobody retired");
        }
        // The retired device holds an old passphrase: neither the old repository nor the new one opens for it.
        assertThrows(EngineException.class, () -> open(c, Corpus.PASSPHRASE));
        assertThrows(
                EngineException.class,
                () -> Workspace.probe(
                        result.target(), Corpus.PASSPHRASE.toCharArray(), Providers.discover(), Credentials.none()));
        // Every known member switched, but incomplete enrollment knowledge still blocks deletion.
        Config previous = Recreation.previous(a).orElseThrow();
        Path scratch = Config.stateDirectory(a).resolve("finish-test");
        try (Workspace old = Workspace.rejoin(
                scratch, previous, "rotated".toCharArray(), Providers.discover(), Credentials.none())) {
            Recreation.Finished f = new Recreation(old).finish(false);
            assertTrue(f.outstanding().isEmpty(), f.toString());
            assertFalse(f.members().contains(actorC));
            assertThrows(EngineException.class, () -> new Recreation(old).finish(true));
            assertEquals(
                    Corpus.SIZE.b(),
                    old.provider().getBytes(Workspace.bootstrapKey(old.epoch()), Corpus.SIZE.b()).length,
                    "current old-repository bootstrap stays");
        }
    }

    @Test
    void damagedDestinationCannotReplaceSource(@TempDir Path temp) throws Exception {
        Path root = Files.createDirectory(temp.resolve("live"));
        Config source;
        try (Workspace ws = init(root)) {
            write(root, "kept.txt", "unchanged");
            assertTrue(new Publisher(ws).publish().published());
            source = ws.config();
            var text = new java.io.StringWriter();
            assertTrue(FolderAction.GC.run(ws, new java.io.PrintWriter(text, true)));
            assertTrue(text.toString().contains("Estimated potential savings"));
            assertTrue(text.toString().contains("report only"));
            var result = new Recreation(ws)
                    .recreate(
                            dir.resolve("config"),
                            NEW_PASSPHRASE.toCharArray(),
                            Corpus.SIZE,
                            false,
                            Providers.discover(),
                            Credentials.none());
            assertFalse(source.repoId().equals(result.target().repoId()));
            assertTrue(result.notes().stream().anyMatch(n -> n.startsWith("Verified ")));
        }
        try (var target = open(Config.stateDirectory(root).resolve(Recreation.STAGING), NEW_PASSPHRASE)) {
            new Indexer(target).poll();
            var file = new Indexer(target)
                    .snapshot()
                    .manifests()
                    .values()
                    .iterator()
                    .next();
            var ref = file.entries().getFirst().object();
            target.provider()
                    .delete(new io.fginc.syncr.storage.spi.ObjectKey(
                            ref.namespace(), ref.name().encoded()));
        }
        assertThrows(
                RuntimeException.class,
                () -> Recreation.switchFolder(
                        dir.resolve("config"),
                        root,
                        Corpus.PASSPHRASE.toCharArray(),
                        NEW_PASSPHRASE.toCharArray(),
                        Providers.discover(),
                        Credentials.none()));
        assertEquals(source, Config.load(root));
        assertEquals("unchanged", Files.readString(root.resolve("kept.txt")));
        try (var old = open(root, Corpus.PASSPHRASE)) {
            var file =
                    new Indexer(old).snapshot().manifests().values().iterator().next();
            var output = new java.io.ByteArrayOutputStream();
            old.reader().restore(old.fetcher(), file, output);
            assertEquals("unchanged", output.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void cancellingBeforeExportLeavesTheOriginalActive() throws IOException {
        Path root = Files.createDirectory(dir.resolve("untouched"));
        try (var ws = init(root)) {
            write(root, "kept.txt", "unchanged");
            assertTrue(new Publisher(ws).publish().published());
            var move = new Recreation(ws);
            Thread.currentThread().interrupt();
            try {
                assertThrows(
                        java.io.InterruptedIOException.class,
                        () -> move.recreate(
                                dir.resolve("config"),
                                NEW_PASSPHRASE.toCharArray(),
                                Corpus.SIZE,
                                false,
                                Providers.discover(),
                                Credentials.none()));
            } finally {
                Thread.interrupted();
            }
            assertTrue(move.pointer().isEmpty());
            assertTrue(ws.fenced().isEmpty());
            assertFalse(Files.exists(Config.stateDirectory(root).resolve(Recreation.STAGING)));
            assertEquals("unchanged", Files.readString(root.resolve("kept.txt")));
        }
    }
}
