package io.fginc.syncr.format;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The membership record round-trips, names its epoch, fences precisely and rejects damage. */
class MembershipRecordTest {

    @Test
    void roundTripsAndFences() {
        RandomSource random = RandomSource.secure();
        Identifier repo = Identifier.random(random);
        Identifier owner = Identifier.random(random);
        Identifier kept = Identifier.random(random);
        Identifier gone = Identifier.random(random);
        byte[] root = random.bytes(32);
        byte[] h5 = Sha256.of(new byte[] {5});
        MembershipRecord.Retired retired = new MembershipRecord.Retired(gone, 2, 5, h5);
        MembershipRecord m =
                new MembershipRecord(repo, 2, owner, root.clone(), List.of(owner, kept), List.of(retired), 99L);
        byte[] bytes = m.encode();
        MembershipRecord back = MembershipRecord.decode(bytes);
        assertEquals(repo, back.repoId());
        assertEquals(2, back.epoch());
        assertEquals(owner, back.actor());
        assertArrayEquals(root, back.previousEpochRoot());
        assertEquals(List.of(owner, kept), back.retained());
        assertEquals(1, back.retired().size());
        assertEquals(gone, back.retired().getFirst().actor());
        assertEquals(5, back.retired().getFirst().lastSeq());
        assertEquals(99L, back.displayTimestamp());
        assertEquals("0000000002", back.name());
        assertEquals(2, MembershipRecord.epochOf("0000000002"));
        assertEquals(-1, MembershipRecord.epochOf("2"));
        assertEquals(-1, MembershipRecord.epochOf("bootstrap"));

        assertFalse(retired.fences(4, Sha256.of(new byte[] {4})), "history below the fence is accepted");
        assertFalse(retired.fences(5, h5), "the fence commit itself is accepted");
        assertTrue(retired.fences(5, Sha256.of(new byte[] {6})), "another object under the fence name is a fork");
        assertTrue(retired.fences(6, Sha256.of(new byte[] {6})), "anything above is rejected");
        MembershipRecord.Retired never = new MembershipRecord.Retired(gone, 2, 0, new byte[32]);
        assertTrue(never.fences(1, h5), "an actor that never published has nothing accepted");

        byte[] longer = java.util.Arrays.copyOf(bytes, bytes.length + 1);
        assertThrows(FormatException.class, () -> MembershipRecord.decode(longer));
        byte[] shorter = java.util.Arrays.copyOf(bytes, bytes.length - 1);
        assertThrows(FormatException.class, () -> MembershipRecord.decode(shorter));
        assertThrows(
                FormatException.class,
                () -> new MembershipRecord(repo, 1, owner, root, List.of(), List.of(), 0L),
                "epoch 1 is the bootstrap's, never a record's");
        assertThrows(FormatException.class, () -> new MembershipRecord.Retired(gone, 1, 0, new byte[32]));
        assertThrows(
                FormatException.class,
                () -> new MembershipRecord(repo, 2, owner, new byte[31], List.of(), List.of(), 0L));
    }
}
