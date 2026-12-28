package io.fginc.syncr.format;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The re-creation pointer and acknowledgment round-trip and refuse each other's type and damage. */
class RecreatedRecordTest {

    @Test
    void pointerAndAckRoundTrip() {
        RandomSource random = RandomSource.secure();
        Identifier repo = Identifier.random(random);
        Identifier actor = Identifier.random(random);
        Identifier target = Identifier.random(random);
        RecreatedRecord.Pointer pointer = new RecreatedRecord.Pointer(
                repo,
                2,
                actor,
                1234L,
                target,
                262_144,
                "sftp",
                Map.of("root", "/srv/syncr/" + target.encoded(), "host", "example.org", "user", "syncr"));
        RecreatedRecord.Pointer back = RecreatedRecord.Pointer.decode(pointer.encode());
        assertEquals(pointer, back);
        assertEquals("sftp", back.providerId());
        assertEquals("example.org", back.providerConfig().get("host"));

        RecreatedRecord.Ack ack = new RecreatedRecord.Ack(repo, 2, actor, 5678L, target);
        assertEquals(ack, RecreatedRecord.Ack.decode(ack.encode()));
        assertEquals(actor.encoded(), ack.name());

        assertThrows(FormatException.class, () -> RecreatedRecord.Ack.decode(pointer.encode()));
        assertThrows(FormatException.class, () -> RecreatedRecord.Pointer.decode(ack.encode()));
        byte[] longer = java.util.Arrays.copyOf(pointer.encode(), pointer.encode().length + 1);
        assertThrows(FormatException.class, () -> RecreatedRecord.Pointer.decode(longer));
        byte[] shorter = java.util.Arrays.copyOf(ack.encode(), ack.encode().length - 1);
        assertThrows(FormatException.class, () -> RecreatedRecord.Ack.decode(shorter));
    }
}
