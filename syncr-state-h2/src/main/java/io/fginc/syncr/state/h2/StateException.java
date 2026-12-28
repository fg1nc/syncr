package io.fginc.syncr.state.h2;

/** Local state could not be opened or updated. */
public class StateException extends RuntimeException {

    public StateException(String message) {
        super(message);
    }

    public StateException(String message, Throwable cause) {
        super(message, cause);
    }

    /** Another process already owns this root's database. */
    public static final class RootAlreadyOwned extends StateException {
        public RootAlreadyOwned(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The database is behind the incarnation marker, or the marker is missing:
     * continuity of the actor sequence cannot be proved, so resuming the old
     * incarnation is refused. Open with {@link StateStore#openRecovering} to
     * retire it and continue under a fresh actor.
     */
    public static final class RolledBack extends StateException {
        public RolledBack(String message) {
            super(message);
        }
    }
}
