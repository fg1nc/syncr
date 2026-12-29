package io.fginc.syncr.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The per-user login service, as the syncr command can install it for itself.
 *
 * <p>{@code packaging/service.sh} already does this for the jlink distribution,
 * which ships it beside the launcher. A Homebrew install has no such script —
 * the formula installs one executable — and neither does the binary inside the
 * menu bar app, so the only route to "keep syncing after a reboot" was to
 * download a different package. This closes that, and uses the same label and
 * the same LaunchAgent path, so a machine never ends up with two definitions
 * of the same service disagreeing about what to run.
 *
 * <p>Nothing here stores a passphrase. The service starts the daemon exactly as
 * {@code daemon start} does, and a root whose passphrase file is not registered
 * stays unopened with a status that says so.
 */
final class LoginService {

    static final String LABEL = "io.fginc.syncr";

    /** The app's bundle identifier. System Settings uses it to list the login item under the app's name and icon. */
    static final String APP_ID = "io.fginc.syncr.menubar";

    private LoginService() {}

    /** macOS only for now; elsewhere the distribution's script is still the way. */
    static boolean supported() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
    }

    static Path plist() {
        return Path.of(System.getProperty("user.home"), "Library", "LaunchAgents", LABEL + ".plist");
    }

    private static String domain() {
        return "gui/" + uid();
    }

    private static String uid() {
        try {
            Process process =
                    new ProcessBuilder("id", "-u").redirectErrorStream(true).start();
            String out = new String(process.getInputStream().readAllBytes()).trim();
            process.waitFor();
            return out;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("cannot read this user's id", e);
        }
    }

    /**
     * The syncr to run at login: this very executable.
     *
     * <p>Empty when the running process is a JVM rather than a syncr binary.
     * The jlink launcher is a shell script in front of {@code java}, so what a
     * plist built from it would record is a Java runtime and a classpath that
     * the next upgrade moves. That install has {@code service.sh}, which knows
     * how to start it; guessing here would produce an agent that silently stops
     * working, which is worse than declining.
     */
    static Optional<Path> executable() {
        Optional<String> command = ProcessHandle.current().info().command();
        if (command.isEmpty()) {
            return Optional.empty();
        }
        Path path = Path.of(command.get());
        String name = path.getFileName().toString();
        if (name.equals("java") || name.startsWith("java.")) {
            return Optional.empty();
        }
        return Files.isExecutable(path) ? Optional.of(path.toAbsolutePath()) : Optional.empty();
    }

    /** XML text, escaped for a plist string. */
    private static String xml(String raw) {
        return raw.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    /**
     * The agent definition. {@code KeepAlive} only on an unsuccessful exit, so a
     * {@code daemon stop} stays stopped rather than being restarted underneath
     * the person who asked for it, while a crash still comes back.
     *
     * <p>The configuration directory is written in rather than left to the
     * environment: a launchd job does not inherit a login shell, so an
     * XDG_CONFIG_HOME that only a shell profile sets would not reach it, and
     * the daemon would quietly open a different registry from the one the
     * command line just used.
     */
    static String render(Path executable, Path configDir) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0"><dict>
                  <key>Label</key><string>%s</string>
                  <key>ProgramArguments</key><array><string>%s</string><string>daemon</string><string>run</string><string>--no-prompt</string></array>
                  <key>EnvironmentVariables</key><dict><key>SYNCR_CONFIG</key><string>%s</string><key>XDG_CONFIG_HOME</key><string>%s</string></dict>
                  <key>RunAtLoad</key><true/>
                  <key>KeepAlive</key><dict><key>SuccessfulExit</key><false/></dict>
                  <key>ThrottleInterval</key><integer>5</integer>
                  <key>ExitTimeOut</key><integer>45</integer>
                  <key>StandardOutPath</key><string>%s</string>
                  <key>StandardErrorPath</key><string>%s</string>
                  <key>Umask</key><integer>63</integer>
                </dict></plist>
                """.formatted(
                        xml(LABEL),
                        xml(executable.toString()),
                        xml(configDir.toAbsolutePath().normalize().toString()),
                        // XDG_CONFIG_HOME is the parent: the daemon appends "syncr" itself.
                        xml(xdgHome(configDir).toString()),
                        xml(configDir.resolve("launchd.log").toString()),
                        xml(configDir.resolve("launchd.log").toString()));
    }

    /**
     * The directory XDG_CONFIG_HOME must name for the daemon to land on this
     * configuration directory, which is that directory's parent when it is the
     * usual {@code <xdg>/syncr}.
     */
    static Path xdgHome(Path configDir) {
        Path parent = configDir.getParent();
        return "syncr".equals(configDir.getFileName().toString()) && parent != null ? parent : configDir;
    }

    static String renderDesktop(Path app, Path config) {
        return """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0"><dict>
              <key>Label</key><string>%s</string>
              <key>ProgramArguments</key><array><string>%s</string></array>
              <key>EnvironmentVariables</key><dict><key>SYNCR_CONFIG</key><string>%s</string></dict>
              <key>AssociatedBundleIdentifiers</key><string>%s</string>
              <key>RunAtLoad</key><true/>
            </dict></plist>
            """.formatted(LABEL, xml(app.toString()), xml(config.toString()), APP_ID);
    }

    static io.fginc.syncr.ui.WebUi.Login configure(Path executable, Path config, String requested) throws IOException {
        Path app = executable.resolveSibling("SyncrMenuBar");
        if (!Files.isExecutable(app)) app = Path.of("/Applications/Syncr.app/Contents/MacOS/SyncrMenuBar");
        boolean desktop = Files.isExecutable(app);
        Path file = plist();
        if (requested != null) {
            if (Files.isSymbolicLink(file)) throw new IOException("refusing linked login item");
            if ("off".equals(requested)) {
                // Booting out a loaded job also terminates the current daemon.
                // Removing its definition alone affects the next login.
                Files.deleteIfExists(file);
            } else {
                if ("desktop".equals(requested) && !desktop) throw new IOException("Install Syncr.app first");
                Files.createDirectories(file.getParent());
                Files.createDirectories(config);
                Path temp = Files.createTempFile(file.getParent(), ".syncr-", ".tmp");
                try {
                    Files.writeString(
                            temp,
                            "desktop".equals(requested) ? renderDesktop(app, config) : render(executable, config));
                    launchctl("enable", domain() + "/" + LABEL);
                    Files.move(
                            temp,
                            file,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(temp);
                }
            }
        }
        var program = installedProgram();
        String mode = program.isEmpty() ? "off" : program.get().endsWith("/SyncrMenuBar") ? "desktop" : "background";
        return new io.fginc.syncr.ui.WebUi.Login(mode, desktop);
    }

    /** Runs launchctl, returning its combined output; a non-zero status throws. */
    static String launchctl(String... args) throws IOException {
        List<String> command = new java.util.ArrayList<>(List.of("launchctl"));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String out = new String(process.getInputStream().readAllBytes()).trim();
        int status;
        try {
            status = process.waitFor();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted waiting for launchctl", interrupted);
        }
        if (status != 0) {
            throw new IOException("launchctl " + String.join(" ", args) + " failed (" + status + ")"
                    + (out.isEmpty() ? "" : ": " + out));
        }
        return out;
    }

    static boolean loaded() {
        try {
            launchctl("print", domain() + "/" + LABEL);
            return true;
        } catch (IOException notLoaded) {
            return false;
        }
    }

    /** Writes the agent and enables it for the next login. */
    static void install(Path executable, Path configDir) throws IOException {
        Path plist = plist();
        Files.createDirectories(plist.getParent());
        Files.createDirectories(configDir);
        Files.writeString(plist, render(executable, configDir));
        // enable is separate from bootstrap: a label a person disabled by hand
        // stays disabled through a bootstrap, and that is a confusing way to
        // discover that an install "did nothing".
        launchctl("enable", domain() + "/" + LABEL);
    }

    static void start() throws IOException {
        if (loaded()) {
            launchctl("kickstart", domain() + "/" + LABEL);
        } else {
            launchctl("bootstrap", domain(), plist().toString());
        }
    }

    /** The launchd job whose own process this is, not one of its children; empty for any other process. */
    static Optional<String> job(long pid) {
        if (!supported()) return Optional.empty();
        try {
            if (jobPid(launchctl("print", domain() + "/" + LABEL))
                    .filter(p -> p == pid)
                    .isPresent()) return Optional.of(LABEL);
        } catch (IOException notLoaded) {
            // It can still be a job somebody defined under another label.
        }
        try {
            return listed(launchctl("list"), pid);
        } catch (IOException unavailable) {
            return Optional.empty();
        }
    }

    /** The process in what {@code launchctl print} says of a job, while it has one. */
    static Optional<Long> jobPid(String printed) {
        var line = java.util.regex.Pattern.compile("(?m)^\\s*pid = (\\d+)$").matcher(printed);
        return line.find() ? Optional.of(Long.parseLong(line.group(1))) : Optional.empty();
    }

    /** The label of a process in what {@code launchctl list} prints: pid, last status and label. */
    static Optional<String> listed(String jobs, long pid) {
        return jobs.lines()
                .map(line -> line.trim().split("\\s+", 3))
                .filter(job -> job.length == 3 && job[0].equals(Long.toString(pid)))
                .map(job -> job[2])
                .findFirst();
    }

    /**
     * Has launchd start this service's daemon again after a clean stop.
     *
     * @param ran the program the loaded job was running. When it is not {@code executable}, launchd
     *     still holds a definition that names it, and loads the current one instead.
     * @return false when there is no definition left that starts the daemon, so launchd cannot
     */
    static boolean restart(Path executable, Path config, Path ran) throws IOException {
        if (executable.equals(ran)) {
            String job = domain() + "/" + LABEL;
            try {
                launchctl("kickstart", job);
            } catch (IOException refused) {
                // launchd can have started it by itself in the meantime.
                if (jobPid(launchctl("print", job)).isEmpty()) throw refused;
            }
            return true;
        }
        Optional<String> program = installedProgram();
        if (loaded()) launchctl("bootout", domain() + "/" + LABEL);
        if (program.isEmpty() || program.get().endsWith("/SyncrMenuBar")) return false;
        if (!program.get().equals(executable.toString())) {
            if (!DaemonUpdate.sameInstallation(executable, Path.of(program.get()))) return false;
            install(executable, config);
        }
        // bootout answers before launchd has let the label go, and until then bootstrap is refused.
        for (int attempt = 1; ; attempt++) {
            try {
                launchctl("bootstrap", domain(), plist().toString());
                return true;
            } catch (IOException busy) {
                if (attempt == 10) throw busy;
                try {
                    Thread.sleep(500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw busy;
                }
            }
        }
    }

    static void uninstall() throws IOException {
        if (loaded()) {
            launchctl("bootout", domain() + "/" + LABEL);
        }
        Files.deleteIfExists(plist());
    }

    /** What an installed agent runs, for a command that has to say what it would replace. */
    static Optional<String> installedProgram() {
        Path plist = plist();
        if (!Files.isRegularFile(plist)) {
            return Optional.empty();
        }
        try {
            String text = Files.readString(plist);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                            "<key>ProgramArguments</key>\\s*<array>\\s*<string>([^<]*)</string>")
                    .matcher(text);
            return m.find() ? Optional.of(m.group(1)) : Optional.of("(unreadable)");
        } catch (IOException unreadable) {
            return Optional.of("(unreadable)");
        }
    }
}
