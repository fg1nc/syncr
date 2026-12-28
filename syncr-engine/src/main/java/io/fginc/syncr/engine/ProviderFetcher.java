package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.format.ObjectFetcher;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;

/**
 * Adapts a storage provider to the format layer's fetcher: bounded to B, absence becomes a format
 * failure.
 *
 * <p>A root with two destinations reads from whichever has the object. Retained history is asked
 * first because it is local and holds everything this device captured, including what has not
 * reached the backend yet; the backend answers for what the device has only discovered there and
 * not yet retained. Either way the bytes are the same bytes: an object name means one object.
 */
final class ProviderFetcher implements ObjectFetcher {

    private final StorageProvider provider;
    private final StorageProvider fallback;
    private final WireSize size;

    ProviderFetcher(StorageProvider provider, WireSize size) {
        this(provider, null, size);
    }

    ProviderFetcher(StorageProvider provider, StorageProvider fallback, WireSize size) {
        this.provider = provider;
        this.fallback = fallback == provider ? null : fallback;
        this.size = size;
    }

    @Override
    public byte[] fetch(String namespace, String name) {
        try {
            return read(provider, namespace, name);
        } catch (FormatException | StorageException absentOrUnreachable) {
            if (fallback == null) throw absentOrUnreachable;
            return read(fallback, namespace, name);
        }
    }

    private byte[] read(StorageProvider from, String namespace, String name) {
        try {
            byte[] bytes = from.getBytes(new ObjectKey(namespace, name), size.b());
            if (bytes.length != size.b()) {
                // An upload in progress or an interrupted one: not readable yet, like a missing object.
                throw new FormatException(
                        "incomplete object " + namespace + "/" + name + ": " + bytes.length + " bytes, not B");
            }
            return bytes;
        } catch (StorageException e) {
            if (e.kind() == FailureKind.NOT_FOUND) {
                throw new FormatException("missing object " + namespace + "/" + name, e);
            }
            throw e;
        }
    }
}
