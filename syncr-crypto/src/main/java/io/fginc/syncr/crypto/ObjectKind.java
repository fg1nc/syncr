package io.fginc.syncr.crypto;

/** The {@code kind} byte of a decrypted body (FORMAT.md section 4). */
public enum ObjectKind {
    BOOTSTRAP(0),
    DATA(1),
    MANIFEST(2),
    CHANGESET(3),
    COMMIT(4),
    CHECKPOINT(5),
    MEMBERSHIP(6),
    MAINTENANCE(7),
    RECREATED(8);

    private final int code;

    ObjectKind(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static ObjectKind fromCode(int code) {
        for (ObjectKind kind : values()) {
            if (kind.code == code) {
                return kind;
            }
        }
        throw new FormatException("unknown object kind " + code);
    }
}
