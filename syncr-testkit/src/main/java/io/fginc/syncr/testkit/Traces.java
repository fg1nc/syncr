package io.fginc.syncr.testkit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Persists and reloads failing scenarios so a failure can be replayed exactly. */
public final class Traces {

    private Traces() {}

    public static Path directory() {
        return Path.of(System.getProperty("simulator.traceDir", "build/simulator"));
    }

    /** Writes seed, config, steps and the run trace; returns the file. */
    public static Path persist(String name, long seed, FaultConfig config, List<Step> steps, Simulation.Result result) {
        Path file = directory().resolve(name + "-" + seed + ".txt");
        List<String> lines = new ArrayList<>();
        lines.add("seed " + seed);
        lines.add("config " + config);
        lines.add("result " + result.message());
        lines.add("faults " + result.stats());
        lines.add("steps");
        steps.forEach(s -> lines.add("  " + s));
        lines.add("trace");
        result.trace().forEach(t -> lines.add("  " + t));
        try {
            Files.createDirectories(file.getParent());
            Files.write(file, lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("cannot persist trace " + file, e);
        }
        return file;
    }

    /** Reads the steps back from a persisted trace. */
    public static List<Step> loadSteps(Path file) {
        List<Step> steps = new ArrayList<>();
        boolean inSteps = false;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.equals("steps")) {
                    inSteps = true;
                } else if (line.equals("trace")) {
                    break;
                } else if (inSteps) {
                    steps.add(Step.parse(line));
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot read trace " + file, e);
        }
        return steps;
    }
}
