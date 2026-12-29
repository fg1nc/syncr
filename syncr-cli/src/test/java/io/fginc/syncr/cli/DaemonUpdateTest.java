package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class DaemonUpdateTest {

    private static final List<String> BACKGROUND = List.of("daemon", "run", "--no-prompt");

    @TempDir
    Path dir;

    private Path program(String path) throws Exception {
        Path file = dir.resolve(path);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, path);
    }

    private static DaemonUpdate.Running running(String version, Path program, List<String> arguments, String job) {
        return new DaemonUpdate.Running(
                4242, Optional.ofNullable(version), program, arguments, Optional.ofNullable(job));
    }

    private static DaemonUpdate.Verdict verdict(Path mine, DaemonUpdate.Running running) {
        return DaemonUpdate.decide(mine, "2.0.0", running).verdict();
    }

    @Test
    void onlyAnotherVersionOfThisInstallationIsReplaced() throws Exception {
        Path mine = program("bin/syncr");
        Path other = program("elsewhere/syncr");
        assertEquals(DaemonUpdate.Verdict.REPLACE, verdict(mine, running("1.0.0", mine, BACKGROUND, null)));
        assertEquals(
                DaemonUpdate.Verdict.REPLACE,
                verdict(mine, running(null, mine, BACKGROUND, null)),
                "a daemon that reports no version is an earlier one");
        assertEquals(DaemonUpdate.Verdict.CURRENT, verdict(mine, running("2.0.0", mine, BACKGROUND, null)));
        assertEquals(DaemonUpdate.Verdict.FOREIGN, verdict(mine, running("1.0.0", other, BACKGROUND, null)));
    }

    @Test
    void aDaemonThatNeedsAPersonToComeBackIsLeftRunning() throws Exception {
        Path mine = program("bin/syncr");
        var terminal = DaemonUpdate.decide(mine, "2.0.0", running("1.0.0", mine, List.of("daemon", "run"), null));
        assertEquals(DaemonUpdate.Verdict.MANUAL, terminal.verdict());
        assertTrue(terminal.why().contains("passphrase"), terminal.why());
        assertEquals(
                DaemonUpdate.Verdict.MANUAL,
                verdict(mine, running("1.0.0", mine, List.of(), null)),
                "options nobody can read cannot be given to the next daemon");
        assertEquals(DaemonUpdate.Verdict.MANUAL, verdict(mine, running("1.0.0", mine, BACKGROUND, "com.example.job")));
        assertEquals(
                DaemonUpdate.Verdict.REPLACE, verdict(mine, running("1.0.0", mine, BACKGROUND, LoginService.LABEL)));
    }

    @Test
    void anAppStandsInForTheOneItReplacedUnderAnotherName() throws Exception {
        Path mine = program("Applications/Syncr.app/Contents/MacOS/syncr");
        Path former = dir.resolve("Applications/SyncrMenuBar.app/Contents/MacOS/syncr");
        assertTrue(DaemonUpdate.sameInstallation(mine, former));
        assertFalse(DaemonUpdate.sameInstallation(mine, dir.resolve("Other/SyncrMenuBar.app/Contents/MacOS/syncr")));
        assertFalse(DaemonUpdate.sameInstallation(mine, dir.resolve("Applications/bin/syncr")));
        assertFalse(DaemonUpdate.sameInstallation(program("bin/syncr"), former));
        // Two apps side by side are two installations.
        program("Applications/SyncrMenuBar.app/Contents/MacOS/syncr");
        assertFalse(DaemonUpdate.sameInstallation(mine, former));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aLinkAndTheFileItNamesAreOneInstallation() throws Exception {
        Path mine = program("Cellar/syncr/2.0.0/libexec/syncr");
        Path link = Files.createSymbolicLink(dir.resolve("syncr"), mine);
        assertTrue(DaemonUpdate.sameInstallation(mine, link));
        assertFalse(DaemonUpdate.sameInstallation(link, program("Cellar/syncr/1.0.0/libexec/syncr")));
    }

    @Test
    void aRestartThatDidNotFinishSaysSoUntilADaemonIsUp() throws Exception {
        assertEquals(Optional.empty(), DaemonUpdate.note(dir));
        DaemonUpdate.restarting(dir, "2.0.0", Optional.empty());
        String note = DaemonUpdate.note(dir).orElseThrow();
        assertTrue(note.contains("2.0.0") && note.contains("daemon.log") && note.contains("daemon start"), note);
        DaemonUpdate.restarting(dir, "2.0.0", Optional.of(LoginService.LABEL));
        assertTrue(DaemonUpdate.note(dir).orElseThrow().contains("launchd.log"));
        DaemonUpdate.clear(dir);
        assertEquals(Optional.empty(), DaemonUpdate.note(dir));
    }

    @Test
    void theReasonComesFromWhatTheFailedDaemonWrote() throws Exception {
        Path log = Files.writeString(dir.resolve("daemon.log"), "from before\n");
        long before = Files.size(log);
        assertEquals(Optional.empty(), DaemonUpdate.lastLine(log, before));
        Files.writeString(log, "starting\nport 80 is taken\n\n", java.nio.file.StandardOpenOption.APPEND);
        assertEquals(Optional.of("port 80 is taken"), DaemonUpdate.lastLine(log, before));
        assertEquals(Optional.empty(), DaemonUpdate.lastLine(dir.resolve("absent"), 0));
    }
}
