package io.fginc.syncr.model;

import java.util.Objects;

/**
 * Logical identity of file bytes as the model sees it: an integrity digest and
 * the true length. The format layer maps this to an authenticated manifest.
 */
public record Content(String digest, long length) {

    public Content {
        Objects.requireNonNull(digest, "digest");
        if (digest.isBlank()) {
            throw new IllegalArgumentException("digest must not be blank");
        }
        if (length < 0) {
            throw new IllegalArgumentException("length must not be negative: " + length);
        }
    }
}
