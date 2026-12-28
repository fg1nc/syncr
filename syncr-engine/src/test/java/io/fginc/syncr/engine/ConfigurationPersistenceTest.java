package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.fginc.syncr.crypto.Identifier;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigurationPersistenceTest {
    @TempDir
    Path dir;

    private Config config(String remote) {
        return new Config(
                Identifier.parse("aaaaaaaaaaaaaaaaaaaaaaaaaa"), Corpus.SIZE, "filesystem", Map.of("root", remote));
    }

    @Test
    void interruptionsLeaveTheCompleteOldOrNewConfiguration() throws IOException {
        Config previous = config("old");
        Config replacement = config("new β");
        Path file = Config.file(dir);
        for (PrivateFiles.Boundary stop : PrivateFiles.Boundary.values()) {
            previous.save(dir);
            assertThrows(
                    IOException.class,
                    () -> PrivateFiles.publish(file, replacement::writeKit, boundary -> {
                        if (boundary != stop) return;
                        if (stop == PrivateFiles.Boundary.BEFORE_REPLACE)
                            throw new AccessDeniedException("replace refused");
                        throw new IOException("interrupted at " + boundary);
                    }));
            Config expected = switch (stop) {
                case REPLACED, DIRECTORY_FLUSHED -> replacement;
                default -> previous;
            };
            assertEquals(expected, Config.loadReadOnly(dir), stop.name());
        }
    }

    @Test
    void aPartialWriteAndAnOrphanedStageCannotBecomeTheRegistry() throws IOException {
        Roots roots = Roots.load(dir);
        roots.put(entry("first"));
        roots.save();
        Path orphan = Files.writeString(dir.resolve(".syncr-secret-orphan.tmp"), "root.0.path=incomplete");
        assertThrows(
                IOException.class,
                () -> PrivateFiles.publish(roots.file(), stream -> {
                    stream.write('x');
                    throw new IOException("disk full");
                }));
        Roots reopened = Roots.load(dir);
        assertEquals(roots.entries(), reopened.entries());
        reopened.put(entry("second"));
        reopened.save();
        assertEquals(reopened.entries(), Roots.load(dir).entries());
        assertTrue(Files.exists(orphan), "another process may own this stage");
    }

    private Roots.Entry entry(String name) {
        return new Roots.Entry(dir.resolve(name), Optional.empty(), Optional.empty());
    }

    @Test
    void independentSavesMergeWithConcurrentRemovalAndDoNotResurrectOldRoots() throws Exception {
        Roots original = Roots.load(dir);
        original.put(entry("removed"));
        original.save();
        int writers = 8;
        CountDownLatch start = new CountDownLatch(1);
        var copies = new ArrayList<Roots>();
        for (int i = 0; i < writers; i++) {
            Roots copy = Roots.load(dir);
            copy.put(entry("folder-" + i));
            copies.add(copy);
        }
        assertTrue(original.remove(dir.resolve("removed")));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<Future<Void>>();
            for (Roots copy : copies) {
                results.add(pool.submit(() -> {
                    start.await();
                    copy.save();
                    return null;
                }));
            }
            start.countDown();
            original.save();
            for (var result : results) result.get();
        }
        Roots current = Roots.load(dir);
        assertFalse(current.find(dir.resolve("removed")).isPresent());
        assertEquals(writers, current.entries().size());
        for (int i = 0; i < writers; i++) assertTrue(current.entries().contains(entry("folder-" + i)));
    }

    @Test
    void staleDaemonAndBackendChangesAreRejected() throws IOException {
        DaemonConfig stale = DaemonConfig.load(dir);
        DaemonConfig.load(dir).uiPort(9999).save();
        assertThrows(IOException.class, () -> stale.ui(false).save());
        assertEquals(9999, DaemonConfig.load(dir).uiPort());
        assertTrue(DaemonConfig.load(dir).ui());

        Config first = config("first");
        first.save(dir);
        config("second").saveReplacing(dir, first);
        assertThrows(EngineException.class, () -> config("third").saveReplacing(dir, first));
        assertEquals(config("second"), Config.loadReadOnly(dir));
    }

    @Test
    void filesStayPrivateAndSymlinksAreRefused() throws IOException {
        assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Roots roots = Roots.load(dir);
        roots.save();
        DaemonConfig daemon = DaemonConfig.load(dir);
        daemon.save();
        config("store").save(dir);
        for (Path file : new Path[] {roots.file(), daemon.file(), Config.file(dir)}) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file));
        }
        Path external = Files.writeString(dir.resolve("elsewhere"), "formatVersion=1\n");
        Files.delete(roots.file());
        Files.createSymbolicLink(roots.file(), external);
        assertThrows(IOException.class, roots::save);
        assertEquals("formatVersion=1\n", Files.readString(external));
        assertTrue(Files.isSymbolicLink(roots.file()));
    }
}
