package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.format.ObjectFetcher;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A packed object holds many files, so materialising a folder asks for it once per file. What is
 * asserted here is the arithmetic that makes that one read instead of many, and the two things
 * the cache must not do: remember a failure, or grow without a bound.
 */
class CachedFetcherTest {

    /** Counts what reached the backend, and hands back the name as its bytes. */
    private static final class Counting implements ObjectFetcher {
        final List<String> asked = new ArrayList<>();
        String missing = "";

        @Override
        public byte[] fetch(String namespace, String name) {
            asked.add(namespace + "/" + name);
            if (name.equals(missing)) {
                throw new FormatException("missing object " + namespace + "/" + name);
            }
            return name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    @Test
    void thesameObjectIsReadOnceHoweverManyFilesLiveInIt() {
        Counting backend = new Counting();
        CachedFetcher fetcher = new CachedFetcher(backend, new WireSize(WireSize.MIN));

        for (int file = 0; file < 50; file++) {
            assertArrayEquals(
                    "pack".getBytes(java.nio.charset.StandardCharsets.UTF_8), fetcher.fetch("objects", "pack"));
        }

        assertEquals(List.of("objects/pack"), backend.asked, "fifty files in one pack, one read");
        assertEquals(49, fetcher.hits());
        assertEquals(1, fetcher.misses());
    }

    @Test
    void thecacheIsBoundedAndTheOldestObjectGoesFirst() {
        Counting backend = new Counting();
        // B at its smallest gives the most slots; MAX_SLOTS is the ceiling whatever B is.
        CachedFetcher fetcher = new CachedFetcher(backend, new WireSize(WireSize.MIN));

        for (int i = 0; i < CachedFetcher.MAX_SLOTS + 1; i++) {
            fetcher.fetch("objects", "object-" + i);
        }
        // The first one has been evicted; the second is still there.
        fetcher.fetch("objects", "object-1");
        fetcher.fetch("objects", "object-0");

        assertEquals(CachedFetcher.MAX_SLOTS + 2, backend.asked.size(), backend.asked.toString());
        assertEquals("objects/object-0", backend.asked.getLast(), "the eldest was re-read, the recent one was not");
    }

    /**
     * An object that is not readable yet — an upload still in flight on a weak backend — is
     * retried on the next pass and must be asked for again rather than answered from a
     * remembered failure.
     */
    @Test
    void afailureIsNotRemembered() {
        Counting backend = new Counting();
        backend.missing = "later";
        CachedFetcher fetcher = new CachedFetcher(backend, new WireSize(WireSize.MIN));

        assertThrows(FormatException.class, () -> fetcher.fetch("objects", "later"));
        assertThrows(FormatException.class, () -> fetcher.fetch("objects", "later"));
        backend.missing = "";
        assertArrayEquals("later".getBytes(java.nio.charset.StandardCharsets.UTF_8), fetcher.fetch("objects", "later"));

        assertEquals(3, backend.asked.size(), "every attempt reached the backend");
        assertEquals(0, fetcher.hits());
    }

    /**
     * B can be larger than the whole budget. One slot is still kept: a pass re-fetching the same
     * 64 MiB pack for every file in it is the case the cache exists for.
     */
    @Test
    void alargeObjectSizeStillLeavesOneSlot() {
        Counting backend = new Counting();
        CachedFetcher fetcher = new CachedFetcher(backend, new WireSize(WireSize.MAX));

        fetcher.fetch("objects", "huge");
        fetcher.fetch("objects", "huge");

        assertEquals(1, backend.asked.size());
        assertEquals(1, fetcher.hits());
    }
}
