package io.fginc.syncr.cli;

import io.fginc.syncr.about.About;
import io.fginc.syncr.engine.Daemon;
import io.fginc.syncr.engine.Roots;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Restarts the running daemon as this program, once this program has replaced the one it runs.
 *
 * <p>The daemon is always asked to stop and closes its folders itself; it is never killed. The
 * next one starts only once it has finished, with the options it had, and through launchd when
 * launchd ran it. A daemon of another installation is left alone, and so is one that runs in a
 * terminal, where it may hold passphrases somebody typed.
 *
 * <p>{@value #MARKER} stands in the configuration directory from the moment a daemon is asked to
 * close for a new version until the next daemon is up, so that a restart that fails can be told
 * from a daemon somebody stopped.
 */
final class DaemonUpdate {

    static final String MARKER = "daemon.update";
    private static final String RESTARTING = "restarting";
    private static final String FAILED = "failed";

    /** How long a daemon may take to close its folders before this gives up waiting. */
    private static final Duration CLOSING = Duration.ofMinutes(10);

    private static final Duration STARTING = Duration.ofSeconds(60);
    private static final Duration REMINDER = Duration.ofSeconds(30);
    private static final Pattern VERSION = Pattern.compile("^\\{\"pid\":\\d+,\"version\":\"([^\"]*)\"");

    enum Verdict {
        CURRENT,
        FOREIGN,
        MANUAL,
        REPLACE
    }

    /** {@code why} is what to tell the person. */
    record Decision(Verdict verdict, String why) {}

    /**
     * The daemon as another process sees it.
     *
     * @param version what it reports; empty for a daemon that reports none
     * @param arguments its command line after the program; empty when the system does not say
     * @param job the launchd job whose process it is
     */
    record Running(long pid, Optional<String> version, Path program, List<String> arguments, Optional<String> job) {}

    private final Path config;
    private final Path mine;
    private final PrintWriter out;
    private final PrintWriter err;

    DaemonUpdate(Path config, Path mine, PrintWriter out, PrintWriter err) {
        this.config = config;
        this.mine = mine;
        this.out = out;
        this.err = err;
    }

    static Decision decide(Path mine, String version, Running running) {
        String theirs = running.version().map(v -> "syncr " + v).orElse("an earlier syncr");
        if (running.version().filter(version::equals).isPresent())
            return new Decision(Verdict.CURRENT, "the daemon already runs syncr " + version);
        if (!sameInstallation(mine, running.program()))
            return new Decision(
                    Verdict.FOREIGN,
                    "the daemon runs " + theirs + " from " + running.program()
                            + ", another installation; it is left alone");
        if (!running.arguments().contains("--no-prompt"))
            return new Decision(
                    Verdict.MANUAL,
                    "syncr " + version + " is installed, but the daemon still runs " + theirs
                            + ": it was started in a terminal, where it may hold a passphrase you typed. Stop it there"
                            + " and run it again");
        if (running.job().filter(label -> !label.equals(LoginService.LABEL)).isPresent())
            return new Decision(
                    Verdict.MANUAL,
                    "syncr " + version + " is installed, but the daemon still runs " + theirs + " as the launchd job "
                            + running.job().get() + ". Run 'syncr daemon stop' and start that job again");
        return new Decision(Verdict.REPLACE, "restarting the daemon: " + theirs + " becomes syncr " + version);
    }

    /**
     * Whether {@code program} is where this installation stands or stood: the same file, or the
     * command of an app that was in this app's folder under another name and is gone.
     */
    static boolean sameInstallation(Path mine, Path program) {
        try {
            if (Files.exists(program)) return Files.isSameFile(mine, program);
            Path former = bundle(program);
            Path bundle = bundle(mine);
            return former != null
                    && bundle != null
                    && !Files.exists(former)
                    && Files.isSameFile(former.getParent(), bundle.getParent());
        } catch (IOException unreachable) {
            return false;
        }
    }

    /** The app a command belongs to, or null for a command outside one. */
    private static Path bundle(Path program) {
        Path contents = program.isAbsolute() && program.endsWith("Contents/MacOS/syncr")
                ? program.getParent().getParent()
                : null;
        Path app = contents == null ? null : contents.getParent();
        return app != null
                        && app.getParent() != null
                        && app.getFileName().toString().endsWith(".app")
                ? app
                : null;
    }

    /** Runs the whole handover; several callers wait for each other and only the first one acts. */
    int run() throws IOException, InterruptedException {
        Path dir = Roots.ensureConfigDirectory(config);
        try (var channel = FileChannel.open(
                        dir.resolve("update.lock"),
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS);
                var lock = channel.lock()) {
            if (!lock.isValid()) throw new IOException("cannot lock the daemon update");
            return handOver();
        }
    }

    private int handOver() throws IOException, InterruptedException {
        Optional<Running> found = running(config);
        if (found.isEmpty() && underWay()) {
            out.println("the daemon is restarting; waiting for it");
            out.flush();
            awaitAnswer(STARTING);
            found = running(config);
        }
        if (found.isEmpty()) {
            out.println("no daemon is running; nothing to restart");
            return Exit.OK;
        }
        Running old = found.get();
        Decision decision = decide(mine, About.version(), old);
        if (decision.verdict() != Verdict.REPLACE) {
            boolean refused = decision.verdict() == Verdict.MANUAL;
            (refused ? err : out).println(decision.why());
            return refused ? Exit.FAILURE : Exit.OK;
        }
        say(decision.why());
        Path log = log(config, old.job());
        restarting(config, About.version(), old.job());
        var client = Daemon.connect(config);
        if (client.isPresent()) client.get().call("stop");
        if (!awaitClosed(old.pid())) {
            String why = "the previous daemon (pid " + old.pid() + ") is still closing its folders after "
                    + CLOSING.toMinutes() + " minutes";
            return failed(why, log);
        }
        return old.job().isPresent() ? throughLaunchd(old, log) : detached(old.arguments());
    }

    private int throughLaunchd(Running old, Path log) throws IOException, InterruptedException {
        long before = size(log);
        try {
            if (!LoginService.restart(mine, config, old.program())) return detached(old.arguments());
        } catch (IOException refused) {
            say("launchd did not start the daemon (" + refused.getMessage() + "); starting it without launchd");
            return detached(old.arguments());
        }
        return awaitAnswer(STARTING)
                ? done()
                : failed(lastLine(log, before).orElse("launchd started it, but it does not answer"), log);
    }

    private int detached(List<String> arguments) throws IOException, InterruptedException {
        Path log = log(config, Optional.empty());
        long before = size(log);
        List<String> command = new ArrayList<>(List.of(mine.toString()));
        command.addAll(arguments);
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()))
                .start();
        process.getOutputStream().close();
        Instant deadline = Instant.now().plus(STARTING);
        while (Instant.now().isBefore(deadline)) {
            if (up()) return done();
            if (!process.isAlive()) {
                // Somebody else's 'daemon start' can win the race; the folders are served either way.
                Thread.sleep(1_000);
                return up() ? done() : failed(lastLine(log, before).orElse("it ended at once"), log);
            }
            Thread.sleep(200);
        }
        return failed("it does not answer after " + STARTING.toSeconds() + " s", log);
    }

    private int done() {
        say("the daemon now runs syncr " + About.version());
        return Exit.OK;
    }

    private int failed(String why, Path log) throws IOException {
        mark(config, FAILED, "syncr " + About.version() + " is installed, but its daemon did not start: " + why, log);
        err.println(note(config).orElse(why));
        return Exit.FAILURE;
    }

    private void say(String line) {
        out.println(java.time.LocalTime.now().withNano(0) + " " + line);
        out.flush();
    }

    /** A daemon of this version answers, and has cleared the marker because it serves everything. */
    private boolean up() throws IOException {
        return Files.notExists(config.resolve(MARKER))
                && running(config).flatMap(Running::version).isPresent();
    }

    private boolean awaitAnswer(Duration patience) throws IOException, InterruptedException {
        Instant end = Instant.now().plus(CLOSING);
        Instant deadline = Instant.now().plus(patience);
        while (Instant.now().isBefore(deadline) && Instant.now().isBefore(end)) {
            if (up()) return true;
            // The one before it may still be closing its folders, and the next one waits for that.
            if (pid(config).isPresent()) deadline = Instant.now().plus(patience);
            Thread.sleep(200);
        }
        return false;
    }

    private boolean awaitClosed(long pid) throws InterruptedException {
        Instant started = Instant.now();
        Instant reminder = started.plus(REMINDER);
        while (pid(config).filter(p -> p == pid).isPresent()) {
            Instant now = Instant.now();
            if (now.isAfter(started.plus(CLOSING))) return false;
            if (now.isAfter(reminder)) {
                say("the previous daemon (pid " + pid + ") is still closing its folders; waiting for it");
                reminder = now.plus(REMINDER);
            }
            Thread.sleep(100);
        }
        return true;
    }

    /** The daemon that answers on this configuration directory, if one does. */
    static Optional<Running> running(Path config) throws IOException {
        var client = Daemon.connect(config);
        var pid = pid(config);
        if (client.isEmpty() || pid.isEmpty()) return Optional.empty();
        Matcher version = VERSION.matcher(client.get().call("status-json").get(1));
        ProcessHandle.Info info =
                ProcessHandle.of(pid.get()).map(ProcessHandle::info).orElse(null);
        if (info == null || info.command().isEmpty()) return Optional.empty();
        return Optional.of(new Running(
                pid.get(),
                version.find() ? Optional.of(version.group(1)) : Optional.empty(),
                Path.of(info.command().get()),
                info.arguments().map(List::of).orElse(List.of()),
                LoginService.job(pid.get())));
    }

    /** The process the daemon's own file names, while it is alive. */
    private static Optional<Long> pid(Path config) {
        try {
            return Optional.of(Long.parseLong(
                            Files.readString(config.resolve(Daemon.PID)).trim()))
                    .filter(pid ->
                            ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isPresent());
        } catch (IOException | NumberFormatException none) {
            return Optional.empty();
        }
    }

    /** Leaves word that the daemon is closing to come back as {@code version}. */
    static void restarting(Path config, String version, Optional<String> job) throws IOException {
        mark(
                config,
                RESTARTING,
                "the daemon closed to restart as syncr " + version + " and does not answer yet",
                log(config, job));
    }

    private static void mark(Path config, String state, String what, Path log) throws IOException {
        Files.writeString(
                config.resolve(MARKER),
                state + "\n" + what + " (see " + log + "; 'syncr daemon start' starts it again)\n");
    }

    /** Where a daemon writes: launchd's own file for its jobs, the usual one otherwise. */
    private static Path log(Path config, Optional<String> job) {
        return config.resolve(job.isPresent() ? "launchd.log" : "daemon.log");
    }

    private static long size(Path log) throws IOException {
        return Files.exists(log) ? Files.size(log) : 0;
    }

    /** For a daemon that is up: whatever the last restart was waiting for has happened. */
    static void clear(Path config) {
        try {
            Files.deleteIfExists(config.resolve(MARKER));
        } catch (IOException kept) {
            // Only a message depends on it, so the daemon goes on.
        }
    }

    /** Why no daemon is running, when that is because a restart did not finish. */
    static Optional<String> note(Path config) {
        try {
            return Files.readAllLines(config.resolve(MARKER)).stream().skip(1).findFirst();
        } catch (IOException none) {
            return Optional.empty();
        }
    }

    private boolean underWay() {
        try {
            Path marker = config.resolve(MARKER);
            return Files.readString(marker).startsWith(RESTARTING)
                    && (pid(config).isPresent()
                            || Files.getLastModifiedTime(marker)
                                    .toInstant()
                                    .isAfter(Instant.now().minus(STARTING)));
        } catch (IOException none) {
            return false;
        }
    }

    static Optional<String> lastLine(Path log, long from) {
        try (var channel = FileChannel.open(log)) {
            long size = channel.size();
            var tail = java.nio.ByteBuffer.allocate((int) Math.min(4096, Math.max(0, size - from)));
            channel.read(tail, size - tail.capacity());
            return new String(tail.array(), java.nio.charset.StandardCharsets.UTF_8)
                    .lines()
                    .map(String::trim)
                    .filter(line -> !line.isEmpty())
                    .reduce((first, second) -> second)
                    .map(line -> line.length() > 300 ? line.substring(0, 300) : line);
        } catch (IOException unreadable) {
            return Optional.empty();
        }
    }
}
