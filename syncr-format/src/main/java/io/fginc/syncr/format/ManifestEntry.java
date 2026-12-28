package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import java.nio.ByteBuffer;

/** One addressed piece of a file: which object, where inside its payload, how long. 56 bytes on the wire. */
public record ManifestEntry(ObjectRef object, int offset, int length) {

    public static final int LENGTH = ObjectRef.LENGTH + 4 + 4;

    public ManifestEntry {
        if (offset < 0 || length < 0) {
            throw new FormatException("negative manifest entry");
        }
    }

    void write(ByteBuffer out) {
        out.put(object.name().bytes()).putInt(offset).putInt(length).put(object.hash());
    }

    static ManifestEntry read(ByteBuffer in) {
        byte[] id = new byte[io.fginc.syncr.crypto.Identifier.LENGTH];
        in.get(id);
        int offset = in.getInt();
        int length = in.getInt();
        byte[] hash = new byte[Sha256.LENGTH];
        in.get(hash);
        return new ManifestEntry(new ObjectRef(new io.fginc.syncr.crypto.Identifier(id), hash), offset, length);
    }
}
