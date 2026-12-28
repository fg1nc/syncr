package io.fginc.syncr.format;

import io.fginc.syncr.crypto.Identifier;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * A reference to an object in the {@code objects} namespace: its identifier
 * and the SHA-256 of its complete wire bytes. 48 bytes on the wire.
 */
public record ObjectRef(Identifier name, byte[] hash) {

    public static final int LENGTH = Identifier.LENGTH + Sha256.LENGTH;

    public ObjectRef {
        if (hash.length != Sha256.LENGTH) {
            throw new IllegalArgumentException("hash must be 32 bytes");
        }
        hash = hash.clone();
    }

    public String namespace() {
        return ObjectSealer.objectsNamespace(name);
    }

    void write(ByteBuffer out) {
        out.put(name.bytes()).put(hash);
    }

    static ObjectRef read(ByteBuffer in) {
        byte[] id = new byte[Identifier.LENGTH];
        in.get(id);
        byte[] hash = new byte[Sha256.LENGTH];
        in.get(hash);
        return new ObjectRef(new Identifier(id), hash);
    }

    @Override
    public byte[] hash() {
        return hash.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ObjectRef other && name.equals(other.name) && Arrays.equals(hash, other.hash);
    }

    @Override
    public int hashCode() {
        return name.hashCode() * 31 + Arrays.hashCode(hash);
    }

    @Override
    public String toString() {
        return name + "#" + Sha256.hex(hash).substring(0, 8);
    }
}
