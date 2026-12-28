package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** SHA-256 helpers and the hex convention for {@code Content.digest}. */
public final class Sha256 {

    public static final int LENGTH = 32;

    private Sha256() {}

    public static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static byte[] of(byte[] bytes) {
        return newDigest().digest(bytes);
    }

    public static String hex(byte[] digest) {
        return HexFormat.of().formatHex(digest);
    }

    /** Parses the 64-hex-character form used in {@code Content.digest}. */
    public static byte[] fromHex(String hex) {
        if (hex.length() != LENGTH * 2) {
            throw new FormatException("digest must be 64 hex characters");
        }
        try {
            return HexFormat.of().parseHex(hex);
        } catch (IllegalArgumentException e) {
            throw new FormatException("digest is not hex", e);
        }
    }
}
