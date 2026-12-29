package io.fginc.syncr.crypto;

/**
 * Well-formed bytes in a format this version does not implement. When
 * {@link #newer()} is true the object is not damaged: keep it, stop writing to
 * the repository, and read it again after an update (FORMAT.md section 11).
 */
public final class UnsupportedFormatException extends FormatException {

    private static final long serialVersionUID = 1L;

    private final boolean newer;

    private UnsupportedFormatException(String message, boolean newer) {
        super(message);
        this.newer = newer;
    }

    /** Refuses every major but {@link ObjectEnvelope#FORMAT_MAJOR}; {@code what} names the object in the message. */
    public static void requireMajor(String what, int major) {
        if (major > ObjectEnvelope.FORMAT_MAJOR) {
            throw new UnsupportedFormatException(
                    what + " uses format " + major
                            + ", written by a newer version of syncr; update syncr on this device",
                    true);
        }
        if (major < ObjectEnvelope.FORMAT_MAJOR) {
            throw new UnsupportedFormatException(
                    what + " uses format " + major
                            + ", which this version of syncr no longer reads; set the folder up again with a new repository",
                    false);
        }
    }

    /** Refuses every set flag, for a record without optional features. */
    public static void requireNoFlags(String what, int flags) {
        requireFlags(what, flags, 0);
    }

    /** Refuses every set flag outside {@code known}, the ones this version implements for that record. */
    public static void requireFlags(String what, int flags, int known) {
        int unknown = flags & ~known;
        if (unknown != 0) {
            throw new UnsupportedFormatException(
                    what + " needs features this version does not have (flags " + Integer.toHexString(unknown)
                            + "), written by a newer version of syncr; update syncr on this device",
                    true);
        }
    }

    public boolean newer() {
        return newer;
    }
}
