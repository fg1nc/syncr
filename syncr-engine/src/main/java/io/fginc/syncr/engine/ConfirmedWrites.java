package io.fginc.syncr.engine;

import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.util.Arrays;

/** Read back control records and checkpoint pages before reporting their publication as successful. */
final class ConfirmedWrites {
    private ConfirmedWrites() {}

    static void put(StorageProvider provider, ObjectKey key, byte[] bytes, String what) {
        if (provider.put(key, bytes) == PutOutcome.FAILED) {
            throw new EngineException("cannot write " + what);
        }
        byte[] stored;
        try {
            stored = provider.getBytes(key, bytes.length);
        } catch (StorageException e) {
            throw new EngineException(what + " upload is unconfirmed; preserve and retry the identical bytes", e);
        }
        if (!Arrays.equals(bytes, stored)) {
            throw new EngineException(what + " readback differs from the uploaded bytes; refusing to acknowledge it");
        }
    }
}
