package io.fginc.syncr.crypto;

/**
 * Bytes that are not a valid syncr object under the given key and identity:
 * wrong length, magic, version, padding, bound, or an authentication failure.
 * The message never includes key material or plaintext.
 */
public class FormatException extends RuntimeException {

    public FormatException(String message) {
        super(message);
    }

    public FormatException(String message, Throwable cause) {
        super(message, cause);
    }
}
