package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class ProgramWatchTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    @TempDir
    Path dir;

    /** A program here is a file that holds its version; an empty one does not run. */
    private static Optional<String> version(Path program) {
        try {
            String text = Files.readString(program);
            return text.isEmpty() ? Optional.empty() : Optional.of(text);
        } catch (java.io.IOException e) {
            return Optional.empty();
        }
    }

    private ProgramWatch.Seen settled(ProgramWatch watch) {
        assertEquals(ProgramWatch.Seen.SAME, watch.look(NOW), "a file may still be being written when first seen");
        return watch.look(NOW);
    }

    @Test
    void aReplacedProgramIsReportedOnceAndOnlyForAnotherVersion() throws Exception {
        Path program = Files.writeString(dir.resolve("syncr"), "1.0.0");
        ProgramWatch watch = new ProgramWatch(program, "1.0.0", ProgramWatchTest::version);
        assertEquals(ProgramWatch.Seen.SAME, settled(watch));

        // The same version installed again is not a reason to restart anything.
        Files.delete(program);
        Files.writeString(program, "1.0.0");
        Files.setLastModifiedTime(program, java.nio.file.attribute.FileTime.from(NOW));
        assertEquals(ProgramWatch.Seen.SAME, settled(watch));

        Files.delete(program);
        assertEquals(ProgramWatch.Seen.SAME, watch.look(NOW), "an installer leaves the path empty for a moment");
        Files.writeString(program, "1.0.10");
        assertEquals(ProgramWatch.Seen.REPLACED, settled(watch));
        assertEquals(ProgramWatch.Seen.SAME, settled(watch), "one replacement was acted on twice");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aLinkThatMovesToAnotherVersionIsAReplacement() throws Exception {
        Path old = Files.writeString(dir.resolve("old"), "1.0.0");
        Path next = Files.writeString(dir.resolve("next"), "2.0.0");
        Path link = Files.createSymbolicLink(dir.resolve("syncr"), old);
        ProgramWatch watch = new ProgramWatch(link, "1.0.0", ProgramWatchTest::version);
        assertEquals(ProgramWatch.Seen.SAME, settled(watch));
        Files.delete(link);
        Files.createSymbolicLink(link, next);
        assertEquals(ProgramWatch.Seen.REPLACED, settled(watch));
    }

    @Test
    void aProgramThatDoesNotRunIsTriedAFewTimesAndThenLeft() throws Exception {
        Path program = Files.writeString(dir.resolve("syncr"), "1.0.0");
        AtomicInteger tries = new AtomicInteger();
        ProgramWatch watch = new ProgramWatch(program, "1.0.0", path -> {
            tries.incrementAndGet();
            return version(path);
        });
        Files.writeString(program, "");
        int looks = 0;
        while (watch.look(NOW) == ProgramWatch.Seen.SAME) assertTrue(++looks < 20, "never gave up");
        int spent = tries.get();
        for (int i = 0; i < 10; i++) assertEquals(ProgramWatch.Seen.SAME, watch.look(NOW));
        assertEquals(spent, tries.get(), "it kept running a program that does not run");

        Files.writeString(program, "2.0.0");
        assertEquals(ProgramWatch.Seen.REPLACED, settled(watch), "the next replacement still counts");
    }

    @Test
    void aRemovedProgramIsReportedOnlyAfterTheTimeAnUpgradeCanTake() throws Exception {
        Path program = Files.writeString(dir.resolve("syncr"), "1.0.0");
        ProgramWatch watch = new ProgramWatch(program, "1.0.0", ProgramWatchTest::version);
        Files.delete(program);
        assertEquals(ProgramWatch.Seen.SAME, watch.look(NOW));
        Instant later = NOW.plus(ProgramWatch.GONE_AFTER);
        assertEquals(ProgramWatch.Seen.SAME, watch.look(later.minusSeconds(1)));
        assertEquals(ProgramWatch.Seen.GONE, watch.look(later));
    }

    @Test
    void aDownloadNobodyApprovedIsNotRun() {
        assertTrue(ProgramWatch.awaitsApproval("0181;65f00000;Homebrew Cask;UUID"));
        assertFalse(ProgramWatch.awaitsApproval("01c1;65f00000;Homebrew Cask;UUID"));
        assertTrue(ProgramWatch.awaitsApproval("not a quarantine value"));
    }
}
