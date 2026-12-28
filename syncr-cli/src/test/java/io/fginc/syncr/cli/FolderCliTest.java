package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.engine.*;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FolderCliTest {
    @Test
    void nearestRootAndFileArguments(@TempDir Path temp) throws Exception {
        Path root = temp.toRealPath();
        assertTrue(FolderContext.enclosing(root).isEmpty());
        Files.createDirectories(root.resolve(".syncr"));
        Files.createFile(root.resolve(".syncr/config.properties"));
        Path sub = Files.createDirectories(root.resolve("a/b"));
        assertEquals(root, FolderContext.enclosing(sub).orElseThrow());
        assertEquals("a/c", FolderContext.relative(root, sub, "../c"));
        assertThrows(EngineException.class, () -> FolderContext.relative(root, sub, "../../../c"));
        Files.createDirectory(sub.resolve(".syncr"));
        assertThrows(EngineException.class, () -> FolderContext.enclosing(sub));
        Files.createFile(sub.resolve(".syncr/config.properties"));
        assertEquals(sub, FolderContext.enclosing(sub).orElseThrow());
    }

    private static String run(String... args) {
        return run(Exit.OK, args);
    }

    private static String run(int expected, String... args) {
        var out = new StringWriter();
        var err = new StringWriter();
        int result = SyncrCli.commandLine()
                .setOut(new PrintWriter(out))
                .setErr(new PrintWriter(err))
                .execute(args);
        assertEquals(expected, result, err + " " + out);
        return out.toString();
    }

    /** Paused through the daemon, then used without one: only the command that keeps running is refused. */
    @Test
    void aPausedFolderSyncsOnceButIsNotWatched(@TempDir Path tmp) throws Exception {
        String old = System.getProperty("syncr.config");
        System.setProperty("syncr.config", tmp.resolve("cfg").toString());
        try {
            var root = Files.createDirectory(tmp.resolve("notes")).toRealPath();
            var pass = Files.writeString(tmp.resolve("pass"), "disposable test passphrase")
                    .toString();
            var store = tmp.resolve("store").toString();
            run("init", root.toString(), "--backend", "filesystem", "--location", store, "--passphrase-file", pass);
            Files.createFile(root.resolve(".syncr/paused"));
            Files.writeString(root.resolve("note.txt"), "made while paused");

            var err = new StringWriter();
            int watching = SyncrCli.commandLine()
                    .setOut(new PrintWriter(new StringWriter()))
                    .setErr(new PrintWriter(err))
                    .execute("sync", "--watch", "--folder", root.toString(), "--passphrase-file", pass);
            assertEquals(1, watching);
            assertTrue(err.toString().contains("is paused"), err.toString());
            assertTrue(err.toString().contains("syncr daemon resume --folder " + root), err.toString());

            assertTrue(run("sync", "--folder", root.toString(), "--passphrase-file", pass)
                    .contains("PUBLISHED: commit 1, 1 files"));
            assertTrue(Files.exists(root.resolve(".syncr/paused")), "an explicit sync ended the pause");
        } finally {
            if (old == null) System.clearProperty("syncr.config");
            else System.setProperty("syncr.config", old);
        }
    }

    @Test
    void oneShotSyncFailsForMissingObjectsAndRememberedInvalidCommits(@TempDir Path tmp) throws Exception {
        String old = System.setProperty("syncr.config", tmp.resolve("cfg").toString());
        try {
            var first = Files.createDirectory(tmp.resolve("first"));
            var second = Files.createDirectory(tmp.resolve("second"));
            var store = tmp.resolve("store");
            var pass = Files.writeString(tmp.resolve("pass"), "disposable test passphrase")
                    .toString();
            run(
                    "init",
                    first.toString(),
                    "--backend",
                    "filesystem",
                    "--location",
                    store.toString(),
                    "--passphrase-file",
                    pass);
            String id = Config.load(first).repoId().encoded();
            run(
                    "connect",
                    second.toString(),
                    "--backend",
                    "filesystem",
                    "--location",
                    store.toString(),
                    "--repository",
                    id,
                    "--passphrase-file",
                    pass);
            String[] send = {"sync", "--folder", first.toString(), "--passphrase-file", pass};
            String[] receive = {"sync", "--folder", second.toString(), "--passphrase-file", pass};
            Path note = second.resolve("note.txt");
            Files.writeString(first.resolve("note.txt"), "published");
            run(send);

            Path objects = store.resolve(id).resolve("objects");
            Path held = Files.move(objects, tmp.resolve("unavailable"));
            String pending = run(Exit.FAILURE, receive);
            assertTrue(pending.contains("1 pending"), pending);
            assertFalse(Files.exists(note));

            Files.move(held, objects);
            run(receive);
            assertEquals("published", Files.readString(note));
            assertTrue(run(receive).contains("NOTHING_TO_PUBLISH"));

            Files.writeString(first.resolve("note.txt"), "untrusted");
            run(send);
            try (var commits = Files.walk(store.resolve(id).resolve("commits"))) {
                Path latest = commits.filter(p -> p.endsWith("00000000000000000002"))
                        .findFirst()
                        .orElseThrow();
                // A short read is retryable. Corrupt a complete record to exercise permanent refusal.
                byte[] damaged = Files.readAllBytes(latest);
                damaged[damaged.length - 1] ^= 1;
                Files.write(latest, damaged);
            }
            String refused = run(Exit.FAILURE, receive);
            assertTrue(refused.contains("1 refused"), refused);
            // The next pass discovers nothing new, but the refusal is still unresolved.
            run(Exit.FAILURE, receive);
            assertEquals("published", Files.readString(note));
        } finally {
            if (old == null) System.clearProperty("syncr.config");
            else System.setProperty("syncr.config", old);
        }
    }

    @Test
    void anIncompleteRestoreIsRefusedAloneAndHosted(@TempDir Path tmp) throws Exception {
        Path config = tmp.resolve("cfg");
        String old = System.getProperty("syncr.config");
        System.setProperty("syncr.config", config.toString());
        try {
            var store = tmp.resolve("store");
            var pass = Files.writeString(tmp.resolve("pass"), "disposable test passphrase")
                    .toString();
            var first = Files.createDirectory(tmp.resolve("first"));
            var second = Files.createDirectory(tmp.resolve("second"));
            run(
                    "init",
                    first.toString(),
                    "--backend",
                    "filesystem",
                    "--location",
                    store.toString(),
                    "--passphrase-file",
                    pass);
            Files.writeString(first.resolve("note.txt"), "previous");
            run("sync", "--folder", first.toString(), "--passphrase-file", pass);
            run(
                    "connect",
                    second.toString(),
                    "--backend",
                    "filesystem",
                    "--location",
                    store.toString(),
                    "--repository",
                    Config.load(first).repoId().encoded(),
                    "--passphrase-file",
                    pass);
            run("sync", "--folder", second.toString(), "--passphrase-file", pass);
            var before = objects(store);
            Files.writeString(first.resolve("note.txt"), "latest version");
            run("sync", "--folder", first.toString(), "--passphrase-file", pass);
            var added = objects(store);
            added.removeAll(before);
            var held = Files.move(added.getFirst(), tmp.resolve("held"));

            var into = tmp.resolve("restored");
            String[] restore = {
                "restore", "--into", into.toString(), "--folder", second.toString(), "--passphrase-file", pass
            };
            refusedThenAllowed(into, restore);
            assertTrue(run(Exit.USAGE, "restore", "note.txt", "--version", "x", "--allow-incomplete")
                    .isEmpty());
            try (var daemon =
                    Daemon.start(config, Roots.load(config), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
                assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(30)));
                assertTrue(daemon.session(second).isPresent());
                refusedThenAllowed(into, restore);
                Files.move(held, added.getFirst());
                assertFalse(run(restore).contains("!"));
                assertEquals("latest version", Files.readString(into.resolve("note.txt")));
            }
        } finally {
            if (old == null) System.clearProperty("syncr.config");
            else System.setProperty("syncr.config", old);
        }
    }

    /** Leaves nothing at {@code into}. */
    private static void refusedThenAllowed(Path into, String... restore) throws Exception {
        for (String mode : java.util.List.of("--dry-run", "")) {
            var args = new java.util.ArrayList<>(java.util.List.of(restore));
            if (!mode.isEmpty()) args.add(mode);
            String refused = run(Exit.FAILURE, args.toArray(String[]::new));
            assertTrue(refused.startsWith("nothing restored"), refused);
            assertTrue(refused.contains("\n  ! commit 2 of device "), refused);
            assertTrue(refused.contains("--allow-incomplete"), refused);
            assertFalse(Files.exists(into));

            args.add("--allow-incomplete");
            String allowed = run(args.toArray(String[]::new));
            assertTrue(allowed.contains("this is not the latest state; it goes up to commit 1 of device "), allowed);
            assertTrue(allowed.contains("! commit 2 of device "), allowed);
        }
        assertEquals("previous", Files.readString(into.resolve("note.txt")));
        Files.delete(into.resolve("note.txt"));
        Files.delete(into);
    }

    private static java.util.List<Path> objects(Path store) throws java.io.IOException {
        try (var walk = Files.walk(store)) {
            return new java.util.ArrayList<>(walk.filter(Files::isRegularFile)
                    .filter(p -> !p.toString().contains("commits"))
                    .toList());
        }
    }

    @Test
    void exactStatusAndActionsWhileHosted(@TempDir Path tmp) throws Exception {
        Path config = tmp.resolve("cfg");
        String old = System.getProperty("syncr.config");
        System.setProperty("syncr.config", config.toString());
        try {
            var root = Files.createDirectory(tmp.resolve("my notes"));
            var other = Files.createDirectory(tmp.resolve("my notes2"));
            var pass = Files.writeString(tmp.resolve("pass"), "disposable test passphrase");
            for (var dir : java.util.List.of(root, other)) {
                run(
                        "init",
                        dir.toString(),
                        "--backend",
                        "filesystem",
                        "--location",
                        tmp.resolve("store").toString(),
                        "--passphrase-file",
                        pass.toString());
            }
            try (var daemon =
                    Daemon.start(config, Roots.load(config), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
                assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(30)));
                var folder = root.toString();
                for (var answer : java.util.List.of(
                        run("status", "--folder", folder), run("status", "--folder", folder, "--json"))) {
                    assertTrue(answer.contains("my notes"), answer);
                    assertFalse(answer.contains("my notes2"), answer);
                }
                assertTrue(run("status", "--all", "--json").contains("my notes2"));
                Files.writeString(root.resolve("two words.txt"), "test");
                run("sync", "--folder", folder);
                assertTrue(run("history", "two words.txt", "--folder", folder).contains("1 versions"));
                assertTrue(run("verify", "--folder", folder).contains("0 problems"));
                assertTrue(run("conflicts", "list", "--folder", folder).contains("no conflicts"));
                assertTrue(run("repo", "members", "--folder", folder).contains("epoch"));
                var third = Files.createDirectory(tmp.resolve("third"));
                run(
                        "init",
                        third.toString(),
                        "--backend",
                        "filesystem",
                        "--location",
                        tmp.resolve("store").toString(),
                        "--passphrase-file",
                        pass.toString());
                assertTrue(daemon.session(third).isPresent());
            }
        } finally {
            if (old == null) System.clearProperty("syncr.config");
            else System.setProperty("syncr.config", old);
        }
    }
}
