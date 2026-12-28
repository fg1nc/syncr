package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class DesktopHealthTest {
    @Test
    void duplicatesDoNotInflateRateOrReduceAnotherDestinationsRemainder() {
        var clock = new AtomicLong();
        var meter = new TransferActivity(clock::get);
        try (var upload = meter.start("backend", "Uploading", "objects", 3, 300);
                var peer = meter.start("peer", "Receiving", "objects", 2, 200)) {
            upload.finished("a", 100);
            upload.finished("a", 100);
            peer.finished("a", 100);
            assertTrue(meter.json().contains("\"rate\":null"));
            clock.set(2_000_000_000L);
            assertTrue(meter.json().contains("\"remaining\":2,\"bytes\":200,\"rate\":50,\"eta\":4"));
            assertTrue(meter.json().contains("\"remaining\":1,\"bytes\":100,\"rate\":50,\"eta\":2"));
        }
        assertEquals("[]", meter.json());
        try (var retry = meter.start("backend", "Uploading", "objects", 2, 200)) {
            retry.finished("a", 100);
            assertTrue(meter.json().contains("\"remaining\":1,\"bytes\":100,\"rate\":null"));
        }
        var scan = meter.unknown("local", "Scanning");
        assertTrue(meter.json().contains("\"remaining\":null,\"bytes\":null"));
        scan.close();
        assertEquals("[]", meter.json());
    }

    @Test
    void onlySustainedOutagesRaiseAnAlertAndCredentialsNeverLeaveTheClassifier() {
        var health = new DesktopHealth();
        var offline = List.of(new Destination("peer", Destination.State.OFFLINE, 1, null, "offline"));
        assertTrue(health.conditions(offline, 0, 0, "", 1000).isEmpty());
        assertEquals(List.of("failure"), health.conditions(offline, 0, 0, "", 61000));
        assertEquals(
                List.of("conflict", "access"),
                health.conditions(offline, 1, 3, "expired credentials /secret.txt", 62000));
        assertTrue(health.conditions(List.of(), 0, 0, "", 63000).isEmpty());
        assertTrue(health.conditions(offline, 0, 0, "", 64000).isEmpty());
        assertTrue(DesktopHealth.low(0L));
        assertFalse(DesktopHealth.low(null));
        assertFalse(DesktopHealth.low(1024L << 20));
    }
}
