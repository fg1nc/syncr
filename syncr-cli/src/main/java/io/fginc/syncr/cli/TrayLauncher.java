package io.fginc.syncr.cli;

import io.fginc.syncr.about.About;
import io.fginc.syncr.engine.Roots;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import picocli.CommandLine;

/** Keep AWT outside the GraalVM CLI: the native apps bring their own icon, the bundled JVM runs the portable one. */
@CommandLine.Command(name = "tray", description = "Start Syncr with a desktop icon.")
final class TrayLauncher implements java.util.concurrent.Callable<Integer> {
    @CommandLine.Option(names = "--attach", hidden = true)
    boolean attach;

    @Override
    public Integer call() throws IOException {
        var config = Roots.ensureConfigDirectory(Roots.configDirectory());
        if (LoginService.supported()) {
            var binary = LoginService.executable()
                    .map(exe -> exe.resolveSibling("SyncrMenuBar"))
                    .filter(Files::isExecutable)
                    .orElse(Path.of("/Applications/SyncrMenuBar.app/Contents/MacOS/SyncrMenuBar"));
            if (!Files.isExecutable(binary)) throw new IOException("Install SyncrMenuBar.app to use the menu bar");
            new ProcessBuilder(
                            "open",
                            binary.getParent().getParent().getParent().toString(),
                            "--env",
                            "SYNCR_CONFIG=" + config.toAbsolutePath())
                    .start();
            return Exit.OK;
        }
        if (About.nativeImage()) {
            var app = LoginService.executable()
                    .flatMap(WindowsLogin::app)
                    .orElseThrow(() -> new IOException(
                            "The native command has no icon here. Use the Windows app or the package with Java."));
            var start = new ArrayList<>(
                    List.of(app.toString(), "--config", config.toAbsolutePath().toString()));
            if (attach) start.add("--login");
            new ProcessBuilder(start)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                    .getOutputStream()
                    .close();
            return Exit.OK;
        }
        var bin = Path.of(System.getProperty("java.home"), "bin");
        var java = Files.isExecutable(bin.resolve("javaw.exe")) ? bin.resolve("javaw.exe") : bin.resolve("java");
        var args = new ArrayList<>(List.of(
                java.toString(),
                "-Dsyncr.config=" + config.toAbsolutePath(),
                "-cp",
                System.getProperty("java.class.path"),
                "io.fginc.syncr.cli.DesktopTray"));
        if (attach) args.add("--attach");
        new ProcessBuilder(args)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(
                        config.resolve("tray.log").toFile()))
                .start()
                .getOutputStream()
                .close();
        return Exit.OK;
    }
}
