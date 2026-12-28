package io.fginc.syncr.engine;

/** A user-facing failure of an engine operation; the message is safe to print. */
public class EngineException extends RuntimeException {

    public EngineException(String message) {
        super(message);
    }

    public EngineException(String message, Throwable cause) {
        super(message, cause);
    }
}
