package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.testkit.MemoryStores;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * SYN-019: one daemon hosts two roots of one repository; an edit in one
 * lands in the other with no command typed; the control socket answers
 * status, pause, resume, sync, verify and stop; unopenable roots stay visible.
 */
class DaemonTest {

    private static final long DEADLINE_MS = 40_000;

    /**
     * A folder reached through a symbolic link is one root, not two.
     *
     * <p>{@code normalize()} resolves {@code .} and {@code ..} and leaves a
     * link alone, so a root registered by one name was invisible under the
     * other: the daemon answered "is not hosted by this daemon" for a folder
     * it was syncing. On macOS that is the ordinary case rather than an exotic
     * one — {@code /tmp} and {@code /var} are both links.
     */
    @Test
    @org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
    void aRootIsFoundThroughASymbolicLinkToIt(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path real = Files.createDirectories(dir.resolve("real/notes"));
        Path link = Files.createSymbolicLink(dir.resolve("link"), dir.resolve("real"));
        Path throughLink = link.resolve("notes");

        Roots roots = Roots.load(dir.resolve("config"));
        roots.put(new Roots.Entry(throughLink, Optional.empty(), Optional.empty()));

        // Registered by the link, found by the real path and by the link.
        assertTrue(roots.find(real).isPresent(), "not found by its real path");
        assertTrue(roots.find(throughLink).isPresent(), "not found by the path it was registered with");
        assertEquals(1, roots.entries().size(), "one folder became two roots");

        // And registering it again by the other name replaces rather than doubles.
        roots.put(new Roots.Entry(real, Optional.empty(), Optional.empty()));
        assertEquals(1, roots.entries().size(), "the same folder was registered twice");

        assertTrue(roots.remove(throughLink), "not removable by the other name");
        assertEquals(0, roots.entries().size());
    }

    /** A path whose folder does not exist keeps its normalized form and stays findable. */
    @Test
    void aRootRegisteredBeforeItsFolderExistsIsStillFound(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path missing = dir.resolve("not-made-yet");
        Roots roots = Roots.load(dir.resolve("config"));
        roots.put(new Roots.Entry(missing, Optional.empty(), Optional.empty()));
        assertTrue(roots.find(missing).isPresent());
        assertEquals(missing, Roots.canonical(missing));
    }

    /** Unix-domain socket paths are short-limited on macOS, so the tree lives under /tmp when it exists. */
    private final Path dir = shortTempDirectory();

    private static Path shortTempDirectory() {
        try {
            Path base = Files.isDirectory(Path.of("/tmp"))
                    ? Path.of("/tmp")
                    : Path.of(System.getProperty("java.io.tmpdir"));
            return Files.createTempDirectory(base, "syncr-d");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterEach
    void cleanUp() throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        }
    }

    private static void await(java.util.function.BooleanSupplier ok, java.util.function.Supplier<String> what)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + DEADLINE_MS;
        while (!ok.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(ok.getAsBoolean(), what.get());
    }

    @Test
    @org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
    void syncTargetsTheRegisteredFolderThroughEitherParentSpelling() throws Exception {
        Path real = Files.createDirectories(dir.resolve("physical"));
        Path alias = Files.createSymbolicLink(dir.resolve("alias"), real);
        Path folder = Files.createDirectories(alias.resolve("notes"));
        Path config = dir.resolve("config");
        Roots roots = Roots.load(config);
        Path pass = Files.writeString(dir.resolve("pass"), Corpus.PASSPHRASE);
        String store = "alias-" + dir.getFileName();
        Workspace.init(
                        folder,
                        "memory",
                        Map.of("store", store),
                        Corpus.PASSPHRASE.toCharArray(),
                        Corpus.SIZE,
                        Providers.discover())
                .close();
        roots.put(new Roots.Entry(folder, Optional.of(pass), Optional.empty()));
        roots.save();
        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(30)));
            for (Path path : List.of(folder, folder.toRealPath())) {
                var answer = daemon.handle("sync " + path);
                assertTrue(answer.getFirst().startsWith("OK synced 1"), answer.toString());
                var web = daemon.syncRoots(Optional.of(path));
                assertEquals(1, web.size());
                assertTrue(web.getFirst().complete(), web.toString());
            }
        } finally {
            MemoryStores.forget(store);
        }
    }

    @Test
    void failureOnOneRootDoesNotMaskOrStopAnother() throws Exception {
        Path config = dir.resolve("config");
        Roots roots = Roots.load(config);
        Path pass = Files.writeString(dir.resolve("password"), Corpus.PASSPHRASE);
        Path a = Files.createDirectories(dir.resolve("first"));
        Path b = Files.createDirectories(dir.resolve("second"));
        for (Path folder : List.of(a, b)) {
            Workspace.init(
                            folder,
                            "memory",
                            Map.of("store", folder.toString(), "faults", "partition"),
                            Corpus.PASSPHRASE.toCharArray(),
                            Corpus.SIZE,
                            Providers.discover())
                    .close();
            roots.put(new Roots.Entry(folder, Optional.of(pass), Optional.empty()));
        }
        roots.save();
        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(30)));
            assertTrue(daemon.handle("sync").getFirst().startsWith("OK"));
            MemoryStores.arm(a.toString());
            Files.writeString(a.resolve("a.txt"), "queued");
            Files.writeString(b.resolve("b.txt"), "ok");
            var lines = daemon.handle("sync");
            assertTrue(lines.getFirst().startsWith("ERROR"), lines.toString());
            assertTrue(lines.stream().anyMatch(l -> l.startsWith(b + ": synced")), lines.toString());
            assertTrue(lines.stream().anyMatch(l -> l.startsWith(a + ": failed")), lines.toString());
            String envelope = daemon.handle("sync-json").getLast();
            assertTrue(envelope.contains("\"schema\":1"), envelope);
            assertTrue(envelope.contains("\"ok\":false"), envelope);
            assertTrue(envelope.contains("\"state\":\"COMPLETE\""), envelope);
            assertTrue(envelope.contains("\"error\":"), envelope);
            var json = daemon.handle("status-json").getLast();
            assertTrue(json.contains("\"destinations\":[{\"name\":\"backend\""), json);
            assertTrue(json.contains("\"lastVerified\":\""), json);
            MemoryStores.heal(a.toString());
            // The first pass may finish an in-flight publication. Its application can
            // settle on the next pull. Until then the attempt must remain incomplete.
            var retry = daemon.handle("sync");
            if (retry.getFirst().startsWith("ERROR")) {
                assertTrue(retry.getFirst().contains("PARTIAL"), retry.toString());
                retry = daemon.handle("sync");
            }
            assertTrue(retry.getFirst().startsWith("OK"), retry.toString());
            assertEquals("queued", Files.readString(a.resolve("a.txt")));
            assertEquals("ok", Files.readString(b.resolve("b.txt")));
            assertTrue(daemon.handle("status").stream().anyMatch(l -> l.contains("destination backend:")));
        } finally {
            MemoryStores.forget(a.toString());
            MemoryStores.forget(b.toString());
        }
    }

    @Test
    void startupOfflineRetriesOnlyRegisteredRootsWithSavedSecrets() throws Exception {
        Path config = dir.resolve("config");
        Roots roots = Roots.load(config);
        String store = "login-" + dir.getFileName();
        Path pass = Files.writeString(dir.resolve("pass"), Corpus.PASSPHRASE);
        Path removed = dir.resolve("removed");
        Path kept = dir.resolve("kept");
        for (Path folder : List.of(removed, kept)) {
            Files.createDirectories(folder);
            Workspace.init(
                            folder,
                            "memory",
                            Map.of("store", store, "faults", "partition"),
                            Corpus.PASSPHRASE.toCharArray(),
                            Corpus.SIZE,
                            Providers.discover())
                    .close();
            roots.put(new Roots.Entry(folder, Optional.of(pass), Optional.empty()));
        }
        roots.save();
        MemoryStores.arm(store);
        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(30)));
            assertEquals(2, daemon.unopened().size());
            assertTrue(daemon.unopened().stream().allMatch(u -> u.reason().contains("Retrying")));
            assertTrue(daemon.removeRoot(removed));
            Files.writeString(kept.resolve("draft.txt"), "offline");
            MemoryStores.heal(store);
            await(
                    () -> daemon.session(kept).isPresent() && daemon.unopened().isEmpty(),
                    () -> "unopened after recovery: " + daemon.unopened());
            assertEquals(1, daemon.sessions().size());
            assertTrue(daemon.session(removed).isEmpty());
            assertEquals("offline", Files.readString(kept.resolve("draft.txt")));
        } finally {
            MemoryStores.forget(store);
        }
    }

    /** Whatever stops one folder from opening is reported for it, and the next folders still open. */
    @Test
    void anErrorWhileOpeningOneFolderLeavesTheOthersHosted() throws Exception {
        Path config = dir.resolve("config");
        Roots roots = Roots.load(config);
        String store = "error-" + dir.getFileName();
        Path pass = Files.writeString(dir.resolve("pass"), Corpus.PASSPHRASE);
        List<Path> folders = List.of(dir.resolve("broken"), dir.resolve("short"), dir.resolve("sound"));
        for (Path folder : folders) {
            Files.createDirectories(folder);
            Workspace.init(
                            folder,
                            "memory",
                            Map.of("store", store + "-" + folder.getFileName()),
                            Corpus.PASSPHRASE.toCharArray(),
                            Corpus.SIZE,
                            Providers.discover())
                    .close();
            roots.put(new Roots.Entry(folder, Optional.of(pass), Optional.empty()));
        }
        roots.save();
        MemoryStores.intercept(store + "-broken", (request, key) -> {
            throw new NoClassDefFoundError("missing/Part");
        });
        MemoryStores.intercept(store + "-short", (request, key) -> {
            throw new OutOfMemoryError("Java heap space");
        });
        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(30)));
            assertEquals(1, daemon.sessions().size(), daemon.unopened().toString());
            assertTrue(daemon.session(folders.get(2)).isPresent());
            Map<String, String> reasons = new java.util.HashMap<>();
            daemon.unopened().forEach(u -> reasons.put(u.root().getFileName().toString(), u.reason()));
            assertEquals(java.util.Set.of("broken", "short"), reasons.keySet());
            assertEquals("java.lang.NoClassDefFoundError: missing/Part", reasons.get("broken"));
            assertTrue(reasons.get("short").startsWith("not enough memory"), reasons.get("short"));
            assertTrue(reasons.get("short").contains("Retrying"), reasons.get("short"));

            MemoryStores.intercept(store + "-short", MemoryStores.Interceptor.NONE);
            await(
                    () -> daemon.session(folders.get(1)).isPresent(),
                    () -> "unopened once there is memory: " + daemon.unopened());
            assertEquals(1, daemon.unopened().size());
        } finally {
            folders.forEach(folder -> MemoryStores.forget(store + "-" + folder.getFileName()));
        }
    }

    @Test
    void twoRootsOfOneRepositoryStayInSyncThroughTheDaemon() throws Exception {
        String store = "daemon-" + dir.getFileName();
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Path pass = Files.writeString(dir.resolve("pass"), Corpus.PASSPHRASE + "\n", StandardCharsets.UTF_8);
        Identifier repoId;
        try (Workspace wa = Workspace.init(
                a,
                "memory",
                Map.of("store", store),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover())) {
            repoId = wa.config().repoId();
        }
        Workspace.connect(
                        b,
                        "memory",
                        Map.of("store", store),
                        repoId,
                        Corpus.PASSPHRASE.toCharArray(),
                        Providers.discover())
                .close();
        Path config = dir.resolve("config");
        Roots roots = Roots.load(config);
        roots.put(new Roots.Entry(a, Optional.of(pass), Optional.empty()));
        roots.put(new Roots.Entry(b, Optional.of(pass), Optional.empty()));
        roots.put(new Roots.Entry(dir.resolve("not-a-root"), Optional.of(pass), Optional.empty()));
        roots.put(new Roots.Entry(dir.resolve("no-pass"), Optional.empty(), Optional.empty()));
        roots.save();
        LocalSync.Settings local = new LocalSync.Settings(
                Duration.ofMillis(200),
                Duration.ofSeconds(2),
                Duration.ofMinutes(5),
                Duration.ofSeconds(1),
                Duration.ofHours(1));
        RemoteSync.Settings remote = new RemoteSync.Settings(Duration.ofMillis(400), 0.2, Duration.ofSeconds(5));
        List<String> notes = new java.util.concurrent.CopyOnWriteArrayList<>();
        RootSession.Listener listener = new RootSession.Listener() {
            @Override
            public void note(Workspace ws, String note) {
                notes.add(ws + ": " + note);
            }
        };
        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, local, remote, listener)) {
            // start() answers before the roots are open; these assertions need them.
            daemon.awaitRootsOpen(java.time.Duration.ofSeconds(30));
            assertEquals(2, daemon.sessions().size());
            assertEquals(2, daemon.unopened().size(), daemon.unopened().toString());
            assertTrue(Files.exists(config.resolve(Daemon.SOCKET)));
            Daemon.Client client = Daemon.connect(config).orElseThrow();

            Files.writeString(a.resolve("hello.txt"), "typed in A", StandardCharsets.UTF_8);
            await(() -> Files.exists(b.resolve("hello.txt")), () -> "A's edit reaches B: " + notes);
            assertEquals("typed in A", Files.readString(b.resolve("hello.txt")));

            List<String> verified = client.call("verify " + a);
            assertTrue(verified.getFirst().startsWith("OK verified 1"), verified.toString());
            assertTrue(
                    verified.stream().anyMatch(l -> l.contains("0 problems") && l.contains("files")),
                    verified.toString());
            List<String> allVerified = client.call("verify");
            assertTrue(allVerified.getFirst().startsWith("OK verified 2"), allVerified.toString());
            List<String> repaired = client.call("repair " + a);
            assertTrue(repaired.getFirst().startsWith("OK repaired 1"), repaired.toString());
            assertTrue(repaired.stream().anyMatch(l -> l.contains("0 files republished")), repaired.toString());
            assertTrue(repaired.stream().anyMatch(l -> l.contains("repair finished")), repaired.toString());
            assertTrue(
                    notes.stream().anyMatch(n -> n.contains("verified:") && n.contains("0 problems")),
                    notes.toString());

            List<String> status = client.call("status");
            assertTrue(status.stream().anyMatch(l -> l.startsWith(a.toString())), status.toString());
            assertTrue(
                    status.stream().anyMatch(l -> l.contains("NOT OPENED") && l.contains("no-pass")),
                    status.toString());
            List<String> json = client.call("status-json");
            assertTrue(json.get(1).contains("\"roots\":[") && json.get(1).contains("\"unopened\":["), json.get(1));
            // Both roots have been through open() by now, so nothing is still opening. A caller
            // that starts a daemon and reads this field is told when to stop waiting.
            assertTrue(json.get(1).contains("\"opening\":0"), json.get(1));

            assertTrue(client.call("pause-tomorrow " + b).getFirst().startsWith("OK paused until "));
            List<String> paused = client.call("pause " + b);
            assertTrue(paused.getFirst().startsWith("OK paused 1"), paused.toString());
            assertThrows(EngineException.class, () -> client.call("pause-15m " + b));
            Files.writeString(a.resolve("second.txt"), "while B is paused", StandardCharsets.UTF_8);
            await(
                    () -> daemon.sessions().getFirst().status().remote().commitsIndexed() >= 0
                            && Files.exists(b.resolve("hello.txt")),
                    () -> "");
            Thread.sleep(2_000);
            assertFalse(Files.exists(b.resolve("second.txt")), "B is paused");
            client.call("resume " + b);
            await(() -> Files.exists(b.resolve("second.txt")), () -> "B resumed: " + notes);

            Files.writeString(b.resolve("from-b.txt"), "typed in B", StandardCharsets.UTF_8);
            client.call("sync " + a);
            await(() -> Files.exists(a.resolve("from-b.txt")), () -> "B's edit reaches A: " + notes);

            // A root registered while the daemon runs is hosted on request, and dropped on request.
            Path c = Files.createDirectories(dir.resolve("c"));
            Workspace.connect(
                            c,
                            "memory",
                            Map.of("store", store),
                            repoId,
                            Corpus.PASSPHRASE.toCharArray(),
                            Providers.discover())
                    .close();
            assertTrue(client.send("add " + c).getFirst().startsWith("ERROR"), "not registered yet");
            Roots later = Roots.load(config);
            later.put(new Roots.Entry(c, Optional.of(pass), Optional.empty()));
            later.save();
            assertTrue(client.call("add " + c).getFirst().startsWith("OK hosting"));
            assertEquals(3, daemon.sessions().size());
            await(() -> Files.exists(c.resolve("hello.txt")), () -> "the new root catches up: " + notes);
            assertTrue(client.call("remove " + c).getFirst().startsWith("OK"));
            assertEquals(2, daemon.sessions().size());
            assertTrue(Roots.load(config).find(c).isEmpty(), "unregistered");
            assertTrue(client.send("remove " + c).getFirst().startsWith("ERROR"));

            assertTrue(client.send("frobnicate").getFirst().startsWith("ERROR"));
            assertTrue(
                    client.send("pause " + dir.resolve("elsewhere")).getFirst().startsWith("ERROR"));
            assertEquals("OK stopping", client.call("stop").getFirst());
            await(() -> !daemon.running(), () -> "stop is honoured");
        }
        assertFalse(Files.exists(config.resolve(Daemon.SOCKET)), "the socket is removed on close");
        assertTrue(Daemon.connect(config).isEmpty());
        io.fginc.syncr.testkit.MemoryStores.forget(store);
    }

    /**
     * A stop and the next start overlap, because 'stop' is answered when the request is
     * accepted and closing the roots takes as long as it takes. The daemon that finishes last
     * used to delete the socket file whatever was at that path by then — taking the running
     * daemon's socket with it and leaving a process no command could reach. Here the first
     * daemon's socket is moved aside, which is what its own close() does to reachability, so
     * the second can bind a new one at the same path; closing the first must not touch it.
     */
    @Test
    void aDaemonClosingLateDoesNotDeleteTheSocketOfTheOneThatReplacedIt() throws Exception {
        Path config = dir.resolve("config");
        Roots roots = Roots.load(config);
        Path socket = config.resolve(Daemon.SOCKET);
        Daemon first = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE);
        try {
            first.awaitRootsOpen(Duration.ofSeconds(30));
            Files.move(socket, dir.resolve("moved.sock"));

            try (Daemon second = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
                second.awaitRootsOpen(Duration.ofSeconds(30));
                assertTrue(Files.exists(socket), "the second daemon bound its own socket");
                Object key = Files.readAttributes(socket, java.nio.file.attribute.BasicFileAttributes.class)
                        .fileKey();
                // Windows gives a file no identity of its own, so the guard falls back to the pid
                // file — and two daemons in one JVM share the pid that would tell them apart. The
                // case this test builds therefore cannot be built there. Two real daemons are two
                // processes with two pids, and Windows also refuses to delete a socket another
                // process holds open, so the behaviour under test stands; only the test cannot
                // reach it from inside one JVM.
                org.junit.jupiter.api.Assumptions.assumeTrue(
                        key != null, "this filesystem gives files no identity to compare");

                first.close();

                assertTrue(Files.exists(socket), "the first daemon deleted the second one's socket");
                assertEquals(
                        key,
                        Files.readAttributes(socket, java.nio.file.attribute.BasicFileAttributes.class)
                                .fileKey(),
                        "the socket at that path is no longer the one the second daemon bound");
                assertTrue(Daemon.connect(config).isPresent(), "the second daemon is still reachable");
                // The pid file is not asserted here: two daemons in one test share a JVM and so
                // a pid, which is exactly what tells them apart in the case this guards.
            }
            // Once the daemon that owns them is gone, both files go with it.
            assertFalse(Files.exists(socket), "the socket outlived its daemon");
            assertFalse(Files.exists(config.resolve(Daemon.PID)), "the pid file outlived its daemon");
        } finally {
            first.close();
            Files.deleteIfExists(dir.resolve("moved.sock"));
        }
    }

    /**
     * A verb whose argument is not a folder must not be read as one.
     *
     * <p>Every argument used to go through {@code Path.of} before the verb was looked at. On this
     * platform that is harmless, because almost any byte sequence names a file; on Windows a tab
     * is a control character and a drive letter brings a colon, so the tab-separated verbs were
     * refused as malformed paths and never ran at all. The argument here carries a NUL, which no
     * platform accepts in a path, so the old behaviour fails this everywhere rather than only
     * where it hurt.
     */
    @Test
    void aVerbThatTakesFieldsRatherThanAFolderIsNotRunThroughAPath() throws Exception {
        Path config = dir.resolve("config");
        Roots roots = Roots.load(config);
        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            daemon.awaitRootsOpen(java.time.Duration.ofSeconds(30));
            // A NUL, which no platform accepts in a path. It sits in a label and a fingerprint —
            // fields that are never resolved as paths — so what this exercises is the whole
            // argument being read as one, and nothing else. On Windows the tab between the fields
            // was enough on its own.
            String folder = dir.resolve("elsewhere").toString();
            List<String> requests = List.of(
                    "peer-offer 60\tNo\0tes\t\t" + folder,
                    "peer-browse 3\t" + folder,
                    "peer-join 127.0.0.1:1\t" + "ab".repeat(32) + "\0\t" + "cd".repeat(8) + "\t" + folder + "\t"
                            + folder,
                    "peer-accept 60",
                    "peer-approve " + "ef".repeat(32),
                    "peer-discover off");

            // Each reaches its own handler and answers for itself, rather than dying on the way in.
            for (String request : requests) {
                List<String> reply = daemon.handle(request);
                assertFalse(reply.isEmpty(), request);
                assertTrue(
                        reply.getFirst().equals("OK") || reply.getFirst().startsWith("ERROR "),
                        request + " answered " + reply);
            }

            // A verb that does name a folder is unchanged, including refusing one that will not
            // parse: reading that as "every root" would turn a typo into an action on all of them.
            assertThrows(java.nio.file.InvalidPathException.class, () -> daemon.handle("pause /nowhere\0name"));
        }
    }

    @Test
    void aSecondDaemonOnTheSameConfigurationIsRefused() throws Exception {
        Path config = dir.resolve("config");
        Roots roots = Roots.load(config);
        try (Daemon first = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            // start() answers before the roots are open; these assertions need them.
            first.awaitRootsOpen(java.time.Duration.ofSeconds(30));
            assertTrue(first.running());
            try {
                Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)
                        .close();
                throw new AssertionError("a second daemon started");
            } catch (EngineException expected) {
                assertTrue(expected.getMessage().contains("already running"), expected.getMessage());
            }
        }
    }
}
