package io.fginc.syncr.about;

import java.io.Console;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

/**
 * What a program answers to {@code --version}: one line for scripts, then a banner with the logo, the
 * build, the runtime and the system. Plain ASCII; on a terminal, with picocli's {@code @|style text|@}
 * markup, which picocli turns into colors or removes.
 */
public final class About {

    /** Two synchronized folders and the lock between them, then the name and the motto. */
    private static final String LOGO = """
                                                      ___ _   _ _ __   ___ _ __
               ___                   ___             / __| | | | '_ \\ / __| '__|
              |   \\_____     .-.    |   \\_____       \\__ \\ |_| | | | | (__| |
              |         |   _|_|_   |         |      |___/\\__, |_| |_|\\___|_|
              |  =====  |<=|  _  |=>|  =====  |           |___/
              |  ===    |  | (_) |  |  ===    |   ==================================
              |_________|  |_____|  |_________|              Idem ubique
                                                   encrypted folder synchronization
            """;

    /** Width of the folders in {@link #LOGO}; the name starts after it. */
    private static final int FIGURE_WIDTH = 36;

    /** Columns between the borders of the frame; a longer line widens it. */
    private static final int MIN_INNER_WIDTH = 74;

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss xxx");

    private About() {}

    /** The version this program was built as, or {@code dev} without build information. */
    public static String version() {
        return build().getProperty("version", "dev");
    }

    /** The id of the commit this program was built from, or empty without build information. */
    public static String commit() {
        return build().getProperty("commit", "");
    }

    /** When that commit was made: the same commit gives the same archives, so there is no time of the build. */
    public static Optional<Instant> committed() {
        return committed(build());
    }

    private static Optional<Instant> committed(Properties build) {
        String time = build.getProperty("time", "");
        return time.isEmpty() ? Optional.empty() : Optional.of(Instant.ofEpochSecond(Long.parseLong(time)));
    }

    /** True in a GraalVM native image, false on a JVM. */
    public static boolean nativeImage() {
        return System.getProperty("org.graalvm.nativeimage.imagecode") != null;
    }

    /** {@code firstLine}, which scripts read, then the banner. */
    public static String[] lines(String firstLine) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("version", version());
        fields.put("built", built(build(), ZoneId.systemDefault()));
        fields.put("runtime", runtime());
        fields.put("system", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        List<String> lines = new ArrayList<>();
        lines.add(firstLine);
        lines.addAll(banner(fields, isTerminal()));
        return lines.toArray(String[]::new);
    }

    /**
     * The time and id of the commit the program was built from, not the clock of the build: the same
     * commit gives the same archives, byte for byte.
     */
    static String built(Properties build, ZoneId zone) {
        return committed(build)
                .map(time -> TIME.format(time.atZone(zone)) + " (commit " + build.getProperty("commit") + ")")
                .orElse("unknown");
    }

    private static String runtime() {
        String vendor = System.getProperty("java.vendor", "");
        return (nativeImage() ? "native image, Java " : "JVM, Java ")
                + Runtime.version()
                + (vendor.isBlank() ? "" : " (" + vendor + ")");
    }

    /** Picocli may choose colors for a pipe too, from TERM alone: a log or a script must not get them. */
    private static boolean isTerminal() {
        Console console = System.console();
        return console != null && console.isTerminal();
    }

    static List<String> banner(Map<String, String> fields, boolean color) {
        return color
                ? banner(fields)
                : banner(fields).stream().map(About::plain).toList();
    }

    private static String plain(String markup) {
        return markup.replaceAll("@\\|[a-z,]+ (.*?)\\|@", "$1");
    }

    private static List<String> banner(Map<String, String> fields) {
        List<String> logo = LOGO.lines().toList();
        int inner = MIN_INNER_WIDTH;
        for (String line : logo) inner = Math.max(inner, line.length() + 2);
        for (Map.Entry<String, String> field : fields.entrySet()) {
            inner = Math.max(inner, label(field).length() + field.getValue().length() + 2);
        }

        List<String> lines = new ArrayList<>();
        lines.add(border('.', '=', inner));
        lines.add(framed(inner, 0, ""));
        for (String line : logo) {
            int split = Math.min(line.length(), FIGURE_WIDTH);
            String text = styled("bold,yellow", line.substring(0, split)) + styled("bold,cyan", line.substring(split));
            lines.add(framed(inner, line.length(), text));
        }
        lines.add(framed(inner, 0, ""));
        lines.add(border('+', '-', inner));
        for (Map.Entry<String, String> field : fields.entrySet()) {
            String label = label(field);
            lines.add(framed(
                    inner, label.length() + field.getValue().length(), styled("faint", label) + field.getValue()));
        }
        lines.add(border('\'', '=', inner));
        return lines;
    }

    private static String label(Map.Entry<String, String> field) {
        return String.format("   %-8s ", field.getKey());
    }

    private static String border(char corner, char edge, int inner) {
        return styled("faint", corner + String.valueOf(edge).repeat(inner) + corner);
    }

    /** One line between the borders. {@code width}: the columns {@code content} takes, without its markup. */
    private static String framed(int inner, int width, String content) {
        String side = styled("faint", "|");
        return side + content + " ".repeat(inner - width) + side;
    }

    private static String styled(String style, String text) {
        return text.isBlank() ? text : "@|" + style + " " + text + "|@";
    }

    private static Properties build() {
        Properties build = new Properties();
        try (InputStream in = About.class.getResourceAsStream("build.properties")) {
            if (in != null) build.load(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return build;
    }
}
