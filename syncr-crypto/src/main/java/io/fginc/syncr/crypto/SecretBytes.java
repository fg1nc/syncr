package io.fginc.syncr.crypto;

import java.security.MessageDigest;
import java.util.Arrays;

/**
 * Key material: fixed length, compared in constant time, never rendered,
 * wiped on {@link #close()}. Callers copy out only for the JCA calls that
 * need a raw array and wipe that copy too.
 */
public final class SecretBytes implements AutoCloseable {

    private final byte[] bytes;
    private boolean wiped;

    private SecretBytes(byte[] bytes) {
        this.bytes = bytes;
    }

    /** Takes ownership of {@code bytes}; the caller must not keep a reference. */
    public static SecretBytes adopt(byte[] bytes) {
        return new SecretBytes(bytes);
    }

    public static SecretBytes copyOf(byte[] bytes) {
        return new SecretBytes(bytes.clone());
    }

    public int length() {
        return bytes.length;
    }

    /** A fresh copy for a JCA call; wipe it afterwards. */
    public byte[] reveal() {
        checkLive();
        return bytes.clone();
    }

    public boolean matches(SecretBytes other) {
        checkLive();
        other.checkLive();
        return MessageDigest.isEqual(bytes, other.bytes);
    }

    private void checkLive() {
        if (wiped) {
            throw new IllegalStateException("secret has been wiped");
        }
    }

    @Override
    public void close() {
        Arrays.fill(bytes, (byte) 0);
        wiped = true;
    }

    @Override
    public String toString() {
        return "SecretBytes[" + bytes.length + " bytes, redacted]";
    }

    /** Deliberately identity-based: two secrets are compared with {@link #matches}, never by accident. */
    @Override
    public boolean equals(Object o) {
        return this == o;
    }

    @Override
    public int hashCode() {
        return System.identityHashCode(this);
    }

    static void wipe(byte[] bytes) {
        Arrays.fill(bytes, (byte) 0);
    }
}
