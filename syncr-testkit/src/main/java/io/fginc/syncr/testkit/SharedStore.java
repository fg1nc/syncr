package io.fginc.syncr.testkit;

import io.fginc.syncr.storage.spi.ObjectKey;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/** The repository every {@link FaultyProvider} of a simulation shares: objects with their visibility and completion times. */
final class SharedStore {

    /** A stored object; before {@code completeAt} readers see only the first {@code visibleLength} bytes. */
    static final class Stored {
        final byte[] bytes;
        long visibleAt;
        long completeAt;
        int visibleLength;

        Stored(byte[] bytes, long visibleAt, long completeAt, int visibleLength) {
            this.bytes = bytes;
            this.visibleAt = visibleAt;
            this.completeAt = completeAt;
            this.visibleLength = visibleLength;
        }

        byte[] view(long now) {
            return now >= completeAt ? bytes : Arrays.copyOf(bytes, visibleLength);
        }
    }

    // Every map access and Stored mutation holds this SharedStore monitor.
    final Map<ObjectKey, Stored> objects = new LinkedHashMap<>();

    /** Per namespace, how many times a direct entry was stored; the change token of a real backend's directory. */
    final Map<String, Long> generations = new java.util.HashMap<>();

    /** Called before every object request, outside this monitor; see {@link MemoryStores#intercept}. */
    volatile MemoryStores.Interceptor interceptor = MemoryStores.Interceptor.NONE;

    void touched(String namespace) {
        generations.merge(namespace, 1L, Long::sum);
    }

    /** Every complete object regardless of visibility: the ground truth the oracle reads. */
    synchronized Map<ObjectKey, byte[]> allComplete() {
        Map<ObjectKey, byte[]> out = new LinkedHashMap<>();
        objects.forEach((k, s) -> out.put(k, s.bytes));
        return out;
    }
}
