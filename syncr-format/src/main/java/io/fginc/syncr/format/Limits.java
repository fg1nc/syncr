package io.fginc.syncr.format;

/** FORMAT.md section 9. A record that violates a bound is refused at write time and quarantined at read time. */
public final class Limits {

    public static final int PATH_BYTES = 4096;
    public static final int VECTOR_ENTRIES = 4096;
    public static final int PARENTS = 255;
    public static final int ATTRIBUTES = 32;
    public static final int ATTRIBUTE_KEY_BYTES = 64;
    public static final int ATTRIBUTE_VALUE_BYTES = 1024;
    public static final int CHANGESET_DEPTH = 3;
    public static final int DEPENDENCIES = 1 << 24;
    /** Manifest entries kept inside the version record before continuation pages take over. */
    public static final int INLINE_MANIFEST_ENTRIES = 64;

    private Limits() {}
}
