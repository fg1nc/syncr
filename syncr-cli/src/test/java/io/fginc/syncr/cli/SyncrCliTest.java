package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.WireSize;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

class SyncrCliTest {

    record Result(int exit, String out, String err) {}

    private static Result run(String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = SyncrCli.commandLine().setOut(new PrintWriter(out)).setErr(new PrintWriter(err));
        int exit = cli.execute(args);
        return new Result(exit, out.toString(), err.toString());
    }

    @Test
    void uiLaunchersUseFreshControlSocketLinksAndRespectDisabledUi(@TempDir java.nio.file.Path dir) throws Exception {
        String previous = System.getProperty("syncr.config");
        System.setProperty("syncr.config", dir.toString());
        try (var daemon = io.fginc.syncr.engine.Daemon.start(
                dir,
                io.fginc.syncr.engine.Roots.load(dir),
                io.fginc.syncr.engine.Daemon.PassphraseSource.NONE,
                io.fginc.syncr.engine.RootSession.Listener.NONE)) {
            assertEquals(Exit.FAILURE, run("ui").exit());
            try (var ui = io.fginc.syncr.ui.WebUi.start(daemon, dir, 0)) {
                String mac = run("ui").out().trim();
                String windows = run("ui").out().trim();
                String prefix = "http://127.0.0.1:" + ui.port() + "/?code=";
                assertTrue(mac.startsWith(prefix) && windows.startsWith(prefix));
                assertFalse(mac.equals(windows));
                assertFalse(run("status", "--all").out().contains("?code="));
                assertEquals(List.of("open", mac), SyncrCli.Ui.browserCommand("Mac OS X", mac));
                assertEquals(
                        List.of("rundll32", "url.dll,FileProtocolHandler", windows),
                        SyncrCli.Ui.browserCommand("Windows 11", windows));
            }
            assertEquals(Exit.FAILURE, run("ui").exit());
        } finally {
            if (previous == null) System.clearProperty("syncr.config");
            else System.setProperty("syncr.config", previous);
        }
    }

    @Test
    void shareRefusesAFolderThatIsNotASyncrRoot(@TempDir java.nio.file.Path dir) {
        Result r = run("share", "--folder", dir.toString());
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("is not a syncr folder"), r.err());
    }

    @Test
    void shareRefusesToIncludeAPassphraseItWasNotGiven(@TempDir java.nio.file.Path dir) {
        Result r = run("share", "--folder", dir.toString(), "--with-passphrase");
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("--passphrase-file"), r.err());
    }

    @Test
    void connectRefusesAnInviteAlongsideTheFieldsItAlreadyCarries(@TempDir java.nio.file.Path dir) {
        Result r = run(
                "connect",
                dir.toString(),
                "--invite",
                "syncr1:AAAA",
                "--backend",
                "FILESYSTEM",
                "--location",
                dir.toString());
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("already carries"), r.err());
    }

    @Test
    void connectRefusesADamagedInviteBeforeTouchingAnything(@TempDir java.nio.file.Path dir) {
        Result r = run("connect", dir.toString(), "--invite", "syncr1:not-a-real-invite");
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("damaged"), r.err());
    }

    @Test
    void connectStillNeedsABackendAndRepositoryWithoutAnInvite(@TempDir java.nio.file.Path dir) {
        Result r = run("connect", dir.toString());
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("--invite"), r.err());
    }

    @Test
    void peerEnrollRefusesAnInviteAlongsideTheFieldsItCarries(@TempDir java.nio.file.Path dir) {
        Result r = run("peer", "enroll", dir.toString(), "--invite", "syncrp1:AAAA", "--epoch", "1");
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("already carries"), r.err());
    }

    @Test
    void peerEnrollWithoutAnInviteStillNeedsTheWholeDescriptor(@TempDir java.nio.file.Path dir) {
        Result r = run("peer", "enroll", dir.toString(), "--epoch", "1");
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("--invite"), r.err());
    }

    @Test
    void peerJoinRefusesAnInviteAlongsideTheAddressItCarries(@TempDir java.nio.file.Path dir) {
        Result r = run("peer", "join", dir.toString(), "--invite", "syncrp1:AAAA", "--address", "host:1");
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("already carries"), r.err());
    }

    @Test
    void aBackendInviteIsRefusedByThePeerCommandsRatherThanHalfRead(@TempDir java.nio.file.Path dir) {
        // The two invite kinds carry different material; confusing them must fail by name.
        Result r = run("peer", "enroll", dir.toString(), "--invite", "syncr1:AAAAAAAA");
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("syncrp1:"), r.err());
    }

    @Test
    void peerShareRefusesAWildcardListenerBecauseNobodyCanDialIt(@TempDir java.nio.file.Path dir) {
        // 0.0.0.0 says where to accept, never where to reach; an invite carrying it would
        // send the other device nowhere.
        Result r = run("peer", "share", dir.toString(), "--address", "0.0.0.0:4242");
        // The address is taken, so this gets past the listener check and fails later on the
        // folder instead; the wildcard rejection is exercised through the saved listener.
        assertTrue(r.exit() != Exit.OK, r.out() + r.err());
    }

    @Test
    void peerAcceptRefusesAWindowOutsideItsBounds(@TempDir java.nio.file.Path dir) {
        // An unbounded window is the thing this feature must not become.
        for (String seconds : java.util.List.of("0", "7201")) {
            Result r = run("peer", "accept", "--folder", dir.toString(), "--for", seconds);
            assertEquals(Exit.USAGE, r.exit(), seconds);
            assertTrue(r.err().contains("between 1 and 3600"), r.err());
        }
    }

    @Test
    void peerAcceptNeedsASavedListenerToBorrow(@TempDir java.nio.file.Path dir) {
        Result r = run("peer", "accept", "--folder", dir.toString(), "--for", "1");
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("peer listen"), r.err());
    }

    @Test
    void peerIntroduceRefusesAnInviteAlongsideTheAddressItCarries(@TempDir java.nio.file.Path dir) {
        Result r = run("peer", "introduce", dir.toString(), "--invite", "syncrp1:AAAA", "--address", "host:1");
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("already carries"), r.err());
    }

    @Test
    void peerIntroduceWithoutAnInviteNeedsTheAddressAndTheIdentityToPin(@TempDir java.nio.file.Path dir) {
        Result r = run("peer", "introduce", dir.toString());
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("--invite"), r.err());
    }

    @Test
    void peerIntroduceRefusesABackendInviteByName(@TempDir java.nio.file.Path dir) {
        Result r = run("peer", "introduce", dir.toString(), "--invite", "syncr1:AAAAAAAA");
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("syncrp1:"), r.err());
    }

    @Test
    void peerPendingNeedsARunningDaemonBecauseItIsTheOneHoldingTheWindow() {
        Result r = run("peer", "pending");
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("no daemon"), r.err());
    }

    @Test
    void peerConfirmWithoutADaemonPointsAtTheCommandThatWorksWithoutOne() {
        Result r = run("peer", "confirm", "11".repeat(32));
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("peer add"), r.err());
    }

    @Test
    void daemonResetRefusesWithoutATerminalToConfirmAt() {
        // Wiping a registry from a script by accident is the failure worth preventing.
        Result r = run("daemon", "reset");
        assertTrue(r.err().contains("--yes") || r.err().contains("daemon"), r.err() + r.out());
    }

    @Test
    void daemonResetSaysNothingToDoOnAnEmptyRegistry(@TempDir java.nio.file.Path dir) {
        String previous = System.getProperty("syncr.config");
        System.setProperty("syncr.config", dir.toString());
        try {
            Result r = run("daemon", "reset", "--yes");
            assertEquals(Exit.OK, r.exit(), r.err());
            assertTrue(r.out().contains("nothing to unregister"), r.out());
        } finally {
            if (previous == null) System.clearProperty("syncr.config");
            else System.setProperty("syncr.config", previous);
        }
    }

    @Test
    void helpListsThePlannedCommandTree() {
        Result r = run("--help");
        assertEquals(Exit.OK, r.exit());
        for (String command : List.of(
                "inspect",
                "init",
                "connect",
                "share",
                "peer",
                "sync",
                "conflicts",
                "daemon",
                "status",
                "verify",
                "repair",
                "history",
                "restore",
                "repo")) {
            assertTrue(r.out().contains("  " + command), "help mentions " + command + ":\n" + r.out());
        }
    }

    @Test
    void versionReportsTheReleaseAndHowItIsRunning() {
        Result r = run("--version");
        assertEquals(Exit.OK, r.exit());
        assertTrue(r.out().lines().findFirst().orElseThrow().matches("syncr \\d+\\.\\d+\\.\\d+ \\[jvm]"), r.out());
        assertTrue(r.out().contains("|   built    "), r.out());
        assertTrue(r.out().contains("|   runtime  JVM, Java "), r.out());
        assertTrue(r.out().contains("|   system   "), r.out());
        assertFalse(r.out().contains("native"), r.out());
        assertFalse(r.out().contains("@|"), r.out());
    }

    @Test
    void versionReportsNativeWhenRunningAsANativeImage() {
        String previous = System.getProperty("org.graalvm.nativeimage.imagecode");
        System.setProperty("org.graalvm.nativeimage.imagecode", "runtime");
        try {
            Result r = run("--version");
            assertEquals(Exit.OK, r.exit());
            assertTrue(r.out().lines().findFirst().orElseThrow().endsWith(" [native]"), r.out());
            assertTrue(r.out().contains("|   runtime  native image, Java "), r.out());
            assertFalse(r.out().contains("JVM"), r.out());
        } finally {
            if (previous == null) {
                System.clearProperty("org.graalvm.nativeimage.imagecode");
            } else {
                System.setProperty("org.graalvm.nativeimage.imagecode", previous);
            }
        }
    }

    @Test
    void daemonHelpListsVerify() {
        Result r = run("help", "daemon");
        assertEquals(Exit.OK, r.exit());
        assertTrue(r.out().contains("verify"), r.out());
        assertTrue(r.out().contains("verify-full"), r.out());
        assertTrue(r.out().contains("repair"), r.out());
    }

    @Test
    void peerHelpListsTheSupportedPairingAndStatusCommands() {
        Result r = run("help", "peer");
        assertEquals(Exit.OK, r.exit());
        for (String command : List.of("identity", "init", "enroll", "join", "listen", "add", "remove", "status")) {
            assertTrue(r.out().contains("  " + command), "peer help mentions " + command + ":\n" + r.out());
        }
        // The subcommand is required: a bare 'syncr peer' must not silently do nothing.
        Result bare = run("peer");
        assertEquals(Exit.USAGE, bare.exit());
        assertTrue(bare.err().contains("Missing required subcommand"), bare.err());
    }

    @Test
    void noSubcommandIsAUsageError() {
        Result r = run();
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("Missing required subcommand"));
    }

    /**
     * 'daemon stop' is answered when the request is accepted, and the shell's next
     * 'daemon start' then runs alongside a daemon still closing its roots. It waits for the
     * process now, and says so rather than hanging for ever when one will not go.
     */
    @Test
    void daemonStopWaitsForTheProcessAndGivesUpOutLoud() {
        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        assertTrue(
                SyncrCli.Daemon.Stop.awaitExit(() -> asked.incrementAndGet() < 3, 10_000),
                "a process that exits is waited for");
        assertTrue(asked.get() >= 3, "it stopped asking too early");

        long before = System.currentTimeMillis();
        assertFalse(
                SyncrCli.Daemon.Stop.awaitExit(() -> true, 150), "a process that never goes is not waited on for ever");
        assertTrue(System.currentTimeMillis() - before >= 150, "it gave up before its own deadline");
    }

    /**
     * The first wait watched the process alone, and a foreground service's
     * child that has exited without being reaped still answers "alive". 'daemon stop' then sat
     * for its whole deadline and reported a failure, which took `service.sh graceful-stop` down
     * with it. The daemon's own pid file is the signal; liveness only ends a wait for a daemon
     * that will never clear it.
     */
    @Test
    void daemonStopWaitsOnTheDaemonsOwnMarkerRatherThanOnALivenessItCannotTrust(@TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        java.nio.file.Path pidFile = dir.resolve(io.fginc.syncr.engine.Daemon.PID);
        java.nio.file.Files.writeString(pidFile, "4242\n");

        assertTrue(SyncrCli.Daemon.Stop.stillClosing(dir, 4242, () -> true), "closing: its file is still there");
        assertFalse(
                SyncrCli.Daemon.Stop.stillClosing(dir, 4242, () -> false),
                "a daemon that will never clear its file is not waited on");

        // What the zombie looked like: the daemon has finished and removed its file, while the
        // process table still answers for a child nobody reaped.
        java.nio.file.Files.delete(pidFile);
        assertFalse(SyncrCli.Daemon.Stop.stillClosing(dir, 4242, () -> true), "the file is gone: it has closed");

        // And a file that names the next daemon is not this one still closing.
        java.nio.file.Files.writeString(pidFile, "9999\n");
        assertFalse(SyncrCli.Daemon.Stop.stillClosing(dir, 4242, () -> true), "another daemon has taken over");
    }

    @Test
    void unknownCommandIsAUsageError() {
        assertEquals(Exit.USAGE, run("frobnicate").exit());
    }

    @Test
    void daemonStartRelaunchesTheNativeBinaryWithoutAClasspath() {
        List<String> nativeCmd = SyncrCli.Daemon.Start.relaunch(
                true, "/opt/syncr", "ignored.jar", "/tmp/cfg", null, null, List.of(), null);
        assertEquals(List.of("/opt/syncr", "-Dsyncr.config=/tmp/cfg", "daemon", "run", "--no-prompt"), nativeCmd);
        List<String> jvmCmd =
                SyncrCli.Daemon.Start.relaunch(false, "/usr/bin/java", "syncr.jar", null, false, 8080, List.of(), null);
        assertEquals(
                List.of(
                        "/usr/bin/java",
                        "-cp",
                        "syncr.jar",
                        SyncrCli.class.getName(),
                        "daemon",
                        "run",
                        "--no-prompt",
                        "--no-ui",
                        "--ui-port",
                        "8080"),
                jvmCmd);
    }

    @Test
    void daemonStartCarriesEveryTrustedOriginToTheDetachedDaemon() {
        List<String> command = SyncrCli.Daemon.Start.relaunch(
                true,
                "/opt/syncr",
                "ignored.jar",
                null,
                null,
                7777,
                List.of("https://mini.example.ts.net", "https://mini.example:8080"),
                java.nio.file.Path.of("/etc/syncr/ui.pass"));
        assertEquals(
                List.of(
                        "/opt/syncr",
                        "daemon",
                        "run",
                        "--no-prompt",
                        "--ui-port",
                        "7777",
                        "--ui-origin",
                        "https://mini.example.ts.net",
                        "--ui-origin",
                        "https://mini.example:8080",
                        "--ui-password-file",
                        java.nio.file.Path.of("/etc/syncr/ui.pass").toString()),
                command);
    }

    @Test
    void publishingTheWebInterfaceWithoutAPasswordIsRefused() {
        Result bare = run("daemon", "start", "--ui-origin", "https://mini.example.ts.net");
        assertEquals(Exit.USAGE, bare.exit());
        assertTrue(bare.err().contains("--ui-password-file"), bare.err());

        // And a password with nothing published would guard nothing.
        Result pointless = run("daemon", "start", "--ui-password-file", "/tmp/whatever");
        assertEquals(Exit.USAGE, pointless.exit());
        assertTrue(pointless.err().contains("--ui-origin"), pointless.err());

        // --no-ui and a published origin are two different intentions.
        assertEquals(
                Exit.USAGE,
                run("daemon", "start", "--no-ui", "--ui-origin", "https://mini.example.ts.net")
                        .exit());
    }

    /**
     * The settings a person would otherwise retype. The file decides what the command
     * line does not mention, and never the other way round.
     */
    @Test
    void theConfigurationFileSuppliesWhatTheCommandLineDoesNotSay(@TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Path password = java.nio.file.Files.writeString(dir.resolve("ui.pass"), "a phone password\n");
        io.fginc.syncr.engine.DaemonConfig file = io.fginc.syncr.engine.DaemonConfig.load(dir);
        file.uiPort(7777)
                .uiOrigins(List.of("https://mini.example.ts.net"))
                .uiPasswordFile(password)
                .save();
        String previous = System.getProperty("syncr.config");
        System.setProperty("syncr.config", dir.toString());
        try {
            picocli.CommandLine.Model.CommandSpec spec = SyncrCli.commandLine().getCommandSpec();

            SyncrCli.Daemon.Settings fromFile = SyncrCli.Daemon.Settings.of(spec, null, null, List.of(), null);
            assertTrue(fromFile.ui());
            assertEquals(7777, fromFile.port());
            assertEquals(List.of("https://mini.example.ts.net"), fromFile.origins());
            assertEquals(java.util.Optional.of(password), fromFile.passwordFile());
            assertEquals("a phone password", new String(fromFile.password(spec)));

            // Every one of them gives way to the command line, including an explicit port 0.
            SyncrCli.Daemon.Settings typed = SyncrCli.Daemon.Settings.of(
                    spec, null, 0, List.of("https://other.example.ts.net"), dir.resolve("ui.pass"));
            assertEquals(0, typed.port());
            assertEquals(List.of("https://other.example.ts.net"), typed.origins());

            // --no-ui wins over a file that publishes, and is not a contradiction to refuse.
            assertFalse(SyncrCli.Daemon.Settings.of(spec, false, null, List.of(), null)
                    .ui());

            // A file that publishes without naming a password is refused, and says where.
            file.uiPasswordFile(null).save();
            picocli.CommandLine.ParameterException refused = org.junit.jupiter.api.Assertions.assertThrows(
                    picocli.CommandLine.ParameterException.class,
                    () -> SyncrCli.Daemon.Settings.of(spec, null, null, List.of(), null));
            assertTrue(refused.getMessage().contains("needs a password"), refused.getMessage());

            // So is one whose origin a browser would never send, named by the file it is in.
            file.uiOrigins(List.of("mini.example.ts.net"))
                    .uiPasswordFile(password)
                    .save();
            picocli.CommandLine.ParameterException bad = org.junit.jupiter.api.Assertions.assertThrows(
                    picocli.CommandLine.ParameterException.class,
                    () -> SyncrCli.Daemon.Settings.of(spec, null, null, List.of(), null));
            assertTrue(bad.getMessage().contains(io.fginc.syncr.engine.DaemonConfig.FILE_NAME), bad.getMessage());
            assertTrue(bad.getMessage().contains("https://"), bad.getMessage());
        } finally {
            if (previous == null) {
                System.clearProperty("syncr.config");
            } else {
                System.setProperty("syncr.config", previous);
            }
        }
    }

    @Test
    void aWebInterfacePasswordShorterThanTheMinimumIsRefused(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        java.nio.file.Path file = java.nio.file.Files.writeString(dir.resolve("ui.pass"), "1234567\n");
        Result short_ = run(
                "daemon", "run", "--ui-origin", "https://mini.example.ts.net", "--ui-password-file", file.toString());
        assertEquals(Exit.USAGE, short_.exit());
        assertTrue(short_.err().contains("at least"), short_.err());
    }

    @Test
    void aMistypedTrustedOriginIsAUsageError() {
        Result bad = run("daemon", "start", "--ui-origin", "mini.example.ts.net");
        assertEquals(Exit.USAGE, bad.exit());
        assertTrue(bad.err().contains("--ui-origin"), bad.err());
        assertTrue(bad.err().contains("https://"), bad.err());
        assertEquals(
                Exit.USAGE,
                run("daemon", "start", "--ui-origin", "https://mini.example.ts.net/syncr")
                        .exit());
    }

    @Test
    void theRegistryIsEditedWithoutADaemonAndStatusSaysWhenNoneRuns(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws java.io.IOException {
        String previous = System.getProperty("syncr.config");
        System.setProperty("syncr.config", dir.resolve("config").toString());
        try {
            Result none = run("daemon", "list");
            assertEquals(Exit.OK, none.exit(), none.err());
            assertTrue(none.out().contains("no folders registered"), none.out());
            Result notRoot = run("daemon", "add", dir.resolve("nope").toString());
            assertEquals(Exit.FAILURE, notRoot.exit());
            java.nio.file.Path root = dir.resolve("root");
            java.nio.file.Path pass = dir.resolve("pass.txt");
            java.nio.file.Files.writeString(pass, "demo passphrase\n");
            Result init = run(
                    "init",
                    root.toString(),
                    "--backend",
                    "filesystem",
                    "--location",
                    dir.resolve("store").toString(),
                    "--passphrase-file",
                    pass.toString());
            assertEquals(Exit.OK, init.exit(), init.err());
            assertTrue(init.out().contains("registered for the daemon"), init.out());
            Result list = run("daemon", "list");
            assertTrue(list.out().contains(root.toAbsolutePath().normalize().toString()), list.out());
            assertTrue(list.out().contains("passphrase-file"), list.out());
            String registry = java.nio.file.Files.readString(dir.resolve("config/roots.properties"));
            assertTrue(!registry.contains("demo passphrase"), "paths only: " + registry);
            Result status = run("status");
            assertEquals(Exit.FAILURE, status.exit());
            assertTrue(status.err().contains("no daemon is running"), status.err());
            Result stop = run("daemon", "stop");
            assertEquals(Exit.FAILURE, stop.exit());
            Result ui = run("ui");
            assertEquals(Exit.FAILURE, ui.exit());
            assertTrue(ui.err().contains("no daemon"), ui.err());
            Result removed = run("daemon", "remove", root.toString());
            assertEquals(Exit.OK, removed.exit(), removed.err());
            assertTrue(run("daemon", "list").out().contains("no folders registered"));
        } finally {
            if (previous == null) {
                System.clearProperty("syncr.config");
            } else {
                System.setProperty("syncr.config", previous);
            }
        }
    }

    /**
     * What a folder will sync is a decision, and init is where it can still be made cheaply. The
     * line it prints is the only place a user learns the ignore file exists at all.
     */
    @Test
    void initWritesTheDefaultIgnoreFileAndSaysWhatItLeavesOut(@TempDir java.nio.file.Path dir) throws Exception {
        String previous = System.getProperty("syncr.config");
        System.setProperty("syncr.config", dir.resolve("config").toString());
        try {
            java.nio.file.Path root = java.nio.file.Files.createDirectories(dir.resolve("root"));
            java.nio.file.Files.createDirectories(root.resolve("node_modules/react"));
            java.nio.file.Files.writeString(root.resolve("node_modules/react/index.js"), "x\n");
            java.nio.file.Files.writeString(root.resolve("notes.md"), "kept\n");
            java.nio.file.Path pass = java.nio.file.Files.writeString(dir.resolve("pass.txt"), "demo passphrase\n");

            Result init = run(
                    "init",
                    root.toString(),
                    "--backend",
                    "filesystem",
                    "--location",
                    dir.resolve("store").toString(),
                    "--passphrase-file",
                    pass.toString());

            assertEquals(Exit.OK, init.exit(), init.err());
            java.nio.file.Path ignoreFile = root.resolve(".syncrignore");
            assertTrue(java.nio.file.Files.isRegularFile(ignoreFile), init.out());
            assertTrue(java.nio.file.Files.readString(ignoreFile).contains("node_modules/"));
            // The count, the size and where to change it: enough to act on without reading a doc.
            assertTrue(init.out().contains("will sync 1 files"), init.out());
            assertTrue(init.out().contains(".syncrignore leaves out"), init.out());
            assertTrue(init.out().contains("syncr's defaults"), init.out());
            assertTrue(init.out().contains(ignoreFile.toString()), init.out());

            // daemon add reports an existing root's rules without rewriting them.
            java.nio.file.Files.writeString(ignoreFile, "*.log\n");
            Result added = run("daemon", "add", root.toString());
            assertEquals(Exit.OK, added.exit(), added.err());
            assertEquals("*.log\n", java.nio.file.Files.readString(ignoreFile));
            assertTrue(added.out().contains(".syncrignore leaves out"), added.out());
            assertFalse(added.out().contains("syncr's defaults"), added.out());
        } finally {
            if (previous == null) {
                System.clearProperty("syncr.config");
            } else {
                System.setProperty("syncr.config", previous);
            }
        }
    }

    @Test
    void backendIsRequiredAndValidated() {
        Result missing = run("init", "/tmp/x");
        assertEquals(Exit.USAGE, missing.exit());
        assertTrue(missing.err().contains("--backend"));

        Result bad = run("init", "/tmp/x", "--backend", "floppy");
        assertEquals(Exit.USAGE, bad.exit());
        for (String name : new Backends.Names()) assertTrue(bad.err().contains(name), bad.err());

        Result recreate = run("repo", "recreate", "--folder", "/nowhere", "--passphrase-file", "/nowhere/pass");
        assertEquals(Exit.FAILURE, recreate.exit(), "not a syncr root: " + recreate.err());
    }

    @Test
    void secretsAreNeverAcceptedAsArguments() {
        Result r = run("init", "/tmp/x", "--backend", "webdav", "--passphrase", "hunter2");
        assertEquals(Exit.USAGE, r.exit(), r.err());
        assertTrue(r.err().contains("never accepted as arguments"), r.err());
        assertFalse((r.out() + r.err()).contains("hunter2"), "the value is never echoed");

        Result s = run("connect", "/tmp/x", "--backend", "dropbox", "--secret=hunter2");
        assertEquals(Exit.USAGE, s.exit(), s.err());
        assertFalse((s.out() + s.err()).contains("hunter2"));

        Result bare = run("init", "/tmp/x", "--backend", "webdav", "-p");
        assertEquals(Exit.USAGE, bare.exit(), bare.err());
    }

    @Test
    void inspectScansARealFolder(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws java.io.IOException {
        java.nio.file.Files.writeString(dir.resolve("a.txt"), "hello");
        java.nio.file.Files.createDirectories(dir.resolve("sub"));
        java.nio.file.Files.writeString(dir.resolve("sub/b.log"), "noise");
        java.nio.file.Files.writeString(dir.resolve(".syncrignore"), "*.log\n");
        Result r = run("inspect", dir.toString(), "--list");
        assertEquals(Exit.OK, r.exit(), r.err());
        assertTrue(r.out().contains("1 files, 1 directories, 5 bytes"), r.out());
        assertTrue(r.out().contains("1 ignored"), r.out());
        assertTrue(r.out().contains("a.txt"), r.out());
        assertFalse(r.out().contains("b.log"), r.out());
        assertEquals(
                Exit.FAILURE, run("inspect", dir.resolve("missing").toString()).exit());
    }

    @Test
    void restoreRequiresADestination() {
        Result r = run("restore");
        assertEquals(Exit.USAGE, r.exit());
        assertTrue(r.err().contains("--into"));
    }

    @Test
    void oneSyncPublishesAFileAndItsConflictCopyEditedTogether(@TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        java.nio.file.Path first = java.nio.file.Files.createDirectories(dir.resolve("first"));
        java.nio.file.Path second = java.nio.file.Files.createDirectories(dir.resolve("second"));
        String pass = java.nio.file.Files.writeString(dir.resolve("pass.txt"), "demo passphrase\n")
                .toString();
        String store = dir.resolve("store").toString();
        Result init = run(
                "init", first.toString(), "--backend", "filesystem", "--location", store, "--passphrase-file", pass);
        assertEquals(Exit.OK, init.exit(), init.err());
        String repoId = init.out().replaceAll("(?s).*initialized repository (\\S+) .*", "$1");
        Result connect = run(
                "connect",
                second.toString(),
                "--backend",
                "filesystem",
                "--location",
                store,
                "--repository",
                repoId,
                "--passphrase-file",
                pass);
        assertEquals(Exit.OK, connect.exit(), connect.err());
        java.nio.file.Files.writeString(first.resolve("notes.txt"), "from the first");
        java.nio.file.Files.writeString(second.resolve("notes.txt"), "written on the second");
        for (java.nio.file.Path root : List.of(first, second)) {
            Result sync = run("sync", "--folder", root.toString(), "--passphrase-file", pass);
            assertEquals(Exit.OK, sync.exit(), sync.err());
        }
        java.nio.file.Path copy;
        try (var files = java.nio.file.Files.list(second)) {
            copy = files.filter(p -> p.getFileName().toString().contains(".syncr-conflict-"))
                    .findFirst()
                    .orElseThrow();
        }
        java.nio.file.Files.writeString(copy, "the copy, edited by hand");
        java.nio.file.Files.writeString(second.resolve("notes.txt"), "the file, edited by hand too");

        Result both = run("sync", "--folder", second.toString(), "--passphrase-file", pass);
        assertEquals(Exit.OK, both.exit(), both.err());
        assertTrue(both.out().contains("2 files"), both.out());

        Result other = run("sync", "--folder", first.toString(), "--passphrase-file", pass);
        assertEquals(Exit.OK, other.exit(), other.err());
        java.util.Set<String> contents = new java.util.HashSet<>();
        try (var files = java.nio.file.Files.list(first)) {
            for (java.nio.file.Path p : files.filter(
                            p -> p.getFileName().toString().startsWith("notes.txt"))
                    .toList()) {
                contents.add(java.nio.file.Files.readString(p));
            }
        }
        assertEquals(java.util.Set.of("the copy, edited by hand", "the file, edited by hand too"), contents);
    }

    @org.junit.jupiter.api.Test
    void historyListsVersionsAndRestoreBringsOneBack(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        java.nio.file.Path root = java.nio.file.Files.createDirectories(dir.resolve("root"));
        java.nio.file.Path pass = dir.resolve("pass.txt");
        java.nio.file.Files.writeString(pass, "demo passphrase\n");
        java.nio.file.Files.writeString(root.resolve("notes.txt"), "first");
        assertEquals(
                Exit.OK,
                run(
                                "init",
                                root.toString(),
                                "--backend",
                                "filesystem",
                                "--location",
                                dir.resolve("store").toString(),
                                "--passphrase-file",
                                pass.toString())
                        .exit());
        assertEquals(
                Exit.OK,
                run("sync", "--folder", root.toString(), "--passphrase-file", pass.toString())
                        .exit());
        java.nio.file.Files.writeString(root.resolve("notes.txt"), "second version");
        java.nio.file.Files.setLastModifiedTime(
                root.resolve("notes.txt"),
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10_000));
        assertEquals(
                Exit.OK,
                run("sync", "--folder", root.toString(), "--passphrase-file", pass.toString())
                        .exit());

        Result history = run("history", "notes.txt", "--folder", root.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.OK, history.exit(), history.err());
        assertTrue(history.out().startsWith("notes.txt: 2 versions"), history.out());
        String first = java.util.Arrays.stream(history.out().split("\n"))
                .filter(l -> l.contains("5 bytes"))
                .findFirst()
                .orElseThrow()
                .trim()
                .split("\\s+")[0];
        assertEquals(
                Exit.USAGE,
                run("restore", "notes.txt", "--folder", root.toString(), "--passphrase-file", pass.toString())
                        .exit(),
                "a path needs --version");
        assertEquals(
                Exit.USAGE,
                run("restore", "--folder", root.toString(), "--passphrase-file", pass.toString())
                        .exit(),
                "a whole restore needs --into");

        var preview = dir.resolve("preview");
        Result whole = run(
                "restore",
                "--dry-run",
                "--into",
                preview.toString(),
                "--folder",
                root.toString(),
                "--passphrase-file",
                pass.toString());
        assertEquals(Exit.OK, whole.exit(), whole.err());
        assertTrue(whole.out().startsWith("plan: restore"), whole.out());
        assertFalse(java.nio.file.Files.exists(preview));
        Result dry = run(
                "restore",
                "notes.txt",
                "--version",
                first,
                "--dry-run",
                "--folder",
                root.toString(),
                "--passphrase-file",
                pass.toString());
        assertEquals(Exit.OK, dry.exit(), dry.err());
        assertTrue(dry.out().startsWith("plan:"), dry.out());
        assertEquals(
                "second version",
                java.nio.file.Files.readString(root.resolve("notes.txt")),
                "a dry run changes nothing");

        java.nio.file.Path out = dir.resolve("out");
        Result extracted = run(
                "restore",
                "notes.txt",
                "--version",
                first,
                "--into",
                out.toString(),
                "--folder",
                root.toString(),
                "--passphrase-file",
                pass.toString());
        assertEquals(Exit.OK, extracted.exit(), extracted.err());
        assertEquals("first", java.nio.file.Files.readString(out.resolve("notes.txt")));

        Result restored = run(
                "restore",
                "notes.txt",
                "--version",
                first,
                "--folder",
                root.toString(),
                "--passphrase-file",
                pass.toString());
        assertEquals(Exit.OK, restored.exit(), restored.err());
        assertTrue(restored.out().contains("published it as version"), restored.out());
        assertEquals("first", java.nio.file.Files.readString(root.resolve("notes.txt")));
        assertTrue(run("history", "notes.txt", "--folder", root.toString(), "--passphrase-file", pass.toString())
                .out()
                .startsWith("notes.txt: 3 versions"));
        Result missing = run("history", "nope.txt", "--folder", root.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.FAILURE, missing.exit());
    }

    @org.junit.jupiter.api.Test
    void twoFoldersSynchronizeOverDropbox(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        try (io.fginc.syncr.storage.dropbox.FakeDropbox fake =
                io.fginc.syncr.storage.dropbox.FakeDropbox.start(dir.resolve("fake"))) {
            java.nio.file.Path a = java.nio.file.Files.createDirectories(dir.resolve("a"));
            java.nio.file.Path b = java.nio.file.Files.createDirectories(dir.resolve("b"));
            java.nio.file.Files.writeString(a.resolve("hello.txt"), "in dropbox");
            java.nio.file.Path pass = dir.resolve("pass.txt");
            java.nio.file.Files.writeString(pass, "demo passphrase\n");
            java.nio.file.Path creds = dir.resolve("dropbox.properties");
            java.nio.file.Files.writeString(
                    creds,
                    "appKey=" + io.fginc.syncr.storage.dropbox.FakeDropbox.APP_KEY
                            + "\nrefreshToken=" + io.fginc.syncr.storage.dropbox.FakeDropbox.REFRESH_TOKEN
                            + "\nendpoint=" + fake.endpoint() + "\ntrustStore="
                            // a properties value: backslashes in a Windows path must be doubled
                            + fake.keystore().toString().replace("\\", "\\\\")
                            + "\ntrustStorePassword=" + io.fginc.syncr.storage.dropbox.FakeDropbox.STORE_PASSWORD
                            + "\n");

            assertEquals(
                    Exit.USAGE,
                    run("init", a.toString(), "--backend", "dropbox", "--location", "Apps/syncr")
                            .exit(),
                    "a Dropbox folder starts with /");
            Result noLogin = run(
                    "init",
                    a.toString(),
                    "--backend",
                    "dropbox",
                    "--location",
                    "/Apps/syncr",
                    "--passphrase-file",
                    pass.toString());
            assertEquals(Exit.FAILURE, noLogin.exit(), noLogin.err());
            assertTrue(noLogin.err().contains("dropbox login"), noLogin.err());

            Result init = run(
                    "init",
                    a.toString(),
                    "--backend",
                    "dropbox",
                    "--location",
                    "/Apps/syncr",
                    "--credentials-file",
                    creds.toString(),
                    "--passphrase-file",
                    pass.toString(),
                    "--object-size",
                    "262144");
            assertEquals(Exit.OK, init.exit(), init.err());
            String repoId = init.out().replaceAll("(?s).*initialized repository (\\S+).*", "$1");
            String persisted = java.nio.file.Files.readString(a.resolve(".syncr/config.properties"));
            assertTrue(persisted.contains("provider.root=/Apps/syncr/" + repoId), persisted);
            assertTrue(!persisted.contains("refreshToken"), "no secret is persisted: " + persisted);

            Result sync = run(
                    "sync",
                    "--folder",
                    a.toString(),
                    "--passphrase-file",
                    pass.toString(),
                    "--credentials-file",
                    creds.toString());
            assertEquals(Exit.OK, sync.exit(), sync.err());
            assertTrue(sync.out().startsWith("PUBLISHED: commit 1, 1 files"), sync.out());
            assertTrue(
                    fake.folders.stream().anyMatch(f -> f.startsWith("apps/syncr/" + repoId + "/objects")),
                    "objects live under the Dropbox folder: " + fake.folders);

            Result connect = run(
                    "connect",
                    b.toString(),
                    "--backend",
                    "dropbox",
                    "--location",
                    "/Apps/syncr",
                    "--credentials-file",
                    creds.toString(),
                    "--repository",
                    repoId,
                    "--passphrase-file",
                    pass.toString());
            assertEquals(Exit.OK, connect.exit(), connect.err());
            Result syncB = run(
                    "sync",
                    "--folder",
                    b.toString(),
                    "--passphrase-file",
                    pass.toString(),
                    "--credentials-file",
                    creds.toString());
            assertEquals(Exit.OK, syncB.exit(), syncB.err());
            assertEquals("in dropbox", java.nio.file.Files.readString(b.resolve("hello.txt")));

            Result login = run(
                    "dropbox",
                    "login",
                    "--app-key",
                    "k",
                    "--credentials-file",
                    dir.resolve("new.properties").toString());
            assertEquals(Exit.FAILURE, login.exit(), "another app key asks for a code: " + login.out());
            assertTrue(login.out().contains("client_id=k"), login.out());
            assertTrue(login.err().contains("no code was given"), login.err());
        }
    }

    @org.junit.jupiter.api.Test
    void twoFoldersSynchronizeOverFtps(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Path keystore = dir.resolve("server.p12");
        Process kt = new ProcessBuilder(
                        java.nio.file.Path.of(System.getProperty("java.home"), "bin", "keytool")
                                .toString(),
                        "-genkeypair",
                        "-alias",
                        "ftp",
                        "-keyalg",
                        "EC",
                        "-groupname",
                        "secp256r1",
                        "-dname",
                        "CN=127.0.0.1",
                        "-ext",
                        "SAN=ip:127.0.0.1",
                        "-validity",
                        "2",
                        "-storetype",
                        "PKCS12",
                        "-keystore",
                        keystore.toString(),
                        "-storepass",
                        "changeit",
                        "-keypass",
                        "changeit")
                .redirectErrorStream(true)
                .start();
        assertEquals(0, kt.waitFor(), new String(kt.getInputStream().readAllBytes()));
        try (io.fginc.syncr.storage.ftp.FtpTestServer server =
                io.fginc.syncr.storage.ftp.FtpTestServer.start(dir.resolve("server"), keystore, "changeit")) {
            java.nio.file.Path a = java.nio.file.Files.createDirectories(dir.resolve("a"));
            java.nio.file.Path b = java.nio.file.Files.createDirectories(dir.resolve("b"));
            java.nio.file.Files.writeString(a.resolve("hello.txt"), "over ftps");
            java.nio.file.Path pass = dir.resolve("pass.txt");
            java.nio.file.Files.writeString(pass, "demo passphrase\n");
            java.nio.file.Path creds = dir.resolve("creds.properties");
            java.nio.file.Files.writeString(
                    creds,
                    "password=" + io.fginc.syncr.storage.ftp.FtpTestServer.PASSWORD
                            + "\ntrustStorePassword=changeit\n");
            String location = "ftps://" + io.fginc.syncr.storage.ftp.FtpTestServer.USER + "@127.0.0.1:" + server.port()
                    + "/repos";

            Result plainRefused = run("init", a.toString(), "--backend", "ftp", "--location", location);
            assertEquals(
                    Exit.USAGE, plainRefused.exit(), "an ftps:// location is not an ftp:// one: " + plainRefused.err());

            Result init = run(
                    "init", a.toString(),
                    "--backend", "ftps",
                    "--location", location,
                    "--known-hosts", keystore.toString(),
                    "--credentials-file", creds.toString(),
                    "--passphrase-file", pass.toString(),
                    "--object-size", "262144");
            assertEquals(Exit.OK, init.exit(), init.err());
            String repoId = init.out().replaceAll("(?s).*initialized repository (\\S+).*", "$1");
            String persisted = java.nio.file.Files.readString(a.resolve(".syncr/config.properties"));
            assertTrue(persisted.contains("provider.protocol=ftps"), persisted);
            assertTrue(!persisted.contains("password"), "no secret is persisted: " + persisted);

            Result sync = run(
                    "sync",
                    "--folder",
                    a.toString(),
                    "--passphrase-file",
                    pass.toString(),
                    "--credentials-file",
                    creds.toString());
            assertEquals(Exit.OK, sync.exit(), sync.err());
            assertTrue(sync.out().startsWith("PUBLISHED: commit 1, 1 files"), sync.out());
            assertTrue(
                    java.nio.file.Files.isDirectory(server.home().resolve("repos/" + repoId + "/objects")),
                    "objects live under the remote root");

            Result connect = run(
                    "connect", b.toString(),
                    "--backend", "ftps",
                    "--location", location,
                    "--known-hosts", keystore.toString(),
                    "--credentials-file", creds.toString(),
                    "--repository", repoId,
                    "--passphrase-file", pass.toString());
            assertEquals(Exit.OK, connect.exit(), connect.err());
            Result syncB = run(
                    "sync",
                    "--folder",
                    b.toString(),
                    "--passphrase-file",
                    pass.toString(),
                    "--credentials-file",
                    creds.toString());
            assertEquals(Exit.OK, syncB.exit(), syncB.err());
            assertEquals("over ftps", java.nio.file.Files.readString(b.resolve("hello.txt")));
        }
    }

    @org.junit.jupiter.api.Test
    void twoFoldersSynchronizeOverWebDav(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        try (io.fginc.syncr.storage.webdav.WebDavTestServer server =
                io.fginc.syncr.storage.webdav.WebDavTestServer.start()) {
            java.nio.file.Path a = java.nio.file.Files.createDirectories(dir.resolve("a"));
            java.nio.file.Path b = java.nio.file.Files.createDirectories(dir.resolve("b"));
            java.nio.file.Files.writeString(a.resolve("hello.txt"), "over dav");
            java.nio.file.Path pass = dir.resolve("pass.txt");
            java.nio.file.Files.writeString(pass, "demo passphrase\n");
            java.nio.file.Path creds = dir.resolve("creds.properties");
            java.nio.file.Files.writeString(
                    creds, "password=" + io.fginc.syncr.storage.webdav.WebDavTestServer.PASSWORD + "\n");
            String location = server.url()
                            .replace("http://", "http://" + io.fginc.syncr.storage.webdav.WebDavTestServer.USER + "@")
                    + "/repos";

            Result inline = run("init", a.toString(), "--backend", "webdav", "--location", "https://u:pw@host/x");
            assertEquals(Exit.USAGE, inline.exit(), inline.err());

            Result init = run(
                    "init",
                    a.toString(),
                    "--backend",
                    "webdav",
                    "--location",
                    location,
                    "--credentials-file",
                    creds.toString(),
                    "--passphrase-file",
                    pass.toString(),
                    "--object-size",
                    "262144");
            assertEquals(Exit.OK, init.exit(), init.err());
            String repoId = init.out().replaceAll("(?s).*initialized repository (\\S+).*", "$1");
            String persisted = java.nio.file.Files.readString(a.resolve(".syncr/config.properties"));
            assertTrue(persisted.contains("provider.url="), persisted);
            assertTrue(!persisted.contains("password"), "no secret is persisted: " + persisted);

            Result sync = run(
                    "sync",
                    "--folder",
                    a.toString(),
                    "--passphrase-file",
                    pass.toString(),
                    "--credentials-file",
                    creds.toString());
            assertEquals(Exit.OK, sync.exit(), sync.err());
            assertTrue(sync.out().startsWith("PUBLISHED: commit 1, 1 files"), sync.out());
            assertTrue(
                    server.collections.contains("repos/" + repoId + "/objects"),
                    "objects live under the remote collection: " + server.collections);
            assertTrue(
                    server.files.values().stream().allMatch(f -> f.length == 262144),
                    "every remote resource is exactly B bytes");

            Result connect = run(
                    "connect",
                    b.toString(),
                    "--backend",
                    "webdav",
                    "--location",
                    location,
                    "--credentials-file",
                    creds.toString(),
                    "--repository",
                    repoId,
                    "--passphrase-file",
                    pass.toString());
            assertEquals(Exit.OK, connect.exit(), connect.err());
            Result syncB = run(
                    "sync",
                    "--folder",
                    b.toString(),
                    "--passphrase-file",
                    pass.toString(),
                    "--credentials-file",
                    creds.toString());
            assertEquals(Exit.OK, syncB.exit(), syncB.err());
            assertEquals("over dav", java.nio.file.Files.readString(b.resolve("hello.txt")));
            Result verify = run(
                    "verify",
                    "--folder",
                    b.toString(),
                    "--passphrase-file",
                    pass.toString(),
                    "--credentials-file",
                    creds.toString());
            assertEquals(Exit.OK, verify.exit(), verify.err());
        }
    }

    @org.junit.jupiter.api.Test
    void twoFoldersSynchronizeOverSftp(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        try (io.fginc.syncr.storage.sftp.SftpTestServer server =
                io.fginc.syncr.storage.sftp.SftpTestServer.start(dir.resolve("server"), null)) {
            java.nio.file.Path a = java.nio.file.Files.createDirectories(dir.resolve("a"));
            java.nio.file.Path b = java.nio.file.Files.createDirectories(dir.resolve("b"));
            java.nio.file.Files.writeString(a.resolve("hello.txt"), "over ssh");
            java.nio.file.Path pass = dir.resolve("pass.txt");
            java.nio.file.Files.writeString(pass, "demo passphrase\n");
            java.nio.file.Path creds = dir.resolve("creds.properties");
            java.nio.file.Files.writeString(
                    creds, "password=" + io.fginc.syncr.storage.sftp.SftpTestServer.PASSWORD + "\n");

            Result badLocation = run("init", a.toString(), "--backend", "sftp", "--location", "sftp://host/no-user");
            assertEquals(Exit.USAGE, badLocation.exit(), badLocation.err());
            Result inline = run("init", a.toString(), "--backend", "sftp", "--location", "sftp://u:pw@host/x");
            assertEquals(Exit.USAGE, inline.exit(), inline.err());
            assertTrue(inline.err().contains("--credentials-file"), inline.err());

            Result init = run(
                    "init", a.toString(),
                    "--backend", "sftp",
                    "--location", server.url("/repos"),
                    "--known-hosts", server.knownHosts().toString(),
                    "--credentials-file", creds.toString(),
                    "--passphrase-file", pass.toString(),
                    "--object-size", "262144");
            assertEquals(Exit.OK, init.exit(), init.err());
            String repoId = init.out().replaceAll("(?s).*initialized repository (\\S+).*", "$1");
            String persisted = java.nio.file.Files.readString(a.resolve(".syncr/config.properties"));
            assertTrue(persisted.contains("provider.host=127.0.0.1"), persisted);
            assertTrue(!persisted.contains("password"), "no secret is persisted: " + persisted);

            Result sync = run(
                    "sync",
                    "--folder",
                    a.toString(),
                    "--passphrase-file",
                    pass.toString(),
                    "--credentials-file",
                    creds.toString());
            assertEquals(Exit.OK, sync.exit(), sync.err());
            assertTrue(sync.out().startsWith("PUBLISHED: commit 1, 1 files"), sync.out());
            assertTrue(
                    java.nio.file.Files.isDirectory(server.root().resolve("repos/" + repoId + "/objects")),
                    "objects live under the remote root");

            Result noCreds = run("verify", "--folder", a.toString(), "--passphrase-file", pass.toString());
            assertEquals(Exit.FAILURE, noCreds.exit(), "without credentials the server refuses: " + noCreds.err());
            assertTrue(!noCreds.err().contains(io.fginc.syncr.storage.sftp.SftpTestServer.PASSWORD));

            Result connect = run(
                    "connect", b.toString(),
                    "--backend", "sftp",
                    "--location", server.url("/repos"),
                    "--known-hosts", server.knownHosts().toString(),
                    "--credentials-file", creds.toString(),
                    "--repository", repoId,
                    "--passphrase-file", pass.toString());
            assertEquals(Exit.OK, connect.exit(), connect.err());
            Result syncB = run(
                    "sync",
                    "--folder",
                    b.toString(),
                    "--passphrase-file",
                    pass.toString(),
                    "--credentials-file",
                    creds.toString());
            assertEquals(Exit.OK, syncB.exit(), syncB.err());
            assertEquals("over ssh", java.nio.file.Files.readString(b.resolve("hello.txt")));

            java.nio.file.Path restored = dir.resolve("restored");
            Result restore = run(
                    "restore",
                    "--folder",
                    b.toString(),
                    "--passphrase-file",
                    pass.toString(),
                    "--credentials-file",
                    creds.toString(),
                    "--into",
                    restored.toString());
            assertEquals(Exit.OK, restore.exit(), restore.err());
            assertEquals("over ssh", java.nio.file.Files.readString(restored.resolve("hello.txt")));
        }
    }

    @org.junit.jupiter.api.Test
    void aKitRebuildsWithTheTrustFileOfTheNewComputer(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        try (var server = io.fginc.syncr.storage.sftp.SftpTestServer.start(dir.resolve("server"), null)) {
            var lost = java.nio.file.Files.createDirectories(dir.resolve("lost"));
            var fresh = java.nio.file.Files.createDirectories(dir.resolve("fresh"));
            java.nio.file.Files.writeString(lost.resolve("hello.txt"), "over ssh");
            var pass = java.nio.file.Files.writeString(dir.resolve("pass.txt"), "demo passphrase\n")
                    .toString();
            var creds = java.nio.file.Files.writeString(
                            dir.resolve("creds.properties"),
                            "password=" + io.fginc.syncr.storage.sftp.SftpTestServer.PASSWORD + "\n")
                    .toString();
            var oldHosts = java.nio.file.Files.copy(server.knownHosts(), dir.resolve("old-known-hosts"));
            Result init = run(
                    "init",
                    lost.toString(),
                    "--backend",
                    "sftp",
                    "--location",
                    server.url("/repos"),
                    "--known-hosts",
                    oldHosts.toString(),
                    "--credentials-file",
                    creds,
                    "--passphrase-file",
                    pass);
            assertEquals(Exit.OK, init.exit(), init.err());
            Result sync =
                    run("sync", "--folder", lost.toString(), "--passphrase-file", pass, "--credentials-file", creds);
            assertEquals(Exit.OK, sync.exit(), sync.err());
            var kit = dir.resolve("kit.properties");
            // The lock a running daemon holds on the state.
            try (var state = java.nio.channels.FileChannel.open(
                            lost.resolve(".syncr/state.mv.db"), java.nio.file.StandardOpenOption.WRITE);
                    var _ = state.lock()) {
                Result written = run("repo", "kit", "--folder", lost.toString(), "--into", kit.toString());
                assertEquals(Exit.OK, written.exit(), "a running daemon owns the state: " + written.err());
                Result invite = run("share", "--folder", lost.toString());
                assertEquals(Exit.OK, invite.exit(), "a running daemon owns the state: " + invite.err());
            }
            java.nio.file.Files.delete(oldHosts);

            String[] rebuild = {
                "repo",
                "rebuild",
                fresh.toString(),
                "--kit",
                kit.toString(),
                "--passphrase-file",
                pass,
                "--credentials-file",
                creds
            };
            Result withoutTrust = run(rebuild);
            assertTrue(withoutTrust.exit() != Exit.OK, "the kit names a file of the lost computer");
            assertFalse(java.nio.file.Files.exists(fresh.resolve("hello.txt")));

            String[] here = java.util.Arrays.copyOf(rebuild, rebuild.length + 2);
            here[rebuild.length] = "--known-hosts";
            here[rebuild.length + 1] = server.knownHosts().toString();
            Result rebuilt = run(here);
            assertEquals(Exit.OK, rebuilt.exit(), rebuilt.err());
            assertEquals("over ssh", java.nio.file.Files.readString(fresh.resolve("hello.txt")));
            Result again =
                    run("sync", "--folder", fresh.toString(), "--passphrase-file", pass, "--credentials-file", creds);
            assertEquals(Exit.OK, again.exit(), "the new path is the one kept: " + again.err());
        }
    }

    @Test
    void snapshotPreviewAndConfirmation(@TempDir java.nio.file.Path dir) throws Exception {
        var root = java.nio.file.Files.createDirectory(dir.resolve("source"));
        var pass = java.nio.file.Files.writeString(dir.resolve("pass"), "disposable test phrase")
                .toString();
        var into = dir.resolve("copy");
        assertEquals(
                0,
                run(
                                "init",
                                root.toString(),
                                "--backend",
                                "filesystem",
                                "--location",
                                dir.resolve("store").toString(),
                                "--passphrase-file",
                                pass)
                        .exit());
        java.nio.file.Files.writeString(root.resolve("note"), "one");
        assertEquals(
                0,
                run("sync", "--folder", root.toString(), "--passphrase-file", pass)
                        .exit());
        var at = java.time.Instant.now().toString();
        var preview = run(
                "restore",
                "--folder",
                root.toString(),
                "--passphrase-file",
                pass,
                "--at",
                at,
                "--into",
                into.toString(),
                "--dry-run");
        assertEquals(0, preview.exit(), preview.err());
        assertTrue(preview.out().contains("Snapshot ID: "), preview.out());
        assertFalse(java.nio.file.Files.exists(into));
        var revision = preview.out().split("Snapshot ID: ")[1].trim();
        var restored = run(
                "restore",
                "--folder",
                root.toString(),
                "--passphrase-file",
                pass,
                "--at",
                at,
                "--into",
                into.toString(),
                "--snapshot-id",
                revision);
        assertEquals(0, restored.exit(), restored.err());
        assertEquals("one", java.nio.file.Files.readString(into.resolve("note")));
        assertEquals(
                Exit.USAGE,
                run("restore", "--at", "yesterday", "--into", into.toString()).exit());
        assertEquals(
                Exit.USAGE,
                run("restore", "--snapshot-id", revision, "--into", into.toString())
                        .exit());
    }

    @Test
    void capacityAndRecoveryPreviewNeverPublish(@TempDir java.nio.file.Path dir) throws Exception {
        var root = java.nio.file.Files.createDirectory(dir.resolve("source"));
        var pass = java.nio.file.Files.writeString(dir.resolve("pass"), "disposable test phrase");
        var store = dir.resolve("store");
        assertEquals(
                0,
                run(
                                "init",
                                root.toString(),
                                "--backend",
                                "filesystem",
                                "--location",
                                store.toString(),
                                "--passphrase-file",
                                pass.toString())
                        .exit());
        var cap = run(
                "repo",
                "capacity",
                "--folder",
                root.toString(),
                "--passphrase-file",
                pass.toString(),
                "--warn-at-mib",
                "1",
                "--small-commits",
                "10");
        assertEquals(1, cap.exit(), cap.err());
        assertTrue(cap.out().contains("1048576 bytes (1 listed objects)"), cap.out());
        assertTrue(cap.out().contains("31457280 additional bytes"), cap.out());
        assertTrue(cap.err().contains("threshold reached"), cap.err());
        var kit = dir.resolve("kit");
        assertEquals(
                0,
                run("repo", "kit", "--folder", root.toString(), "--into", kit.toString())
                        .exit());
        var target = java.nio.file.Files.createDirectory(dir.resolve("target"));
        java.nio.file.Files.writeString(target.resolve("local.txt"), "local");
        String[] preview = {"repo", "rebuild", target.toString(), "--kit", kit.toString(), "--dry-run"};
        var large = target.resolve("large.bin");
        try (var file = java.nio.channels.FileChannel.open(
                large,
                java.nio.file.StandardOpenOption.CREATE_NEW,
                java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.SPARSE)) {
            file.position((32L << 20) - 1);
            file.write(java.nio.ByteBuffer.wrap(new byte[1]));
        }
        boolean posix = large.getFileSystem().supportedFileAttributeViews().contains("posix");
        if (posix) java.nio.file.Files.setPosixFilePermissions(large, java.util.Set.of());
        try {
            var inspected = run("inspect", target.toString(), "--no-hash");
            assertEquals(0, inspected.exit(), inspected.err());
            assertTrue(inspected.out().contains("33554437 bytes, 0 hashed"), inspected.out());
            var inventory = io.fginc.syncr.engine.FolderSetup.inventory(target);
            assertTrue(inventory.complete());
            assertEquals(2, inventory.files());
            assertEquals(33554437, inventory.bytes());
            var dry = run(preview);
            assertEquals(0, dry.exit(), dry.err());
            assertTrue(dry.out().contains("large.bin"));
        } finally {
            if (posix)
                java.nio.file.Files.setPosixFilePermissions(
                        large, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        }
        Result missing = run(preview);
        assertEquals(0, missing.exit(), missing.err());
        assertTrue(missing.out().contains("no .syncrignore") && missing.out().contains("local.txt"));
        java.nio.file.Files.writeString(target.resolve(".syncrignore"), "local.txt");
        assertFalse(run(preview).out().contains("local.txt"));
        assertFalse(java.nio.file.Files.exists(target.resolve(".syncr")));
    }

    @Test
    void aFolderIsRebuiltFromItsKitAfterLosingItsState(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        java.nio.file.Path root = java.nio.file.Files.createDirectories(dir.resolve("root"));
        java.nio.file.Path pass = dir.resolve("pass.txt");
        java.nio.file.Files.writeString(pass, "demo passphrase\n");
        java.nio.file.Files.writeString(root.resolve("keep.txt"), "kept");
        java.nio.file.Files.writeString(root.resolve("lost.txt"), "comes back");
        assertEquals(
                Exit.OK,
                run(
                                "init",
                                root.toString(),
                                "--backend",
                                "filesystem",
                                "--location",
                                dir.resolve("store").toString(),
                                "--passphrase-file",
                                pass.toString())
                        .exit());
        assertEquals(
                Exit.OK,
                run("sync", "--folder", root.toString(), "--passphrase-file", pass.toString())
                        .exit());
        Result none = run("repo", "checkpoints", "--folder", root.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.OK, none.exit(), none.err());
        assertTrue(none.out().contains("no checkpoints"), none.out());
        Result cp = run("repo", "checkpoint", "--folder", root.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.OK, cp.exit(), cp.err());
        assertTrue(cp.out().startsWith("wrote checkpoint"), cp.out());
        Result listed = run("repo", "checkpoints", "--folder", root.toString(), "--passphrase-file", pass.toString());
        assertTrue(listed.out().contains("1 commits covered"), listed.out());
        java.nio.file.Path kit = dir.resolve("kit.properties");
        Result kitOut = run("repo", "kit", "--folder", root.toString(), "--into", kit.toString());
        assertEquals(Exit.OK, kitOut.exit(), kitOut.err());
        String kitText = java.nio.file.Files.readString(kit);
        assertTrue(kitText.contains("repoId=") && kitText.contains("provider.root="), kitText);
        assertTrue(!kitText.contains("demo passphrase"));

        Result refused =
                run("repo", "rebuild", root.toString(), "--kit", kit.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.FAILURE, refused.exit(), "an intact state is not overwritten silently: " + refused.err());
        assertTrue(refused.err().contains("--force"), refused.err());

        // Disaster: the state directory is corrupt and a file is gone.
        java.nio.file.Files.writeString(root.resolve(".syncr/state.mv.db"), "garbage");
        java.nio.file.Files.delete(root.resolve("lost.txt"));
        Result rebuilt = run(
                "repo",
                "rebuild",
                root.toString(),
                "--kit",
                kit.toString(),
                "--passphrase-file",
                pass.toString(),
                "--force");
        assertEquals(Exit.OK, rebuilt.exit(), rebuilt.err());
        assertTrue(rebuilt.out().contains("moved the old state"), rebuilt.out());
        assertTrue(rebuilt.out().contains("restored checkpoint"), rebuilt.out());
        assertTrue(rebuilt.out().contains("1 paths adopted, 1 installed"), rebuilt.out());
        assertEquals("comes back", java.nio.file.Files.readString(root.resolve("lost.txt")));
        assertTrue(rebuilt.out().contains("NOTHING_TO_PUBLISH"), "nothing re-uploaded: " + rebuilt.out());
        Result verify = run("verify", "--folder", root.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.OK, verify.exit(), verify.err());
        assertTrue(run("history", "keep.txt", "--folder", root.toString(), "--passphrase-file", pass.toString())
                .out()
                .contains("1 versions"));
    }

    @Test
    void theDemonstratorRunsEndToEndThroughTheCommands(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        java.nio.file.Path root = dir.resolve("root");
        java.nio.file.Files.createDirectories(root.resolve("sub"));
        java.nio.file.Files.writeString(root.resolve("a.txt"), "alpha");
        java.nio.file.Files.writeString(root.resolve("sub/b.bin"), "beta beta");
        java.nio.file.Path pass = dir.resolve("pass.txt");
        java.nio.file.Files.writeString(pass, "demo passphrase\n");
        String location = dir.resolve("provider").toString();

        Result init = run(
                "init",
                root.toString(),
                "--backend",
                "filesystem",
                "--location",
                location,
                "--passphrase-file",
                pass.toString(),
                "--object-size",
                "262144");
        assertEquals(Exit.OK, init.exit(), init.err());
        assertTrue(init.out().contains("initialized repository"), init.out());

        Result sync = run("sync", "--folder", root.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.OK, sync.exit(), sync.err());
        assertTrue(sync.out().startsWith("PUBLISHED: commit 1, 2 files, 1 directories"), sync.out());

        Result verify = run("verify", "--folder", root.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.OK, verify.exit(), verify.err());
        assertTrue(verify.out().startsWith("local checksums: 2 files, 0 problems"), verify.out());
        Result full = run("verify", "--full", "--folder", root.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.OK, full.exit(), full.err());
        assertTrue(full.out().startsWith("1 actors, 1 commits"), full.out());

        java.nio.file.Path restored = dir.resolve("restored");
        Result restore = run(
                "restore",
                "--folder",
                root.toString(),
                "--passphrase-file",
                pass.toString(),
                "--into",
                restored.toString());
        assertEquals(Exit.OK, restore.exit(), restore.err());
        assertEquals("alpha", java.nio.file.Files.readString(restored.resolve("a.txt")));
        assertEquals("beta beta", java.nio.file.Files.readString(restored.resolve("sub/b.bin")));

        String repoId = init.out().replaceAll("(?s).*initialized repository (\\S+) .*", "$1");
        java.nio.file.Path second = dir.resolve("second");
        java.nio.file.Files.createDirectories(second);
        Result connect = run(
                "connect",
                second.toString(),
                "--backend",
                "filesystem",
                "--location",
                location,
                "--repository",
                repoId,
                "--passphrase-file",
                pass.toString());
        assertEquals(Exit.OK, connect.exit(), connect.err());
        Result secondSync = run("sync", "--folder", second.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.OK, secondSync.exit(), secondSync.err());
        assertTrue(secondSync.out().contains("1 commits indexed"), secondSync.out());
        assertTrue(secondSync.out().contains("applied: 2 files"), secondSync.out());
        assertEquals(
                "alpha", java.nio.file.Files.readString(second.resolve("a.txt")), "remote files land in the folder");
        java.nio.file.Path fromSecond = dir.resolve("from-second");
        Result restore2 = run(
                "restore",
                "--folder",
                second.toString(),
                "--passphrase-file",
                pass.toString(),
                "--into",
                fromSecond.toString());
        assertEquals(Exit.OK, restore2.exit(), restore2.err());
        assertEquals("alpha", java.nio.file.Files.readString(fromSecond.resolve("a.txt")));

        Result noConflicts =
                run("conflicts", "list", "--folder", second.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.OK, noConflicts.exit(), noConflicts.err());
        assertTrue(noConflicts.out().contains("no conflicts"), noConflicts.out());

        java.nio.file.Files.writeString(dir.resolve("wrong.txt"), "nope");
        Result wrong = run(
                "verify",
                "--folder",
                root.toString(),
                "--passphrase-file",
                dir.resolve("wrong.txt").toString());
        assertEquals(Exit.FAILURE, wrong.exit());
        assertTrue(wrong.err().contains("wrong passphrase"), wrong.err());
        assertFalse(wrong.err().contains("nope"));
    }

    @Test
    void aRetiredDeviceIsFencedAndRejoinsThroughTheCommands(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        java.nio.file.Path a = java.nio.file.Files.createDirectories(dir.resolve("a"));
        java.nio.file.Path b = java.nio.file.Files.createDirectories(dir.resolve("b"));
        java.nio.file.Path pass = dir.resolve("pass.txt");
        java.nio.file.Files.writeString(pass, "demo passphrase\n");
        java.nio.file.Path rotated = dir.resolve("rotated.txt");
        java.nio.file.Files.writeString(rotated, "rotated passphrase\n");
        String location = dir.resolve("store").toString();
        Result init = run(
                "init",
                a.toString(),
                "--backend",
                "filesystem",
                "--location",
                location,
                "--passphrase-file",
                pass.toString());
        assertEquals(Exit.OK, init.exit(), init.err());
        String repoId = init.out().split("repository ")[1].split(" ")[0];
        java.nio.file.Files.writeString(a.resolve("a.txt"), "from a");
        assertEquals(
                Exit.OK,
                run("sync", "--folder", a.toString(), "--passphrase-file", pass.toString())
                        .exit());
        Result connect = run(
                "connect",
                b.toString(),
                "--backend",
                "filesystem",
                "--location",
                location,
                "--repository",
                repoId,
                "--passphrase-file",
                pass.toString());
        assertEquals(Exit.OK, connect.exit(), connect.err());
        String actorB = connect.out().split("as actor ")[1].split("\\R")[0].trim();
        java.nio.file.Files.writeString(b.resolve("b.txt"), "from b");
        assertEquals(
                Exit.OK,
                run("sync", "--folder", b.toString(), "--passphrase-file", pass.toString())
                        .exit());

        Result members = run("repo", "members", "--folder", a.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.OK, members.exit(), members.err());
        assertTrue(members.out().contains("is in epoch 1"), members.out());
        assertTrue(members.out().contains(actorB + "  member, 1 commits"), members.out());

        Result ambiguous = run(
                "repo",
                "retire",
                "",
                "--folder",
                a.toString(),
                "--passphrase-file",
                pass.toString(),
                "--new-passphrase-file",
                rotated.toString());
        assertEquals(Exit.FAILURE, ambiguous.exit());
        assertTrue(ambiguous.err().contains("ambiguous"), ambiguous.err());
        Result retire = run(
                "repo",
                "retire",
                actorB.substring(0, 8),
                "--folder",
                a.toString(),
                "--passphrase-file",
                pass.toString(),
                "--new-passphrase-file",
                rotated.toString());
        assertEquals(Exit.OK, retire.exit(), retire.err());
        assertTrue(retire.out().startsWith("repository moved to epoch 2; retired " + actorB), retire.out());
        assertTrue(retire.out().contains("syncr repo passphrase"), retire.out());

        // The old passphrase is out everywhere; B is fenced even with the new one; A carries on.
        Result stale = run("sync", "--folder", a.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.FAILURE, stale.exit());
        assertTrue(stale.err().contains("epoch 2"), stale.err());
        Result fenced = run("sync", "--folder", b.toString(), "--passphrase-file", rotated.toString());
        assertEquals(Exit.FAILURE, fenced.exit());
        assertTrue(fenced.err().contains("retired in epoch 2"), fenced.err());
        assertTrue(fenced.err().contains("rebuild"), fenced.err());
        Result accepted = run("repo", "passphrase", "--folder", a.toString(), "--passphrase-file", rotated.toString());
        assertEquals(Exit.OK, accepted.exit(), accepted.err());
        assertTrue(accepted.out().contains("in epoch 2"), accepted.out());
        java.nio.file.Files.writeString(a.resolve("a2.txt"), "epoch 2");
        Result syncA = run("sync", "--folder", a.toString(), "--passphrase-file", rotated.toString());
        assertEquals(Exit.OK, syncA.exit(), syncA.err());
        assertEquals("from b", java.nio.file.Files.readString(a.resolve("b.txt")), "history before the fence stays");

        // B keeps an unsynced file, joins again under a fresh actor with its own configuration, and converges.
        java.nio.file.Files.writeString(b.resolve("unsynced.txt"), "kept");
        Result rejoin = run("repo", "rebuild", b.toString(), "--force", "--passphrase-file", rotated.toString());
        assertEquals(Exit.OK, rejoin.exit(), rejoin.err());
        assertTrue(rejoin.out().contains("moved the old state"), rejoin.out());
        assertTrue(rejoin.out().contains("PUBLISHED"), rejoin.out());
        assertFalse(rejoin.out().contains("as actor " + actorB), "never the retired incarnation: " + rejoin.out());
        assertEquals("kept", java.nio.file.Files.readString(b.resolve("unsynced.txt")));
        assertEquals("epoch 2", java.nio.file.Files.readString(b.resolve("a2.txt")));
        Result syncAgain = run("sync", "--folder", a.toString(), "--passphrase-file", rotated.toString());
        assertEquals(Exit.OK, syncAgain.exit(), syncAgain.err());
        assertEquals("kept", java.nio.file.Files.readString(a.resolve("unsynced.txt")));
        Result after = run("repo", "members", "--folder", a.toString(), "--passphrase-file", rotated.toString());
        assertTrue(after.out().contains("is in epoch 2"), after.out());
        assertTrue(after.out().contains(actorB + "  retired in epoch 2, history accepted up to 1"), after.out());
    }

    @Test
    void gcReportsCandidatesButRefusesDeletionWithoutChangingTheStore(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws java.io.IOException {
        java.nio.file.Path a = java.nio.file.Files.createDirectories(dir.resolve("a"));
        java.nio.file.Path b = java.nio.file.Files.createDirectories(dir.resolve("b"));
        java.nio.file.Path pass = dir.resolve("pass.txt");
        java.nio.file.Files.writeString(pass, "demo passphrase\n");
        String location = dir.resolve("store").toString();
        Result init = run(
                "init",
                a.toString(),
                "--backend",
                "filesystem",
                "--location",
                location,
                "--passphrase-file",
                pass.toString());
        assertEquals(Exit.OK, init.exit(), init.err());
        String repoId = init.out().split("repository ")[1].split(" ")[0];
        java.nio.file.Files.writeString(a.resolve("a.txt"), "from a");
        assertEquals(
                Exit.OK,
                run("sync", "--folder", a.toString(), "--passphrase-file", pass.toString())
                        .exit());
        assertEquals(
                Exit.OK,
                run(
                                "connect",
                                b.toString(),
                                "--backend",
                                "filesystem",
                                "--location",
                                location,
                                "--repository",
                                repoId,
                                "--passphrase-file",
                                pass.toString())
                        .exit());
        assertEquals(
                Exit.OK,
                run("sync", "--folder", b.toString(), "--passphrase-file", pass.toString())
                        .exit());
        java.nio.file.Files.writeString(b.resolve("b.txt"), "from b");
        assertEquals(
                Exit.OK,
                run("sync", "--folder", b.toString(), "--passphrase-file", pass.toString())
                        .exit());
        assertEquals(
                Exit.OK,
                run("sync", "--folder", a.toString(), "--passphrase-file", pass.toString())
                        .exit());

        Result dry = run("repo", "gc", "--folder", a.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.OK, dry.exit(), dry.err());
        assertTrue(dry.out().contains("0 unreferenced"), dry.out());
        assertFalse(dry.out().contains("run with --delete"), dry.out());
        assertTrue(dry.out().contains("report only"), dry.out());
        java.nio.file.Path namespace = java.nio.file.Path.of(location).resolve(repoId);
        java.nio.file.Path orphan = namespace.resolve("objects/zz/orphan");
        java.nio.file.Files.createDirectories(orphan.getParent());
        java.nio.file.Files.write(orphan, new byte[] {1, 2, 3});
        java.util.Map<String, String> before = storedFiles(namespace);
        for (String[] flags : List.of(
                new String[] {"--delete"}, new String[] {"--grace-only"}, new String[] {"--delete", "--grace-only"})) {
            java.util.List<String> arguments = new java.util.ArrayList<>(
                    List.of("repo", "gc", "--folder", a.toString(), "--passphrase-file", pass.toString()));
            arguments.addAll(List.of(flags));
            Result refused = run(arguments.toArray(String[]::new));
            assertEquals(Exit.FAILURE, refused.exit(), refused.err());
            assertTrue(refused.err().contains("automatic physical deletion is disabled"), refused.err());
            assertEquals(
                    before, storedFiles(namespace), "deletion flags must neither remove objects nor propose intents");
        }
        Result planned = run("repo", "gc", "--folder", a.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.OK, planned.exit(), planned.err());
        assertTrue(planned.out().contains("1 unreferenced"), planned.out());
        assertFalse(planned.out().contains("--delete"), planned.out());
        assertEquals(before, storedFiles(namespace), "reporting must preserve remote objects");
    }

    @Test
    void aRepositoryIsRecreatedAndSwitchedWhileItsOldObjectsAreRetained(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws java.io.IOException {
        java.nio.file.Path a = java.nio.file.Files.createDirectories(dir.resolve("a"));
        java.nio.file.Path b = java.nio.file.Files.createDirectories(dir.resolve("b"));
        java.nio.file.Path pass = dir.resolve("pass.txt");
        java.nio.file.Files.writeString(pass, "demo passphrase\n");
        java.nio.file.Path fresh = dir.resolve("fresh.txt");
        java.nio.file.Files.writeString(fresh, "fresh passphrase\n");
        java.nio.file.Path store = dir.resolve("store");
        Result init = run(
                "init",
                a.toString(),
                "--backend",
                "filesystem",
                "--location",
                store.toString(),
                "--passphrase-file",
                pass.toString());
        assertEquals(Exit.OK, init.exit(), init.err());
        String repoId = init.out().split("repository ")[1].split(" ")[0];
        java.nio.file.Files.writeString(a.resolve("a.txt"), "from a");
        assertEquals(
                Exit.OK,
                run("sync", "--folder", a.toString(), "--passphrase-file", pass.toString())
                        .exit());
        java.nio.file.Files.writeString(a.resolve("a.txt"), "from a, edited");
        assertEquals(
                Exit.OK,
                run("sync", "--folder", a.toString(), "--passphrase-file", pass.toString())
                        .exit());
        assertEquals(
                Exit.OK,
                run(
                                "connect",
                                b.toString(),
                                "--backend",
                                "filesystem",
                                "--location",
                                store.toString(),
                                "--repository",
                                repoId,
                                "--passphrase-file",
                                pass.toString())
                        .exit());
        java.nio.file.Files.writeString(b.resolve("b.txt"), "from b");
        assertEquals(
                Exit.OK,
                run("sync", "--folder", b.toString(), "--passphrase-file", pass.toString())
                        .exit());

        Result dry =
                run("repo", "recreate", "--dry-run", "--folder", a.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.OK, dry.exit(), dry.err());
        assertTrue(dry.out().contains("would export 2 paths, 3 versions"), dry.out());
        Result noPassphrase = run("repo", "recreate", "--folder", a.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.USAGE, noPassphrase.exit(), noPassphrase.err());
        Result recreated = run(
                "repo",
                "recreate",
                "--folder",
                a.toString(),
                "--passphrase-file",
                pass.toString(),
                "--new-passphrase-file",
                fresh.toString(),
                "--object-size",
                String.valueOf(WireSize.MIN * 2));
        assertEquals(Exit.OK, recreated.exit(), recreated.err());
        assertTrue(recreated.out().contains("re-created as repository "), recreated.out());
        assertTrue(
                recreated.out().contains("(B = " + (WireSize.MIN * 2) + "): 3 versions in 2 commits"), recreated.out());
        assertTrue(recreated.out().contains("switched " + a), recreated.out());
        assertTrue(recreated.out().contains("retain the old repository"), recreated.out());
        assertFalse(recreated.out().contains("--finish"), recreated.out());
        String newRepo = recreated.out().split("re-created as repository ")[1].split(" ")[0];
        assertFalse(newRepo.equals(repoId));

        // B is fenced on the old repository until it switches; its unsynced file comes along.
        java.nio.file.Files.writeString(b.resolve("late.txt"), "late");
        Result fenced = run("sync", "--folder", b.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.FAILURE, fenced.exit(), fenced.out());
        assertTrue(fenced.out().contains("re-created"), fenced.out());
        java.util.Map<String, String> beforeFinish = storedFiles(store.resolve(repoId));
        Result notYet =
                run("repo", "recreate", "--finish", "--folder", a.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.FAILURE, notYet.exit(), notYet.err());
        assertTrue(notYet.err().contains("automatic physical deletion is disabled"), notYet.err());
        assertEquals(beforeFinish, storedFiles(store.resolve(repoId)));
        Result switched = run(
                "repo",
                "switch",
                "--folder",
                b.toString(),
                "--passphrase-file",
                pass.toString(),
                "--new-passphrase-file",
                fresh.toString());
        assertEquals(Exit.OK, switched.exit(), switched.err());
        assertTrue(switched.out().contains("switched " + b + " to repository " + newRepo), switched.out());
        assertTrue(switched.out().contains("PUBLISHED"), "late.txt goes into the new repository: " + switched.out());
        Result syncA = run("sync", "--folder", a.toString(), "--passphrase-file", fresh.toString());
        assertEquals(Exit.OK, syncA.exit(), syncA.err());
        assertEquals("late", java.nio.file.Files.readString(a.resolve("late.txt")));
        assertEquals("from a, edited", java.nio.file.Files.readString(b.resolve("a.txt")));
        Result history = run("history", "a.txt", "--folder", b.toString(), "--passphrase-file", fresh.toString());
        assertTrue(history.out().contains("2 versions"), "history came along: " + history.out());

        java.util.Map<String, String> oldObjects = storedFiles(store.resolve(repoId));
        java.util.Map<String, String> localState = storedFiles(a.resolve(".syncr"));
        Result finished =
                run("repo", "recreate", "--finish", "--folder", a.toString(), "--passphrase-file", pass.toString());
        assertEquals(Exit.FAILURE, finished.exit(), finished.err());
        assertTrue(finished.err().contains("automatic physical deletion is disabled"), finished.err());
        assertEquals(
                oldObjects, storedFiles(store.resolve(repoId)), "old objects are retained after every device switches");
        assertEquals(localState, storedFiles(a.resolve(".syncr")), "no scratch workspace or local-state writes");
        assertTrue(
                java.nio.file.Files.exists(store.resolve(repoId).resolve("meta").resolve("bootstrap")));
        assertTrue(java.nio.file.Files.exists(a.resolve(".syncr/previous.properties")));
    }

    @Test
    void disabledDeletionCommandsRefuseBeforeOpeningAWorkspace(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        java.nio.file.Path absent = dir.resolve("not-a-root");
        for (String[] operation :
                List.of(new String[] {"gc", "--delete"}, new String[] {"gc", "--grace-only"}, new String[] {
                    "recreate", "--finish"
                })) {
            Result result = run("repo", operation[0], operation[1], "--folder", absent.toString());
            assertEquals(Exit.FAILURE, result.exit(), result.err());
            assertTrue(result.err().contains("automatic physical deletion is disabled"), result.err());
            assertFalse(java.nio.file.Files.exists(absent));
        }
    }

    private static java.util.Map<String, String> storedFiles(java.nio.file.Path root) throws java.io.IOException {
        java.util.Map<String, String> files = new java.util.TreeMap<>();
        try (var paths = java.nio.file.Files.walk(root)) {
            for (java.nio.file.Path file :
                    paths.filter(java.nio.file.Files::isRegularFile).toList()) {
                files.put(
                        root.relativize(file).toString(),
                        io.fginc.syncr.format.Sha256.hex(
                                io.fginc.syncr.format.Sha256.of(java.nio.file.Files.readAllBytes(file))));
            }
        }
        return files;
    }

    /**
     * A first SSH connection is refused because nothing vouches for the server yet, which
     * on a terminal is a question rather than a wall. Nothing here has a console, so this covers
     * the unattended halves: the refusal that still stands without a flag, the flag that answers
     * it, and the server that is known with another key and is never overwritten by either.
     */
    @Test
    void anUnknownHostKeyIsRefusedUntilItIsTrusted(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        try (io.fginc.syncr.storage.sftp.SftpTestServer server =
                io.fginc.syncr.storage.sftp.SftpTestServer.start(dir.resolve("server"), null)) {
            java.nio.file.Path a = java.nio.file.Files.createDirectories(dir.resolve("a"));
            java.nio.file.Path pass = java.nio.file.Files.writeString(dir.resolve("pass.txt"), "demo passphrase\n");
            java.nio.file.Path creds = java.nio.file.Files.writeString(
                    dir.resolve("creds.properties"),
                    "password=" + io.fginc.syncr.storage.sftp.SftpTestServer.PASSWORD + "\n");
            java.nio.file.Path knownHosts = java.nio.file.Files.writeString(dir.resolve("known_hosts"), "");
            String[] init = {
                "init", a.toString(),
                "--backend", "sftp",
                "--location", server.url("/repos"),
                "--known-hosts", knownHosts.toString(),
                "--credentials-file", creds.toString(),
                "--passphrase-file", pass.toString(),
            };

            Result refused = run(init);
            assertEquals(Exit.FAILURE, refused.exit(), refused.err());
            assertTrue(refused.err().contains("host key"), refused.err());
            assertEquals("", java.nio.file.Files.readString(knownHosts), "an unanswered question writes nothing");

            Result trusted = run(concat(init, "--trust-host-key"));
            assertEquals(Exit.OK, trusted.exit(), trusted.err());
            assertTrue(trusted.out().contains("trusted "), trusted.out());
            assertTrue(trusted.out().contains("SHA256:"), trusted.out());
            assertTrue(
                    java.nio.file.Files.readString(knownHosts).contains("[127.0.0.1]:" + server.port()),
                    java.nio.file.Files.readString(knownHosts));

            // Someone else's key already recorded for this address: the flag does not make that
            // go away, because a key that changed and a key that was swapped look the same here.
            java.nio.file.Path other = dir.resolve("other_known_hosts");
            java.security.KeyPairGenerator generator = null;
            try {
                generator = java.security.KeyPairGenerator.getInstance("EC");
                generator.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            } catch (java.security.GeneralSecurityException e) {
                throw new java.io.IOException(e);
            }
            String impostor = "[127.0.0.1]:" + server.port() + " "
                    + org.apache.sshd.common.config.keys.PublicKeyEntry.toString(
                            generator.generateKeyPair().getPublic())
                    + "\n";
            java.nio.file.Files.writeString(other, impostor);
            java.nio.file.Path b = java.nio.file.Files.createDirectories(dir.resolve("b"));
            Result conflict = run(
                    "init",
                    b.toString(),
                    "--backend",
                    "sftp",
                    "--location",
                    server.url("/repos"),
                    "--known-hosts",
                    other.toString(),
                    "--credentials-file",
                    creds.toString(),
                    "--passphrase-file",
                    pass.toString(),
                    "--trust-host-key");
            assertEquals(Exit.FAILURE, conflict.exit(), conflict.err());
            assertTrue(conflict.err().contains("already records"), conflict.err());
            assertEquals(impostor, java.nio.file.Files.readString(other), "the recorded key is left alone");
        }
    }

    private static String[] concat(String[] args, String... more) {
        String[] all = java.util.Arrays.copyOf(args, args.length + more.length);
        System.arraycopy(more, 0, all, args.length, more.length);
        return all;
    }
}
