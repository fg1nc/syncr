package io.fginc.syncr.crypto;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * A 16-byte random identifier (FORMAT.md section 1), rendered as 26 lowercase
 * base32 characters without padding wherever a name is needed.
 */
public record Identifier(byte[] bytes) {

    public static final int LENGTH = 16;
    public static final int ENCODED_LENGTH = 26;
    private static final String ALPHABET = "abcdefghijklmnopqrstuvwxyz234567";

    public Identifier {
        if (bytes.length != LENGTH) {
            throw new IllegalArgumentException("identifier must be " + LENGTH + " bytes");
        }
        bytes = bytes.clone();
    }

    public static Identifier random(RandomSource random) {
        return new Identifier(random.bytes(LENGTH));
    }

    public static Identifier parse(String encoded) {
        if (encoded.length() != ENCODED_LENGTH) {
            throw new FormatException("identifier must be " + ENCODED_LENGTH + " characters");
        }
        byte[] out = new byte[LENGTH];
        int buffer = 0;
        int bits = 0;
        int index = 0;
        for (int i = 0; i < encoded.length(); i++) {
            int value = ALPHABET.indexOf(encoded.charAt(i));
            if (value < 0) {
                throw new FormatException("identifier contains an invalid character");
            }
            buffer = (buffer << 5) | value;
            bits += 5;
            if (bits >= 8) {
                bits -= 8;
                if (index < LENGTH) {
                    out[index++] = (byte) (buffer >> bits);
                }
            }
        }
        if ((buffer & ((1 << bits) - 1)) != 0) {
            throw new FormatException("identifier has non-zero trailing bits");
        }
        return new Identifier(out);
    }

    public String encoded() {
        StringBuilder sb = new StringBuilder(ENCODED_LENGTH);
        int buffer = 0;
        int bits = 0;
        for (byte b : bytes) {
            buffer = (buffer << 8) | (b & 0xff);
            bits += 8;
            while (bits >= 5) {
                bits -= 5;
                sb.append(ALPHABET.charAt((buffer >> bits) & 31));
            }
        }
        if (bits > 0) {
            sb.append(ALPHABET.charAt((buffer << (5 - bits)) & 31));
        }
        return sb.toString();
    }

    /** The first two characters, used as the spreading prefix of the objects namespace. */
    public String prefix() {
        return encoded().substring(0, 2);
    }

    @Override
    public byte[] bytes() {
        return bytes.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Identifier other && Arrays.equals(bytes, other.bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return encoded();
    }

    public String hex() {
        return HexFormat.of().formatHex(bytes);
    }
}
