package io.fginc.syncr.format;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectKind;

/**
 * A wire object ready for upload: exactly B bytes, with the namespace and
 * name it must be stored under and the hash references will carry.
 */
public record SealedObject(ObjectKind kind, String namespace, String name, byte[] bytes, byte[] hash) {

    public SealedObject {
        bytes = bytes.clone();
        hash = hash.clone();
    }

    /** Only for objects in the {@code objects} namespace, whose names are identifiers. */
    public ObjectRef ref() {
        return new ObjectRef(Identifier.parse(name), hash);
    }

    @Override
    public byte[] bytes() {
        return bytes.clone();
    }

    @Override
    public byte[] hash() {
        return hash.clone();
    }

    @Override
    public String toString() {
        return kind + " " + namespace + "/" + name;
    }
}
