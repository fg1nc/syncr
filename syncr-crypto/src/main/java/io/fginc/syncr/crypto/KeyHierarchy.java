package io.fginc.syncr.crypto;

import java.nio.charset.StandardCharsets;

/**
 * FORMAT.md section 5:
 * <pre>
 * dataKey   = HKDF(epochRoot, "syncr/v1/data")
 * metaKey   = HKDF(epochRoot, "syncr/v1/meta")
 * objectKey = HKDF(dataKey | metaKey, "syncr/v1/object" || repoId || name)
 * nameKey   = HKDF(epochRoot, "syncr/v1/name")
 * ownerTag  = HKDF(nameKey, "syncr/v1/name" || repoId || actor || random), 4 bytes
 * </pre>
 * Extract uses a zero salt; expand yields 32 bytes.
 */
public final class KeyHierarchy {

    private static final byte[] NO_SALT = new byte[0];
    static final byte[] INFO_DATA = ascii("syncr/v1/data");
    static final byte[] INFO_META = ascii("syncr/v1/meta");
    static final byte[] INFO_OBJECT = ascii("syncr/v1/object");
    static final byte[] INFO_NAME = ascii("syncr/v1/name");
    static final byte[] INFO_RECOVERY = ascii("syncr/v1/recovery");
    static final byte[] INFO_DESCRIPTOR = ascii("syncr/v1/descriptor");

    private final SecretBytes dataKey;
    private final SecretBytes metaKey;
    private final SecretBytes nameKey;
    private final Identifier repoId;

    /** How many bytes of an object's name say who uploaded it. */
    public static final int OWNER_TAG_LENGTH = 4;

    private KeyHierarchy(Identifier repoId, SecretBytes dataKey, SecretBytes metaKey, SecretBytes nameKey) {
        this.repoId = repoId;
        this.dataKey = dataKey;
        this.metaKey = metaKey;
        this.nameKey = nameKey;
    }

    public static KeyHierarchy forEpoch(Identifier repoId, SecretBytes epochRoot) {
        byte[] root = epochRoot.reveal();
        try {
            return new KeyHierarchy(
                    repoId,
                    SecretBytes.adopt(Hkdf.derive(root, NO_SALT, INFO_DATA, Aead.KEY_LENGTH)),
                    SecretBytes.adopt(Hkdf.derive(root, NO_SALT, INFO_META, Aead.KEY_LENGTH)),
                    SecretBytes.adopt(Hkdf.derive(root, NO_SALT, INFO_NAME, Aead.KEY_LENGTH)));
        } finally {
            SecretBytes.wipe(root);
        }
    }

    public Identifier repoId() {
        return repoId;
    }

    /** The key for one object; DATA objects derive from the data key, everything else from the meta key. */
    public SecretBytes objectKey(ObjectKind kind, String name) {
        SecretBytes base = kind == ObjectKind.DATA ? dataKey : metaKey;
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        byte[] info = new byte[INFO_OBJECT.length + Identifier.LENGTH + nameBytes.length];
        System.arraycopy(INFO_OBJECT, 0, info, 0, INFO_OBJECT.length);
        System.arraycopy(repoId.bytes(), 0, info, INFO_OBJECT.length, Identifier.LENGTH);
        System.arraycopy(nameBytes, 0, info, INFO_OBJECT.length + Identifier.LENGTH, nameBytes.length);
        byte[] raw = base.reveal();
        try {
            return SecretBytes.adopt(Hkdf.derive(raw, NO_SALT, info, Aead.KEY_LENGTH));
        } finally {
            SecretBytes.wipe(raw);
        }
    }

    /**
     * Ties an object name to the actor that uploads it. Members can check the tag; to the storage it
     * looks as random as the rest of the name.
     */
    public byte[] ownerTag(Identifier actor, byte[] unique) {
        byte[] info = java.nio.ByteBuffer.allocate(INFO_NAME.length + 2 * Identifier.LENGTH + unique.length)
                .put(INFO_NAME)
                .put(repoId.bytes())
                .put(actor.bytes())
                .put(unique)
                .array();
        byte[] raw = nameKey.reveal();
        try {
            return Hkdf.derive(raw, NO_SALT, info, OWNER_TAG_LENGTH);
        } finally {
            SecretBytes.wipe(raw);
        }
    }

    static SecretBytes deriveWith(SecretBytes ikm, byte[] info) {
        byte[] raw = ikm.reveal();
        try {
            return SecretBytes.adopt(Hkdf.derive(raw, NO_SALT, info, Aead.KEY_LENGTH));
        } finally {
            SecretBytes.wipe(raw);
        }
    }

    public void close() {
        dataKey.close();
        metaKey.close();
        nameKey.close();
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}
