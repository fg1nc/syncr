package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.filesystem.IgnoreRules;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.state.h2.ApplyJournal;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Local writes that land after the last content check survive a remote replacement or deletion, byte for byte. */
class LateEditTest {
    private static final RepositoryPath NOTE = new RepositoryPath("docs/note.txt");
    private static final byte[] EDIT = {'l', 'o', 'c', 'a', 'l', 0, 1, (byte) 0xff, '\n'};
    private static final byte[] UNSEEN = {'v', '?'};
    private static final byte[] OTHER = "saved by another program".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path dir;

    private Path b;
    private Path file;
    private long tick = System.currentTimeMillis();

    private interface Action {
        void run() throws IOException;
    }

    private static Applier.Hooks at(String point, Action action) {
        return p -> {
            if (!p.equals(point)) return;
            try {
                action.run();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
    }

    private void write(Path target, String content) throws IOException {
        Files.createDirectories(target.getParent());
        Files.writeString(target, content);
        Files.setLastModifiedTime(target, FileTime.fromMillis(tick += 10_000));
    }

    private static void pull(Workspace ws) throws IOException {
        new Indexer(ws).poll();
        new Applier(ws).apply();
        new Publisher(ws).publish();
    }

    /** B holds {@code v1}; A's deletion or its {@code v3} is about to be indexed there. */
    private void prepare(boolean deletion, boolean preimageExists) throws IOException {
        Path a = Files.createDirectory(dir.resolve("a"));
        b = Files.createDirectory(dir.resolve("b"));
        Path store = Files.createDirectory(dir.resolve("store"));
        Path source = a.resolve(NOTE.value());
        file = b.resolve(NOTE.value());
        write(source, "v1");
        try (Workspace wa = Corpus.init(a, store)) {
            new Publisher(wa).publish();
            try (Workspace wb = Workspace.connect(
                    b,
                    "filesystem",
                    Map.of("root", store.toString()),
                    wa.config().repoId(),
                    Corpus.PASSPHRASE.toCharArray(),
                    Providers.discover())) {
                pull(wb);
                if (preimageExists) {
                    for (String next : List.of("version two", "v1")) {
                        write(source, next);
                        new Publisher(wa).publish();
                        pull(wb);
                    }
                }
            }
            assertEquals("v1", Files.readString(file));
            assertEquals(preimageExists, preimages().contains("v1"), "the preimage state under test");
            if (deletion) Files.delete(source);
            else write(source, "v3 from A");
            new Publisher(wa).publish();
        }
    }

    private List<String> preimages() throws IOException {
        Path area = Config.stateDirectory(b).resolve("preimages");
        List<String> kept = new ArrayList<>();
        if (!Files.exists(area)) return kept;
        try (Stream<Path> files = Files.list(area)) {
            for (Path p : files.toList()) kept.add(new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1));
        }
        return kept;
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.ISO_8859_1);
    }

    private Applier.Report apply(Workspace ws, Applier.Hooks hooks) throws IOException {
        new Indexer(ws).poll();
        return new Applier(ws, hooks).apply();
    }

    private void assertSettled(Workspace ws) throws IOException {
        assertTrue(ws.state().reader().unfinishedApplies().isEmpty());
        Path area = Config.stateDirectory(b).resolve("preimages");
        if (Files.exists(area)) {
            try (Stream<Path> kept = Files.list(area)) {
                assertTrue(kept.noneMatch(p -> p.toString().endsWith(".displaced")), "nothing waits aside");
            }
        }
        try (Stream<Path> stage = Files.list(Config.stateDirectory(b).resolve("stage"))) {
            assertEquals(0, stage.count());
        }
    }

    /** The edit is published beside the remote state, not on top of it. */
    private void assertPublishedAsSibling(Workspace ws, byte[] content) throws IOException {
        assertTrue(new Publisher(ws).publish().published());
        assertArrayEquals(content, Files.readAllBytes(file));
        assertEquals(2, new Indexer(ws).snapshot().headsByPath().get(NOTE).size());
    }

    static Stream<Arguments> lateWrites() {
        List<Arguments> all = new ArrayList<>();
        for (boolean deletion : new boolean[] {true, false}) {
            for (boolean preimage : new boolean[] {true, false}) {
                for (String point : List.of("before-replace", "before-displace")) {
                    for (boolean rename : new boolean[] {true, false}) {
                        all.add(Arguments.of(deletion, preimage, point, rename));
                    }
                }
            }
        }
        return all.stream();
    }

    @ParameterizedTest
    @MethodSource("lateWrites")
    void aLateWriteStaysAtThePath(boolean deletion, boolean preimageExists, String point, boolean savedByRename)
            throws IOException {
        prepare(deletion, preimageExists);
        try (Workspace ws = Corpus.open(b)) {
            Applier.Report report = apply(ws, at(point, () -> {
                if (savedByRename) {
                    Path temporary = Files.write(dir.resolve("editor"), EDIT);
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.write(file, EDIT);
                }
            }));
            assertEquals(1, report.localChanges(), report.toString());
            assertEquals(0, report.applied() + report.deleted());
            assertEquals(List.of(), report.changes());
            assertArrayEquals(EDIT, Files.readAllBytes(file));
            assertSettled(ws);
            assertPublishedAsSibling(ws, EDIT);
        }
    }

    @ParameterizedTest
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void anEditAndAFileThatTakesItsNameBothSurvive(boolean deletion, boolean preimageExists) throws IOException {
        prepare(deletion, preimageExists);
        try (Workspace ws = Corpus.open(b)) {
            Applier.Hooks edit = at("before-displace", () -> Files.write(file, EDIT));
            Applier.Hooks other = at("after-displace", () -> Files.write(file, OTHER, StandardOpenOption.CREATE_NEW));
            Applier.Report report = apply(ws, p -> {
                edit.at(p);
                other.at(p);
            });
            assertEquals(1, report.localChanges(), report.toString());
            assertArrayEquals(OTHER, Files.readAllBytes(file));
            assertTrue(preimages().contains(text(EDIT)), "the displaced edit is kept");
            assertTrue(report.notes().stream().anyMatch(n -> n.contains("preimages")), report.toString());
            assertSettled(ws);
            assertPublishedAsSibling(ws, OTHER);
        }
    }

    @ParameterizedTest
    @CsvSource({"true, after-displace", "true, after-settle", "false, after-displace", "false, before-install"})
    void aFileThatAppearsOnceTheOldOneIsAsideIsKept(boolean deletion, String point) throws IOException {
        prepare(deletion, false);
        try (Workspace ws = Corpus.open(b)) {
            Applier.Report report = apply(ws, at(point, () -> Files.write(file, OTHER, StandardOpenOption.CREATE_NEW)));
            assertEquals(1, report.localChanges(), report.toString());
            assertTrue(preimages().contains("v1"));
            assertSettled(ws);
            assertPublishedAsSibling(ws, OTHER);
        }
    }

    @Test
    void aFileCreatedJustBeforeAFirstInstallIsKept() throws IOException {
        prepare(false, false);
        Path fresh = Files.createDirectory(dir.resolve("c"));
        io.fginc.syncr.crypto.Identifier repo;
        try (Workspace ws = Corpus.open(b)) {
            repo = ws.config().repoId();
        }
        try (Workspace ws = Workspace.connect(
                fresh,
                "filesystem",
                Map.of("root", dir.resolve("store").toString()),
                repo,
                Corpus.PASSPHRASE.toCharArray(),
                Providers.discover())) {
            Path target = fresh.resolve(NOTE.value());
            Applier.Report report = apply(ws, at("before-displace", () -> Files.write(target, EDIT)));
            assertEquals(1, report.localChanges(), report.toString());
            assertArrayEquals(EDIT, Files.readAllBytes(target));
        }
    }

    @Test
    void anEditOfTheInstalledFileIsNotRecordedAsTheRemoteContent() throws IOException {
        prepare(false, false);
        try (Workspace ws = Corpus.open(b)) {
            // The same length as "v3 from A": only the modification time tells them apart.
            assertEquals(
                    1,
                    apply(ws, at("after-replace", () -> Files.writeString(file, "v3 from B")))
                            .applied());
            assertTrue(new Publisher(ws).publish().published());
            assertEquals("v3 from B", Files.readString(file));
        }
    }

    /** Same length as "v1", and the modification time is put back: only a hash tells them apart. */
    private static void editUnseen(Path target) throws IOException {
        FileTime modified = Files.getLastModifiedTime(target);
        Files.write(target, UNSEEN);
        Files.setLastModifiedTime(target, modified);
    }

    private Path aside(Workspace ws) {
        long id = ws.state().reader().unfinishedApplies().getFirst().id();
        return Config.stateDirectory(b).resolve("preimages/" + id + ".displaced");
    }

    @Test
    void theNewFileIsInPlaceBeforeTheDisplacedOneIsVerified() throws IOException {
        prepare(false, false);
        List<String> seen = new ArrayList<>();
        try (Workspace ws = Corpus.open(b)) {
            Applier.Report report = apply(ws, at("after-replace", () -> {
                seen.add(Files.readString(file));
                seen.add(Files.readString(aside(ws)));
                // Only a verification that is still to come can find this.
                editUnseen(aside(ws));
            }));
            assertEquals(List.of("v3 from A", "v1"), seen);
            assertEquals(1, report.applied(), report.toString());
            assertTrue(preimages().contains(text(UNSEEN)));
            assertTrue(report.notes().stream().anyMatch(n -> n.contains("not published")), report.toString());
            assertSettled(ws);
        }
    }

    private void assertRemoteStateWithUnseenEditKept(Workspace ws, Applier.Report report) throws IOException {
        assertEquals(1, report.applied(), report.toString());
        assertEquals("v3 from A", Files.readString(file));
        assertTrue(preimages().contains(text(UNSEEN)));
        assertTrue(report.notes().stream().anyMatch(n -> n.contains("not published")), report.toString());
        assertSettled(ws);
        Applier.Report next = new Applier(ws).apply();
        assertEquals(0, next.applied() + next.localChanges(), next.toString());
        assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
        assertEquals(1, new Indexer(ws).snapshot().headsByPath().get(NOTE).size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anEditWithTheSameSizeAndTimeIsKeptAsAPreimage(boolean preimageExists) throws IOException {
        prepare(false, preimageExists);
        try (Workspace ws = Corpus.open(b)) {
            assertRemoteStateWithUnseenEditKept(ws, apply(ws, at("before-displace", () -> editUnseen(file))));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aCrashBeforeTheDisplacedFileIsVerifiedKeepsAnUnseenEdit(boolean preimageExists) throws IOException {
        prepare(false, preimageExists);
        crashAt("after-replace", false);
        try (Workspace ws = Corpus.open(b)) {
            assertEquals("v3 from A", Files.readString(file));
            editUnseen(aside(ws));
            assertRemoteStateWithUnseenEditKept(ws, new Applier(ws).resume());
        }
    }

    @Test
    void anUnseenEditIsNeverDeleted() throws IOException {
        prepare(true, false);
        try (Workspace ws = Corpus.open(b)) {
            assertEquals(
                    1, apply(ws, at("before-displace", () -> editUnseen(file))).localChanges());
            assertArrayEquals(UNSEEN, Files.readAllBytes(file));
            assertSettled(ws);
        }
    }

    @Test
    void aDamagedPreimageDoesNotReplaceTheDisplacedBytes() throws IOException {
        prepare(true, true);
        Path area = Config.stateDirectory(b).resolve("preimages");
        try (Stream<Path> files = Files.list(area)) {
            for (Path p : files.toList()) {
                if (Files.readString(p).equals("v1")) Files.writeString(p, "written through an open handle");
            }
        }
        try (Workspace ws = Corpus.open(b)) {
            assertEquals(1, apply(ws, Applier.Hooks.NONE).deleted());
            assertTrue(preimages().containsAll(List.of("v1", "written through an open handle", "version two")));
        }
    }

    private void crashAt(String point, boolean edited) throws IOException {
        try (Workspace ws = Corpus.open(b)) {
            new Indexer(ws).poll();
            Applier applier = new Applier(ws, p -> {
                if (edited) at("before-displace", () -> Files.write(file, EDIT)).at(p);
                if (p.equals(point)) throw new PublisherRecoveryTest.Killed(p);
            });
            assertThrows(PublisherRecoveryTest.Killed.class, applier::apply);
            assertEquals(1, ws.state().reader().unfinishedApplies().size());
        }
    }

    static Stream<Arguments> crashes() {
        List<Arguments> all = new ArrayList<>();
        for (boolean preimage : new boolean[] {true, false}) {
            for (String point :
                    List.of("after-plan", "before-replace", "before-displace", "after-displace", "after-settle")) {
                all.add(Arguments.of(true, preimage, point));
            }
            for (String point : List.of(
                    "after-plan",
                    "after-stage",
                    "after-check",
                    "before-replace",
                    "before-displace",
                    "after-displace",
                    "before-install",
                    "after-replace",
                    "after-retain")) {
                all.add(Arguments.of(false, preimage, point));
            }
        }
        return all.stream();
    }

    /** The daemon scans the folder before it applies, so a displaced file must be back by then. */
    @ParameterizedTest
    @MethodSource("crashes")
    void aCrashWithoutLocalEditsEndsInTheRemoteState(boolean deletion, boolean preimageExists, String point)
            throws IOException {
        prepare(deletion, preimageExists);
        crashAt(point, false);
        try (Workspace ws = Corpus.open(b)) {
            boolean finished =
                    List.of("after-settle", "after-replace", "after-retain").contains(point);
            if (!finished) {
                assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
            }
            Applier applier = new Applier(ws);
            EventLog.Type type = deletion ? EventLog.Type.FILE_DELETED : EventLog.Type.FILE_CHANGED;
            assertEquals(
                    List.of(new EventLog.Change(type, NOTE.value())),
                    applier.apply().changes());
            assertEquals(List.of(), applier.apply().changes());
            if (deletion) assertFalse(Files.exists(file));
            else assertEquals("v3 from A", Files.readString(file));
            assertTrue(preimages().contains("v1"));
            assertSettled(ws);
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
            assertEquals(1, new Indexer(ws).snapshot().headsByPath().get(NOTE).size());
        }
    }

    @ParameterizedTest
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void aDisplacedFileComesBackAndStaysWhenItsPathIsExcludedSince(boolean deletion, boolean edited)
            throws IOException {
        prepare(deletion, false);
        crashAt("after-displace", edited);
        assertFalse(Files.exists(file));
        byte[] here = edited ? EDIT : "v1".getBytes(StandardCharsets.UTF_8);
        IgnoreRules.save(b, "note.txt");
        try (Workspace ws = Corpus.open(b)) {
            // The scan comes first in the daemon, and is enough to bring the file back.
            assertEquals("NOTHING_TO_PUBLISH", new Publisher(ws).publish().state());
            assertArrayEquals(here, Files.readAllBytes(file));
            for (int pass = 0; pass < 2; pass++) {
                Applier.Report report = new Applier(ws, point -> {
                            throw new AssertionError("an excluded path is worked on: " + point);
                        })
                        .apply();
                assertEquals(0, report.applied() + report.deleted(), report.toString());
                assertEquals(List.of(), report.changes());
                assertArrayEquals(here, Files.readAllBytes(file));
                assertSettled(ws);
            }
            IgnoreRules.save(b, "");
            if (edited) {
                assertPublishedAsSibling(ws, EDIT);
            } else {
                new Applier(ws).apply();
                assertEquals(!deletion, Files.exists(file));
                if (!deletion) assertEquals("v3 from A", Files.readString(file));
            }
        }
    }

    /** With no scan before it, the apply pass itself brings the file back. */
    @Test
    void anApplyPassBringsBackTheDisplacedFileOfAnExcludedPath() throws IOException {
        prepare(true, false);
        crashAt("after-displace", false);
        IgnoreRules.save(b, "docs/");
        try (Workspace ws = Corpus.open(b)) {
            assertEquals(0, new Applier(ws).apply().deleted());
            assertEquals("v1", Files.readString(file));
            assertSettled(ws);
        }
    }

    static Stream<Arguments> editedCrashes() {
        List<Arguments> all = new ArrayList<>();
        for (boolean deletion : new boolean[] {true, false}) {
            for (boolean preimage : new boolean[] {true, false}) {
                for (String point : List.of("before-displace", "after-displace", "after-settle")) {
                    all.add(Arguments.of(deletion, preimage, point, false));
                }
                all.add(Arguments.of(deletion, preimage, "after-displace", true));
            }
        }
        return all.stream();
    }

    @ParameterizedTest
    @MethodSource("editedCrashes")
    void aCrashWithALateEditKeepsIt(boolean deletion, boolean preimageExists, String point, boolean occupied)
            throws IOException {
        prepare(deletion, preimageExists);
        crashAt(point, true);
        assertEquals(!point.equals("after-displace"), Files.exists(file));
        if (occupied) Files.write(file, OTHER, StandardOpenOption.CREATE_NEW);
        try (Workspace ws = Corpus.open(b)) {
            Applier.Report report = new Applier(ws).resume();
            assertEquals(1, report.localChanges(), report.toString());
            assertArrayEquals(occupied ? OTHER : EDIT, Files.readAllBytes(file));
            assertEquals(occupied, preimages().contains(text(EDIT)));
            assertSettled(ws);
            assertPublishedAsSibling(ws, occupied ? OTHER : EDIT);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aCrashHalfwayThroughPuttingAnEditBackKeepsOneCopy(boolean deletion) throws IOException {
        prepare(deletion, false);
        crashAt("after-displace", true);
        try (Workspace ws = Corpus.open(b)) {
            long id = ws.state().reader().unfinishedApplies().getFirst().id();
            Files.createLink(file, Config.stateDirectory(b).resolve("preimages/" + id + ".displaced"));
            assertEquals(1, new Applier(ws).resume().localChanges());
            assertArrayEquals(EDIT, Files.readAllBytes(file));
            assertSettled(ws);
        }
    }

    @Test
    void anEditWhoseFolderBecameAFileIsKeptAsAPreimage() throws IOException {
        prepare(true, false);
        crashAt("after-displace", true);
        Files.delete(file.getParent());
        Files.write(file.getParent(), OTHER);
        try (Workspace ws = Corpus.open(b)) {
            Applier.Report report = new Applier(ws).resume();
            assertArrayEquals(OTHER, Files.readAllBytes(file.getParent()));
            assertTrue(preimages().contains(text(EDIT)));
            assertTrue(report.notes().stream().anyMatch(n -> n.contains("preimages")), report.toString());
        }
    }

    /** The preceding release copied the preimage first and left the destination in place. */
    @ParameterizedTest
    @CsvSource({"true, false", "true, true", "false, false", "false, true"})
    void aJournalFromThePrecedingReleaseRecovers(boolean deletion, boolean edited) throws IOException {
        prepare(deletion, false);
        crashAt("before-replace", false);
        Path area = Files.createDirectories(Config.stateDirectory(b).resolve("preimages"));
        Files.copy(file, area.resolve(Applier.digestOf(file)));
        if (edited) Files.write(file, EDIT);
        try (Workspace ws = Corpus.open(b)) {
            assertEquals(
                    ApplyJournal.State.REPLACING,
                    ws.state().reader().unfinishedApplies().getFirst().state());
            Applier.Report report = new Applier(ws).resume();
            assertEquals(edited ? 1 : 0, report.localChanges(), report.toString());
            assertEquals(!deletion && !edited ? 1 : 0, report.applied());
            assertEquals(deletion && !edited ? 1 : 0, report.deleted());
            if (edited) assertArrayEquals(EDIT, Files.readAllBytes(file));
            else assertEquals(!deletion, Files.exists(file));
            assertEquals(List.of("v1"), preimages());
        }
    }

    @Test
    void aFileAddedToADirectoryBeingRemovedKeepsTheDirectory() throws IOException {
        prepare(false, false);
        Path a = dir.resolve("a");
        Files.createDirectory(a.resolve("empty"));
        try (Workspace wa = Corpus.open(a);
                Workspace wb = Corpus.open(b)) {
            new Publisher(wa).publish();
            pull(wb);
            Files.delete(a.resolve("empty"));
            new Publisher(wa).publish();
        }
        Path added = b.resolve("empty/added.txt");
        try (Workspace ws = Corpus.open(b)) {
            Applier.Report report = apply(ws, at("before-displace", () -> Files.write(added, EDIT)));
            assertEquals(1, report.localChanges(), report.toString());
            assertArrayEquals(EDIT, Files.readAllBytes(added));
            assertSettled(ws);
            Files.delete(added);
            assertEquals(1, new Applier(ws).apply().deleted());
            assertFalse(Files.exists(b.resolve("empty")));
        }
    }

    @Test
    void movingToATakenNameLeavesBothFiles() throws IOException {
        Path source = Files.write(dir.resolve("source"), EDIT);
        Path target = Files.write(dir.resolve("target"), OTHER);
        assertThrows(FileAlreadyExistsException.class, () -> Displacement.moveNew(source, target));
        assertArrayEquals(EDIT, Files.readAllBytes(source));
        assertArrayEquals(OTHER, Files.readAllBytes(target));
        Files.delete(target);
        Displacement.moveNew(source, target);
        assertFalse(Files.exists(source));
        assertArrayEquals(EDIT, Files.readAllBytes(target));
    }
}
