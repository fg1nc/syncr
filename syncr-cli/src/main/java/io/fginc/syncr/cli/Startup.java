package io.fginc.syncr.cli;

import io.fginc.syncr.about.About;
import io.fginc.syncr.engine.Roots;
import io.fginc.syncr.ui.WebUi;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import picocli.CommandLine;

/** Shared by the local web UI, the tray and the CLI. Never accept a launcher or arguments from the browser. */
@CommandLine.Command(name = "login", description = "Show or set what starts at login for this user.")
final class Startup implements java.util.concurrent.Callable<Integer> {
    @CommandLine.Spec
    CommandLine.Model.CommandSpec spec;

    @CommandLine.Parameters(arity = "0..1", paramLabel = "[off|background|desktop]")
    String mode;

    @Override
    public Integer call() throws IOException {
        WebUi.Login settings;
        try {
            settings = configure(mode);
        } catch (IllegalArgumentException ex) {
            throw new CommandLine.ParameterException(spec.commandLine(), ex.getMessage());
        }
        spec.commandLine().getOut().println(settings.mode());
        return Exit.OK;
    }

    private static Path installation() {
        // A release runtime lives in <home>/versions/<version>/runtime.
        Path runtime =
                Path.of(System.getProperty("java.home", "")).toAbsolutePath().normalize();
        if (!runtime.endsWith("runtime")
                || runtime.getParent() == null
                || runtime.getParent().getParent() == null
                || !runtime.getParent().getParent().endsWith("versions")) return null;
        return runtime.getParent().getParent().getParent();
    }

    static synchronized WebUi.Login configure(String requested) throws IOException {
        if (requested != null && !List.of("off", "background", "desktop").contains(requested))
            throw new IllegalArgumentException("choose off, background or desktop");
        Path config = Roots.configDirectory().toAbsolutePath().normalize();
        if (LoginService.supported() && LoginService.executable().isPresent()) {
            return LoginService.configure(LoginService.executable().orElseThrow(), config, requested);
        }
        boolean windows =
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        if (windows && About.nativeImage() && LoginService.executable().isPresent()) {
            return WindowsLogin.configure(LoginService.executable().orElseThrow(), config, requested);
        }
        Path base = installation();
        if (base == null || !Files.isRegularFile(base.resolve(windows ? "service.ps1" : "service.sh")))
            throw new IOException("Start at login requires an installed package or the native app.");
        if (LoginService.supported() && "desktop".equals(requested))
            throw new IOException("Install the Syncr menu bar app to start its icon.");
        String operation = requested == null ? "login-status" : "login-" + requested;
        var command = new ArrayList<String>();
        if (windows) {
            command.addAll(List.of(
                    Path.of(System.getenv("SystemRoot"), "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
                            .toString(),
                    "-NoLogo",
                    "-NoProfile",
                    "-NonInteractive",
                    "-ExecutionPolicy",
                    "Bypass",
                    "-File"));
        }
        command.add(base.resolve(windows ? "service.ps1" : "service.sh").toString());
        command.add(operation);
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("SYNCR_CONFIG", config.toString());
        Process process = builder.start();
        try {
            if (!process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("Login service did not answer in time");
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while updating login service", e);
        }
        String result =
                new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
        if (process.exitValue() != 0) throw new IOException("Login service: " + result);
        String state = result.lines().reduce((a, b) -> b).orElse("");
        if (!List.of("off", "background", "desktop").contains(state))
            throw new IOException("Cannot determine login service state");
        return new WebUi.Login(state, !LoginService.supported());
    }
}
