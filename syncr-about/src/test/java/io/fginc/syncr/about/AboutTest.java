package io.fginc.syncr.about;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class AboutTest {

    @Test
    void theFrameIsClosedAndWidensForALongValue() {
        for (String value : List.of("1.2.3", "v".repeat(120))) {
            List<String> lines = About.banner(Map.of("version", value), false);
            int width = lines.getFirst().length();
            assertTrue(lines.stream().allMatch(line -> line.length() == width), String.join("\n", lines));
            assertTrue(lines.stream().anyMatch(line -> line.startsWith("|   version  " + value)));
        }
    }

    @Test
    void theBuildIsTheCommitInTheZoneOfThisComputer() {
        Properties build = new Properties();
        assertEquals("unknown", About.built(build, ZoneId.of("UTC")));
        build.setProperty("time", "1798104041");
        build.setProperty("commit", "0123456789ab");
        assertEquals("2026-12-24 10:20:41 +01:00 (commit 0123456789ab)", About.built(build, ZoneId.of("Europe/Paris")));
    }

    @Test
    void theFirstLineIsLeftAsGiven() {
        String[] lines = About.lines("syncr 1.2.3 [jvm]");
        assertEquals("syncr 1.2.3 [jvm]", lines[0]);
        assertTrue(String.join("\n", lines).contains("\n|   runtime  JVM, Java "));
    }

    @Test
    void onlyATerminalGetsTheMarkup() {
        Map<String, String> fields = Map.of("version", "1.2.3");
        assertTrue(String.join("\n", About.banner(fields, true)).contains("@|bold,cyan "));
        assertTrue(About.banner(fields, false).stream().noneMatch(line -> line.contains("@") || line.contains("|@")));
    }
}
