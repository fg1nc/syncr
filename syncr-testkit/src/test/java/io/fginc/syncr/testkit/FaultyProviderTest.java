package io.fginc.syncr.testkit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.StorageException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** The fake provider's individual weaknesses, each one pinned. */
class FaultyProviderTest {

    private final VirtualClock clock = new VirtualClock();
    private final SharedStore store = new SharedStore();
    private final FaultStats stats = new FaultStats();

    private FaultyProvider provider(FaultConfig cfg, long seed) {
        return new FaultyProvider(store, clock, new Random(seed), cfg, stats);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void healthyRoundTripAndPagination() {
        FaultyProvider p = provider(FaultConfig.none(), 1);
        for (int i = 0; i < 9; i++) {
            assertEquals(PutOutcome.CONFIRMED, p.put(new ObjectKey("commits", "k" + i), bytes("v" + i)));
        }
        List<String> names = new ArrayList<>();
        Optional<String> token = Optional.empty();
        int pages = 0;
        do {
            ListPage page = p.list("commits", token);
            names.addAll(page.names());
            token = page.nextToken();
            pages++;
        } while (token.isPresent());
        assertEquals(9, names.size());
        assertEquals(3, pages, "page size 4 over 9 names");
        assertArrayEquals(bytes("v3"), p.getBytes(new ObjectKey("commits", "k3"), 1 << 20));
        assertThrows(StorageException.class, () -> p.getBytes(new ObjectKey("commits", "missing"), 1 << 20));
    }

    @Test
    void differentBytesUnderOneKeyIsAClientBug() {
        FaultyProvider p = provider(FaultConfig.none(), 1);
        p.put(new ObjectKey("commits", "k"), bytes("one"));
        assertThrows(StorageException.class, () -> p.put(new ObjectKey("commits", "k"), bytes("two")));
        assertEquals(
                PutOutcome.CONFIRMED, p.put(new ObjectKey("commits", "k"), bytes("one")), "identical retry is fine");
    }

    @Test
    void visibilityDelayHidesThenReveals() {
        FaultConfig cfg = new FaultConfig(0, 0, 0, 0, 0, 1.0, 3, 0, 0, 0, 0, 4);
        FaultyProvider p = provider(cfg, 5);
        ObjectKey key = new ObjectKey("commits", "late");
        assertEquals(PutOutcome.CONFIRMED, p.put(key, bytes("payload")));
        assertTrue(p.list("commits", Optional.empty()).names().isEmpty(), "not listed yet");
        StorageException e = assertThrows(StorageException.class, () -> p.getBytes(key, 1 << 20));
        assertEquals(FailureKind.NOT_FOUND, e.kind());
        clock.advance(3);
        assertEquals(List.of("late"), p.list("commits", Optional.empty()).names());
        assertArrayEquals(bytes("payload"), p.getBytes(key, 1 << 20));
    }

    @Test
    void truncatedUploadCompletesWithAnIdenticalRetry() {
        FaultConfig cfg = new FaultConfig(0, 0, 0, 0, 1.0, 0, 3, 0, 0, 0, 0, 4);
        FaultyProvider p = provider(cfg, 9);
        ObjectKey key = new ObjectKey("commits", "cut");
        byte[] full = CommitCodec.encode(List.of());
        p.put(key, full);
        byte[] partial = p.getBytes(key, 1 << 20);
        assertTrue(partial.length < full.length, "visible truncated");
        assertTrue(CommitCodec.decode(partial).isEmpty(), "a truncated commit does not decode");
        p.put(key, full);
        assertArrayEquals(full, p.getBytes(key, 1 << 20), "identical retry completes it");
    }

    @Test
    void partitionsEndAndHealingClearsThem() {
        FaultConfig cfg = new FaultConfig(1.0, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 4);
        FaultyProvider p = provider(cfg, 3);
        assertThrows(StorageException.class, () -> p.list("commits", Optional.empty()));
        p.heal();
        assertTrue(p.list("commits", Optional.empty()).names().isEmpty());
        assertEquals(1, stats.count(FaultStats.Kind.PARTITION));
    }
}
