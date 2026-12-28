package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.format.ObjectFetcher;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Remembers the objects one pass has already fetched. Packing puts many small files inside a
 * single B-byte object, which is what makes publishing them cheap; without this, materialising
 * them asks for that object once per file that lives in it, and on a remote backend each of those
 * is a round trip and B bytes over the wire.
 *
 * <p>Short-lived by design: an instance belongs to one apply or one restore and is discarded with
 * it. Objects are immutable under their names, so nothing here can go stale inside a pass, and
 * nothing is held between them.
 *
 * <p>Verification deliberately does not use it. Proving that a backend still holds the bytes
 * means reading them from the backend; a verifier served from memory would report on its own
 * cache. The same goes for checkpoint validation.
 *
 * <p>Not thread-safe, and not meant to be: a pass runs under its root's lock.
 */
final class CachedFetcher implements ObjectFetcher {

    /**
     * Roughly the bytes an instance may hold, since every entry is exactly B. Several roots can be
     * applying at once, each with its own pass, so this is per pass and deliberately small.
     */
    static final int BUDGET_BYTES = 16 << 20;

    /** More slots than this buys little: a pack's members are materialised close together. */
    static final int MAX_SLOTS = 16;

    private final ObjectFetcher delegate;
    private final Map<String, byte[]> recent;
    private int hits;
    private int misses;

    CachedFetcher(ObjectFetcher delegate, WireSize size) {
        this.delegate = delegate;
        // One slot is kept even when B alone exceeds the budget: a pass that re-fetches the same
        // 64 MiB pack for every file inside it is exactly the case this exists for, and one held
        // object is no more than the one the restore already has in hand.
        int slots = Math.max(1, Math.min(MAX_SLOTS, BUDGET_BYTES / size.b()));
        this.recent = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                return size() > slots;
            }
        };
    }

    @Override
    public byte[] fetch(String namespace, String name) {
        String key = namespace + "/" + name;
        byte[] cached = recent.get(key);
        if (cached != null) {
            hits++;
            return cached;
        }
        // A failure is not remembered: an object that was not readable yet is asked for again.
        byte[] bytes = delegate.fetch(namespace, name);
        misses++;
        recent.put(key, bytes);
        return bytes;
    }

    /** What the pass saved, for a caller that reports on it. */
    int hits() {
        return hits;
    }

    int misses() {
        return misses;
    }
}
