package io.fginc.syncr.engine.peer;

import java.io.IOException;

/** Bounded, payload-free errors. Wire diagnostics never contain peer input or secrets. */
public final class PeerException extends IOException {
    public enum Code {
        NOT_AUTHORIZED,
        KEY_UPDATE_REQUIRED,
        EPOCH_FORK,
        ROOT_REVIEW_REQUIRED,
        UNSUPPORTED_VERSION,
        INVALID_OBJECT,
        NOT_FOUND,
        RESOURCE_LIMIT,
        DISK_FULL,
        RETRY_LATER
    }

    private final Code code;

    public PeerException(Code code) {
        super("peer connection refused: " + code.name());
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
