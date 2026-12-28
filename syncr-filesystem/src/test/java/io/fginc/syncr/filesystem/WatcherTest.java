package io.fginc.syncr.filesystem;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Events are hints that mark paths; new directories are repaired by subtree; failures are visible, not silent. */
class WatcherTest {

    private static final long DEADLINE_MS = 30_000;

    @TempDir
    Path root;

    /** Drains until a batch satisfies the check or the deadline passes. */
    private static DirtyPaths.Batch await(DirtyPaths dirty, java.util.function.Predicate<DirtyPaths.Batch> ok)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + DEADLINE_MS;
        Set<String> paths = new java.util.HashSet<>();
        Set<String> subtrees = new java.util.HashSet<>();
        boolean everything = false;
        while (System.currentTimeMillis() < deadline) {
            dirty.awaitSignal(200);
            DirtyPaths.Batch batch = dirty.drain(0, 0, System.currentTimeMillis());
            paths.addAll(batch.paths());
            subtrees.addAll(batch.subtrees());
            everything |= batch.everything();
            DirtyPaths.Batch merged = new DirtyPaths.Batch(paths, subtrees, everything);
            if (ok.test(merged)) {
                return merged;
            }
        }
        throw new AssertionError("no matching signal within " + DEADLINE_MS + " ms; got " + paths + " " + subtrees);
    }

    @Test
    void aChangedFileIsMarkedAndTheStateDirectoryIsNot() throws Exception {
        Files.createDirectories(root.resolve(IgnoreRules.STATE_DIRECTORY));
        DirtyPaths dirty = new DirtyPaths();
        try (Watcher watcher = Watcher.start(root, IgnoreRules.parse("*.log\n"), dirty)) {
            assertEquals(Watcher.Mode.WATCHING, watcher.status().mode());
            assertEquals(1, watcher.status().directories(), "the root only; .syncr is never registered");
            Files.writeString(root.resolve("hello.txt"), "hi", StandardCharsets.UTF_8);
            Files.writeString(root.resolve(".syncr/db.mv.db"), "x", StandardCharsets.UTF_8);
            Files.writeString(root.resolve("noise.log"), "x", StandardCharsets.UTF_8);
            DirtyPaths.Batch batch = await(dirty, b -> b.paths().contains("hello.txt"));
            assertTrue(
                    batch.paths().stream().noneMatch(p -> p.startsWith(".syncr")),
                    batch.paths().toString());
            assertTrue(!batch.paths().contains("noise.log"), "ignored paths are not signalled: " + batch.paths());
        }
    }

    @Test
    void aNewDirectoryIsRegisteredAndItsSubtreeRepaired() throws Exception {
        DirtyPaths dirty = new DirtyPaths();
        try (Watcher watcher = Watcher.start(root, IgnoreRules.none(), dirty)) {
            Path deep = Files.createDirectories(root.resolve("docs/deep"));
            Files.writeString(deep.resolve("inner.txt"), "made before registration", StandardCharsets.UTF_8);
            await(dirty, b -> b.subtrees().contains("docs") || b.subtrees().contains("docs/deep"));
            long deadline = System.currentTimeMillis() + DEADLINE_MS;
            while (watcher.status().directories() < 3 && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertEquals(3, watcher.status().directories(), "root, docs, docs/deep");
            Files.writeString(deep.resolve("later.txt"), "after registration", StandardCharsets.UTF_8);
            await(dirty, b -> b.paths().contains("docs/deep/later.txt"));
        }
    }

    @Test
    void aChildCreatedJustBeforeRegistrationIsIncludedInTheFirstScan() throws Exception {
        Path docs = Files.createDirectory(root.resolve("docs"));
        Files.writeString(docs.resolve("existing.txt"), "already listed");
        DirtyPaths dirty = new DirtyPaths();
        Watcher.Registrar duringSetup = (dir, service) -> {
            if (dir.equals(docs)) Files.createDirectory(dir.resolve("deep"));
            return Watcher.Registrar.DEFAULT.register(dir, service);
        };
        try (Watcher watcher = Watcher.start(root, IgnoreRules.none(), dirty, duringSetup)) {
            assertEquals(Watcher.Mode.WATCHING, watcher.status().mode());
            assertEquals(3, watcher.status().directories());
            Files.writeString(docs.resolve("deep/later.txt"), "after registration");
            await(dirty, b -> b.paths().contains("docs/deep/later.txt"));
        }
    }

    @Test
    void anOverflowMarksEverythingAndCountsAsVisibleStatus() throws IOException {
        DirtyPaths dirty = new DirtyPaths();
        try (Watcher watcher = Watcher.start(root, IgnoreRules.none(), dirty)) {
            WatchEvent<Object> overflow = new WatchEvent<>() {
                @Override
                public Kind<Object> kind() {
                    return StandardWatchEventKinds.OVERFLOW;
                }

                @Override
                public int count() {
                    return 1;
                }

                @Override
                public Object context() {
                    return null;
                }
            };
            watcher.handle(root, List.of(overflow));
            assertTrue(dirty.drain(0, 0, System.currentTimeMillis()).everything());
            assertEquals(1, watcher.status().overflows());
        }
    }

    @Test
    void aRegistrationFailureDegradesToScanOnlyWithAReason() throws IOException {
        Files.createDirectories(root.resolve("a/b"));
        DirtyPaths dirty = new DirtyPaths();
        int[] registered = {0};
        Watcher.Registrar limited = (dir, service) -> {
            if (++registered[0] > 2) {
                throw new IOException("User limit of inotify watches reached");
            }
            return Watcher.Registrar.DEFAULT.register(dir, service);
        };
        try (Watcher watcher = Watcher.start(root, IgnoreRules.none(), dirty, limited)) {
            Watcher.Status status = watcher.status();
            assertEquals(Watcher.Mode.SCAN_ONLY, status.mode());
            assertEquals(0, status.directories(), "nothing is half-watched");
            assertTrue(
                    status.problem().orElseThrow().contains("inotify"),
                    status.problem().toString());
        }
    }
}
