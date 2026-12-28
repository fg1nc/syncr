package io.fginc.syncr.state.h2;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** Forks a JVM running a test main class on the test classpath and reads its stdout until a condition holds. */
final class ChildProcess {

    record Run(List<String> lines, int exitCode) {}

    private ChildProcess() {}

    /** Runs {@code main} until {@code stopWhen} matches a line (then kills it) or it exits by itself. */
    static Run run(Class<?> main, Predicate<String> stopWhen, String... args) throws Exception {
        String java = ProcessHandle.current().info().command().orElseThrow();
        String classpath = System.getProperty("probe.classpath", System.getProperty("java.class.path"));
        List<String> command = new ArrayList<>(List.of(java, "-cp", classpath, main.getName()));
        command.addAll(List.of(args));
        Process child = new ProcessBuilder(command).redirectErrorStream(true).start();
        List<String> lines = new ArrayList<>();
        boolean killed = false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(child.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
                if (stopWhen.test(line)) {
                    killed = true;
                    child.destroyForcibly();
                    break;
                }
            }
        } finally {
            child.destroyForcibly();
            child.waitFor(30, TimeUnit.SECONDS);
        }
        return new Run(lines, killed ? -1 : child.exitValue());
    }

    static Path arg(String[] args, int index) {
        return Path.of(args[index]);
    }
}
