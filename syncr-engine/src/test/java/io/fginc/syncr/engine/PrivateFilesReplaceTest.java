package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Every private file syncr writes lands through one replace, so what that replace does with a
 * refusal decides what a virus scanner glancing at an epoch anchor costs: a moment, or a daemon
 * that refuses to continue.
 */
class PrivateFilesReplaceTest {
    @Test
    void aRefusalThatPassesIsWaitedOutRatherThanReported() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        PrivateFiles.replace(
                () -> {
                    if (attempts.incrementAndGet() < 3) throw new AccessDeniedException("held open by something else");
                },
                true);
        assertEquals(3, attempts.get());
    }

    @Test
    void aRefusalThatDoesNotPassIsStillTheAnswer() {
        AtomicInteger attempts = new AtomicInteger();
        AccessDeniedException always = new AccessDeniedException("locked for good");
        AccessDeniedException thrown = assertThrows(
                AccessDeniedException.class,
                () -> PrivateFiles.replace(
                        () -> {
                            attempts.incrementAndGet();
                            throw always;
                        },
                        true));
        assertSame(always, thrown, "the original refusal, not one this invented");
        assertEquals(PrivateFiles.REPLACE_ATTEMPTS, attempts.get());
    }

    /** Only a refusal is transient. Anything else is reported at once, unretried. */
    @Test
    void anyOtherFailureIsReportedAtOnce() {
        AtomicInteger attempts = new AtomicInteger();
        assertThrows(
                IOException.class,
                () -> PrivateFiles.replace(
                        () -> {
                            attempts.incrementAndGet();
                            throw new IOException("the disk is full");
                        },
                        true));
        assertEquals(1, attempts.get());
    }

    /**
     * Where a rename over an open file is not refused in the first place, a refusal means what it
     * says and waiting on it would only delay the report.
     */
    @Test
    void whereNothingIsTransientTheFirstRefusalIsTheAnswer(@TempDir Path dir) {
        AtomicInteger attempts = new AtomicInteger();
        assertThrows(
                AccessDeniedException.class,
                () -> PrivateFiles.replace(
                        () -> {
                            attempts.incrementAndGet();
                            throw new AccessDeniedException("not a scanner, a permission");
                        },
                        false));
        assertEquals(1, attempts.get());
        assertEquals(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                !PrivateFiles.transientRefusalsArePossible(dir),
                "a POSIX filesystem is the one that has nothing to wait for");
    }

    @Test
    void anOrdinaryWriteStillReplacesWhatWasThere(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state").resolve("epoch.anchor");
        PrivateFiles.write(file, "accepted=1\n");
        PrivateFiles.write(file, "accepted=2\n");
        assertEquals("accepted=2\n", Files.readString(file, StandardCharsets.UTF_8));
        try (var listing = Files.list(file.getParent())) {
            assertTrue(
                    listing.noneMatch(path -> path.getFileName().toString().startsWith(".syncr-secret-")),
                    "a replaced file leaves no temporary behind");
        }
    }
}
