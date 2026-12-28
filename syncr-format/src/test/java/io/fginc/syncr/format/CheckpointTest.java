package io.fginc.syncr.format;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The checkpoint root round-trips and rejects damage. */
class CheckpointTest {

    @Test
    void roundTripsAndRefusesTrailingBytes() {
        RandomSource random = RandomSource.secure();
        Identifier repo = Identifier.random(random);
        Identifier a = Identifier.random(random);
        Identifier b = Identifier.random(random);
        byte[] h1 = Sha256.of(new byte[] {1});
        byte[] h2 = Sha256.of(new byte[] {2});
        ObjectRef root = new ObjectRef(Identifier.random(random), Sha256.of(new byte[] {3}));
        Checkpoint c = new Checkpoint(
                repo,
                1,
                a,
                7,
                List.of(new Checkpoint.Frontier(a, 7, h1), new Checkpoint.Frontier(b, 3, h2)),
                root,
                42,
                1234L);
        byte[] bytes = c.encode();
        Checkpoint back = Checkpoint.decode(bytes);
        assertEquals(c.repoId(), back.repoId());
        assertEquals(7, back.seq());
        assertEquals(2, back.frontier().size());
        assertArrayEquals(h2, back.frontier().get(1).wireHash());
        assertEquals(root, back.changesetRoot());
        assertEquals(42, back.versionCount());
        assertEquals("checkpoints/" + a.encoded(), back.namespace());
        assertEquals("00000000000000000007", back.name());
        byte[] longer = java.util.Arrays.copyOf(bytes, bytes.length + 1);
        assertThrows(FormatException.class, () -> Checkpoint.decode(longer));
        assertThrows(FormatException.class, () -> new Checkpoint.Frontier(a, 0, h1));
    }
}
