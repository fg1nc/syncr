package io.fginc.syncr.benchmark;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The measurements, with the machine that produced them. A number without its hardware, its
 * corpus and the commit it was measured at cannot be compared with the next one, which is the
 * only thing a benchmark is for.
 */
final class Report {

    private static final List<Map<String, Object>> scenarios = new ArrayList<>();

    private Report() {}

    static synchronized void add(String name, Map<String, Object> values) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("scenario", name);
        entry.putAll(values);
        scenarios.add(entry);
        System.out.println("[benchmark] " + entry);
    }

    static synchronized void write(Path file) throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("utc", java.time.Instant.now().toString());
        root.put("source_commit", git("rev-parse", "HEAD"));
        root.put("source_dirty", !git("status", "--porcelain").isEmpty());
        root.put("os", System.getProperty("os.name"));
        root.put("os_version", System.getProperty("os.version"));
        root.put("architecture", System.getProperty("os.arch"));
        root.put("processors", Runtime.getRuntime().availableProcessors());
        root.put("max_heap_bytes", Runtime.getRuntime().maxMemory());
        root.put("java", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));
        root.put("scenarios", scenarios);
        Files.createDirectories(file.getParent());
        Files.writeString(file, json(root) + "\n", StandardCharsets.UTF_8);
        System.out.println("[benchmark] wrote " + file.toAbsolutePath());
    }

    /** The commit is what makes a run repeatable; a dirty tree says the numbers are provisional. */
    private static String git(String... arguments) {
        try {
            List<String> command = new ArrayList<>(List.of("git"));
            command.addAll(List.of(arguments));
            Process process = new ProcessBuilder(command)
                    .directory(Path.of("").toAbsolutePath().toFile())
                    .redirectErrorStream(true)
                    .start();
            String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return process.waitFor() == 0 ? out.trim() : "";
        } catch (IOException | InterruptedException unavailable) {
            if (unavailable instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return "";
        }
    }

    /** A deterministic writer, as tools/costmodel.py has: the report is read by both people and diffs. */
    static String json(Object value) {
        return switch (value) {
            case null -> "null";
            case Map<?, ?> map ->
                map.entrySet().stream()
                        .map(e -> json(String.valueOf(e.getKey())) + ":" + json(e.getValue()))
                        .collect(java.util.stream.Collectors.joining(",", "{", "}"));
            case Iterable<?> iterable -> {
                List<String> parts = new ArrayList<>();
                iterable.forEach(item -> parts.add(json(item)));
                yield parts.stream().collect(java.util.stream.Collectors.joining(",", "[", "]"));
            }
            case Number number -> number.toString();
            case Boolean bool -> bool.toString();
            default -> {
                StringBuilder sb = new StringBuilder("\"");
                for (char c : String.valueOf(value).toCharArray()) {
                    switch (c) {
                        case '"' -> sb.append("\\\"");
                        case '\\' -> sb.append("\\\\");
                        case '\n' -> sb.append("\\n");
                        case '\r' -> sb.append("\\r");
                        case '\t' -> sb.append("\\t");
                        default -> {
                            if (c < ' ') {
                                sb.append(String.format("\\u%04x", (int) c));
                            } else {
                                sb.append(c);
                            }
                        }
                    }
                }
                yield sb.append('"').toString();
            }
        };
    }
}
