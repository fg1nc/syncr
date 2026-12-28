package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import java.util.Arrays;

/** Where a reader gets wire bytes from; the engine adapts a storage provider or a local cache. */
@FunctionalInterface
public interface ObjectFetcher {

    /** The complete wire object, or a {@link FormatException} if it is not available. */
    byte[] fetch(String namespace, String name);

    /** Optional hint after adjacent matches. Only fresh reads in this publication may be reused. */
    default void prefetch(java.util.List<ManifestEntry> entries, int start) {}

    /** Fetches and checks the hash a reference carries before anything else looks at the bytes. */
    default byte[] fetchVerified(ObjectRef ref) {
        byte[] bytes = fetch(ref.namespace(), ref.name().encoded());
        if (!Arrays.equals(Sha256.of(bytes), ref.hash())) {
            throw new FormatException("object " + ref.name() + " does not match its referenced hash");
        }
        return bytes;
    }
}
