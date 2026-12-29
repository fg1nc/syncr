package io.fginc.syncr.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Tells a running daemon that another version now stands at the path it was started from.
 *
 * <p>Call {@link #look} every {@link #INTERVAL}. The path is the one the program was started by,
 * so a Homebrew link that moves to another version counts, and so does an app bundle that was
 * replaced. A file that is still being written is left to settle first, and the version comes from
 * running the new program, so a program that cannot run never takes over.
 */
final class ProgramWatch {

    enum Seen {
        /** Nothing to do. */
        SAME,
        /** The path holds another version, which runs. Reported once for each replacement. */
        REPLACED,
        /** The path holds another file that would not run. Reported once for each replacement. */
        BROKEN,
        /** Nothing has stood at the path for {@link #GONE_AFTER}. */
        GONE
    }

    static final Duration INTERVAL = Duration.ofSeconds(5);

    /** Longer than an installer leaves the path empty between the old version and the new one. */
    static final Duration GONE_AFTER = Duration.ofMinutes(10);

    private static final int ATTEMPTS = 5;

    /** The file behind the path, compared whole: any difference is another file. */
    private record Identity(Path real, Object key, long size, java.nio.file.attribute.FileTime modified) {}

    private final Path program;
    private final String version;
    private final Function<Path, Optional<String>> versionOf;
    private Identity current;
    private Identity candidate;
    private int failures;
    private Instant missingSince;

    ProgramWatch(Path program, String version, Function<Path, Optional<String>> versionOf) {
        this.program = program;
        this.version = version;
        this.versionOf = versionOf;
        this.current = identity(program);
    }

    /** The path under watch, as it was given. */
    Path program() {
        return program;
    }

    Seen look(Instant now) {
        Identity seen = identity(program);
        if (seen == null) {
            candidate = null;
            if (missingSince == null) missingSince = now;
            return Duration.between(missingSince, now).compareTo(GONE_AFTER) >= 0 ? Seen.GONE : Seen.SAME;
        }
        missingSince = null;
        if (seen.equals(current)) return Seen.SAME;
        if (!seen.equals(candidate)) {
            candidate = seen;
            failures = 0;
            return Seen.SAME;
        }
        if (awaitsApproval(program)) return Seen.SAME;
        Optional<String> found = versionOf.apply(program);
        if (found.isEmpty() && ++failures < ATTEMPTS) return Seen.SAME;
        current = seen;
        if (found.isEmpty()) return Seen.BROKEN;
        return found.get().equals(version) ? Seen.SAME : Seen.REPLACED;
    }

    private static Identity identity(Path program) {
        try {
            Path real = program.toRealPath();
            BasicFileAttributes attributes = Files.readAttributes(real, BasicFileAttributes.class);
            return new Identity(real, attributes.fileKey(), attributes.size(), attributes.lastModifiedTime());
        } catch (IOException missing) {
            return null;
        }
    }

    /**
     * Whether macOS still has to ask the person about this download. Running it from here would
     * put up that question, or a refusal, out of nowhere; opening the app is what answers it.
     */
    private static boolean awaitsApproval(Path program) {
        UserDefinedFileAttributeView view = Files.getFileAttributeView(program, UserDefinedFileAttributeView.class);
        if (view == null) return false;
        try {
            String name = "com.apple.quarantine";
            if (!view.list().contains(name)) return false;
            var value = java.nio.ByteBuffer.allocate(view.size(name));
            view.read(name, value);
            return awaitsApproval(new String(value.array(), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException unreadable) {
            return false;
        }
    }

    /** Reads the flags that open a quarantine attribute, where 0x40 records the person's approval. */
    static boolean awaitsApproval(String quarantine) {
        try {
            return (Integer.parseInt(quarantine.split(";", 2)[0].trim(), 16) & 0x40) == 0;
        } catch (NumberFormatException unknown) {
            return true;
        }
    }

    /** The version a syncr program reports, or empty when it does not run or does not answer. */
    static Optional<String> versionOf(Path program) {
        try {
            Path answer = Files.createTempFile("syncr-version-", ".txt");
            try {
                Process process = new ProcessBuilder(program.toString(), "--version")
                        .redirectErrorStream(true)
                        .redirectOutput(answer.toFile())
                        .start();
                process.getOutputStream().close();
                if (!process.waitFor(20, TimeUnit.SECONDS)) {
                    process.destroy();
                    return Optional.empty();
                }
                String[] words = Files.readString(answer).split("\\s+", 3);
                return process.exitValue() == 0 && words.length > 1 && words[0].equals("syncr")
                        ? Optional.of(words[1])
                        : Optional.empty();
            } finally {
                Files.deleteIfExists(answer);
            }
        } catch (IOException notRunnable) {
            return Optional.empty();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }
}
