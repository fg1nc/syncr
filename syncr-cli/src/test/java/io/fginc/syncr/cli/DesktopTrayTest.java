package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class DesktopTrayTest {
    @Test
    void everyStateHasAnImageAtEverySize() {
        for (var message : List.of(
                "Stopped",
                "No folders",
                "Watching",
                "Syncing",
                "Opening folders",
                "Paused",
                "Conflicts",
                "Needs attention",
                "Service unavailable")) {
            var drawing = DesktopTray.drawing(message);
            assertEquals(16, DesktopTray.image(drawing, 16).getWidth(), message);
            assertEquals(24, DesktopTray.image(drawing, 22).getWidth(), message);
            assertEquals(32, DesktopTray.image(drawing, 32).getWidth(), message);
            assertEquals(48, DesktopTray.image(drawing, 64).getWidth(), message);
        }
        assertEquals("attention", DesktopTray.drawing("Conflicts"));
        assertEquals("watching", DesktopTray.drawing("Watching"));
    }
}
