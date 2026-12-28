package io.fginc.syncr.crypto;

/** The repository's B and the sizes derived from it (FORMAT.md sections 2 and 3). */
public record WireSize(int b) {

    public static final int DEFAULT = 1_048_576;
    public static final int MIN = 262_144;
    public static final int MAX = 67_108_864;
    public static final int GRANULARITY = 65_536;

    /** Magic, version, reserved and nonce before the ciphertext. */
    public static final int ENVELOPE_HEADER = 24;
    /** Kind, flags, reserved and payload length inside the ciphertext. */
    public static final int BODY_HEADER = 8;

    public WireSize {
        if (b < MIN || b > MAX || b % GRANULARITY != 0) {
            throw new FormatException("B must be a multiple of 64 KiB between 256 KiB and 64 MiB");
        }
    }

    public static WireSize defaults() {
        return new WireSize(DEFAULT);
    }

    /** Ciphertext length, without the tag. */
    public int ciphertextLength() {
        return b - ENVELOPE_HEADER - Aead.TAG_LENGTH;
    }

    /** P: the most payload bytes one object carries. */
    public int payloadCapacity() {
        return ciphertextLength() - BODY_HEADER;
    }
}
