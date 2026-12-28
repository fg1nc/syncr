package io.fginc.syncr.format;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.crypto.WireSize;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The maintenance intent and acknowledgment round-trip, name themselves, and refuse each other's type. */
class MaintenanceRecordTest {

    @Test
    void intentAndAckRoundTrip() {
        RandomSource random = RandomSource.secure();
        Identifier repo = Identifier.random(random);
        Identifier actor = Identifier.random(random);
        List<Identifier> candidates = List.of(Identifier.random(random), Identifier.random(random));
        MaintenanceRecord.Intent intent = new MaintenanceRecord.Intent(repo, 2, actor, 7, 1234L, candidates);
        MaintenanceRecord.Intent back = MaintenanceRecord.Intent.decode(intent.encode());
        assertEquals(intent, back);
        assertEquals("0000000007", intent.name());
        assertEquals(7, MaintenanceRecord.seqOf("0000000007"));
        assertEquals(-1, MaintenanceRecord.seqOf("7"));
        assertEquals("maintenance/acks/0000000007", MaintenanceRecord.acksNamespace(7));

        MaintenanceRecord.Ack ack = new MaintenanceRecord.Ack(repo, 2, actor, 7, 5678L, 41, 1234L);
        assertEquals(ack, MaintenanceRecord.Ack.decode(ack.encode()));
        assertEquals(actor.encoded(), ack.name());
        assertEquals("maintenance/acks/0000000007", ack.namespace());

        assertThrows(FormatException.class, () -> MaintenanceRecord.Ack.decode(intent.encode()), "type byte differs");
        assertThrows(FormatException.class, () -> MaintenanceRecord.Intent.decode(ack.encode()));
        byte[] longer = java.util.Arrays.copyOf(intent.encode(), intent.encode().length + 1);
        assertThrows(FormatException.class, () -> MaintenanceRecord.Intent.decode(longer));
        assertThrows(FormatException.class, () -> new MaintenanceRecord.Intent(repo, 2, actor, 0, 0L, List.of()));
        int fits = MaintenanceRecord.capacity(new WireSize(WireSize.MIN).payloadCapacity());
        assertTrue(fits > 10_000 && fits < 20_000, "a 256 KiB object names about 16k candidates: " + fits);
    }
}
