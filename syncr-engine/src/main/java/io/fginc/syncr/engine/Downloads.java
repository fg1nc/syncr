package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.format.ObjectFetcher;
import io.fginc.syncr.format.ObjectRef;
import java.lang.ref.SoftReference;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Hands verified wire bytes from one backend poll to changeset decoding and the following apply.
 * Neither a dependency check nor a verifier reads from this buffer. A miss simply costs a GET.
 */
final class Downloads {
    // All roots in the process share this ceiling. A key retains neither a workspace nor its keys.
    static final int BUDGET_BYTES = 32 << 20;
    private static final LinkedHashMap<Key, Entry> RECENT = new LinkedHashMap<>();
    private static int held;

    private record Key(Downloads owner, String namespace, String name) {}
    // The usual 1 MiB wire array plus its header occupies two whole regions under G1
    // on a small heap. Keep short chunks instead while the rest of the poll is running.
    private record Entry(Object batch, int size, SoftReference<byte[][]> wire) {
        private static final int CHUNK = 256 << 10;

        static Entry pack(Object batch, byte[] bytes) {
            byte[][] chunks = new byte[Math.ceilDiv(bytes.length, CHUNK)][];
            for (int i = 0; i < chunks.length; i++) {
                chunks[i] = Arrays.copyOfRange(bytes, i * CHUNK, Math.min(bytes.length, (i + 1) * CHUNK));
            }
            return new Entry(batch, bytes.length, new SoftReference<>(chunks));
        }

        byte[] unpack() {
            byte[][] chunks = wire.get();
            if (chunks == null) return null;
            byte[] bytes = new byte[size];
            int offset = 0;
            for (byte[] chunk : chunks) {
                System.arraycopy(chunk, 0, bytes, offset, chunk.length);
                offset += chunk.length;
            }
            return bytes;
        }
    }

    /** Always go to the provider, even for an object also named by the previous commit. */
    Optional<ObjectFetcher> verify(ObjectFetcher source, List<ObjectRef> dependencies, int width) {
        // Parallel calls require distinct keys. Repeating a key cannot excuse a different hash.
        Map<Identifier, ObjectRef> unique = new LinkedHashMap<>();
        for (ObjectRef ref : dependencies) {
            ObjectRef previous = unique.putIfAbsent(ref.name(), ref);
            if (previous != null && !previous.equals(ref)) return Optional.empty();
        }
        Object batch = new Object();
        boolean complete = false;
        try {
            complete = Transfers.all(List.copyOf(unique.values()), width, ref -> {
                try {
                    byte[] wire = source.fetchVerified(ref);
                    remember(batch, new Key(this, ref.namespace(), ref.name().encoded()), wire);
                    return true;
                } catch (FormatException missingOrDamaged) {
                    return false;
                }
            });
            // A page absent from this commit's dependency list still needs a fresh read.
            return complete ? Optional.of(replay(source, batch)) : Optional.empty();
        } finally {
            if (!complete) clear();
        }
    }

    /** Apply can consume data from any of the commits checked in this poll. */
    ObjectFetcher forApply(ObjectFetcher source) {
        return replay(source, null);
    }

    private ObjectFetcher replay(ObjectFetcher source, Object batch) {
        return (namespace, name) -> {
            Entry entry;
            synchronized (RECENT) {
                entry = RECENT.get(new Key(this, namespace, name));
            }
            if (entry != null && (batch == null || entry.batch() == batch)) {
                byte[] bytes = entry.unpack();
                if (bytes != null) return bytes;
            }
            return source.fetch(namespace, name);
        };
    }

    private static void remember(Object batch, Key key, byte[] wire) {
        if (wire.length > BUDGET_BYTES) return;
        Entry packed = Entry.pack(batch, wire);
        synchronized (RECENT) {
            Entry old = RECENT.remove(key);
            if (old != null) held -= old.size();
            while (held + wire.length > BUDGET_BYTES) {
                held -= RECENT.pollFirstEntry().getValue().size();
            }
            RECENT.put(key, packed);
            held += wire.length;
        }
    }

    void clear() {
        synchronized (RECENT) {
            RECENT.entrySet().removeIf(item -> {
                if (item.getKey().owner() != this) return false;
                held -= item.getValue().size();
                return true;
            });
        }
    }
}
