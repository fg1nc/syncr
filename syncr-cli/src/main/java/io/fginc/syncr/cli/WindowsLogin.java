package io.fginc.syncr.cli;

import io.fginc.syncr.ui.WebUi;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Start at login for the native Windows app, which has no {@code service.ps1} beside it.
 *
 * <p>It registers the same per-user task, under the same name, as {@code packaging/service.ps1}: a
 * computer with both installations has one definition of what starts, not two daemons racing for one
 * socket. The task runs {@code SyncrTray.exe} in both modes, because {@code syncr.exe} is a console
 * program and would leave a console window open for as long as the daemon runs.
 */
final class WindowsLogin {

    static final String APP = "SyncrTray.exe";

    private WindowsLogin() {}

    /** The app that carries this executable, when there is one. */
    static Optional<Path> app(Path executable) {
        return Optional.of(executable.resolveSibling(APP)).filter(Files::isRegularFile);
    }

    static WebUi.Login configure(Path executable, Path config, String requested) throws IOException {
        String sid = sid();
        String task = "syncr-" + sid;
        if ("off".equals(requested)) {
            if (query(task).isPresent()) check(system("schtasks.exe", "/Delete", "/TN", task, "/F"));
        } else if (requested != null) {
            Path app = app(executable).orElseThrow(WindowsLogin::noApp);
            Path file = Files.createTempFile("syncr-task", ".xml");
            try {
                Files.write(file, encoded(render(app, config, sid, requested)));
                check(system("schtasks.exe", "/Create", "/TN", task, "/XML", file.toString(), "/F"));
            } finally {
                Files.deleteIfExists(file);
            }
        }
        String mode = query(task).map(WindowsLogin::mode).orElse("off");
        if ("off".equals(mode) && app(executable).isEmpty()) throw noApp();
        return new WebUi.Login(mode, true);
    }

    private static IOException noApp() {
        return new IOException("Start at login requires " + APP + " in the same folder as syncr.exe.");
    }

    /** schtasks reads little-endian UTF-16 behind its mark; Java's plain UTF_16 writes the other order. */
    static byte[] encoded(String xml) {
        return ("\uFEFF" + xml).getBytes(StandardCharsets.UTF_16LE);
    }

    static String render(Path app, Path config, String sid, String mode) {
        String arguments =
                ("desktop".equals(mode) ? "--login" : "--background") + " --config " + quote(config.toString());
        return """
                <?xml version="1.0" encoding="UTF-16"?>
                <Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
                  <RegistrationInfo><Description>Syncr encrypted folder synchronization for the current user</Description></RegistrationInfo>
                  <Triggers><LogonTrigger><Enabled>true</Enabled><UserId>%s</UserId></LogonTrigger></Triggers>
                  <Principals><Principal id="SyncrUser"><UserId>%s</UserId><LogonType>InteractiveToken</LogonType><RunLevel>LeastPrivilege</RunLevel></Principal></Principals>
                  <Settings><MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy><DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries><StopIfGoingOnBatteries>false</StopIfGoingOnBatteries><StartWhenAvailable>true</StartWhenAvailable><ExecutionTimeLimit>PT0S</ExecutionTimeLimit><RestartOnFailure><Interval>PT1M</Interval><Count>3</Count></RestartOnFailure></Settings>
                  <Actions Context="SyncrUser"><Exec><Command>%s</Command><Arguments>%s</Arguments></Exec></Actions>
                </Task>
                """.formatted(sid, sid, xml(app.toString()), xml(arguments));
    }

    /** A Windows path holds no quote; a backslash before the closing one would escape it. */
    private static String quote(String path) {
        return "\"" + path + (path.endsWith("\\") ? "\\" : "") + "\"";
    }

    private static String xml(String raw) {
        return raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** What a registered task starts, whichever of the two installations wrote it. */
    static String mode(String task) {
        Matcher settings =
                Pattern.compile("<Settings>.*?</Settings>", Pattern.DOTALL).matcher(task);
        if (settings.find() && settings.group().contains("<Enabled>false</Enabled>")) return "off";
        Matcher arguments =
                Pattern.compile("<Arguments>(.*?)</Arguments>", Pattern.DOTALL).matcher(task);
        String started = arguments.find() ? arguments.group(1) : "";
        return started.startsWith("--login") || started.endsWith(" -WithTray") ? "desktop" : "background";
    }

    private static Optional<String> query(String task) throws IOException {
        Result found = system("schtasks.exe", "/Query", "/TN", task, "/XML");
        return found.code() == 0 ? Optional.of(found.output()) : Optional.empty();
    }

    private static String sid() throws IOException {
        Result user = system("whoami.exe", "/user", "/fo", "csv", "/nh");
        Matcher sid = Pattern.compile("S-1-[0-9-]+").matcher(user.output());
        if (user.code() != 0 || !sid.find()) throw new IOException("Windows did not say who is signed in.");
        return sid.group();
    }

    private record Result(int code, String output) {}

    private static void check(Result result) throws IOException {
        if (result.code() != 0) throw new IOException("Task Scheduler refused: " + result.output());
    }

    /** Runs a program of Windows itself, by its full path: never one that a PATH entry puts in front. */
    private static Result system(String program, String... arguments) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getenv("SystemRoot"), "System32", program).toString());
        command.addAll(List.of(arguments));
        Path output = Files.createTempFile("syncr-login", ".txt");
        try {
            Process process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            process.getOutputStream().close();
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException(program + " did not answer in time");
            }
            // Only ASCII is looked for in here, and a native image does not carry the console's code page.
            String said = new String(Files.readAllBytes(output), StandardCharsets.US_ASCII);
            return new Result(process.exitValue(), said.strip());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while asking " + program, e);
        } finally {
            Files.deleteIfExists(output);
        }
    }
}
