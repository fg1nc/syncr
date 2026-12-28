package io.fginc.syncr.engine.peer;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/** Local authority adapter. Implementations must use verified retained control state, never remote claims. */
public interface PeerRepository {
    record Open(
            String repoId,
            int formatMajor,
            int B,
            int epoch,
            String bootstrapHash,
            String actorId,
            String storeGeneration,
            boolean locked) {
        public Open {
            try {
                PeerWire.validate(json(repoId, formatMajor, B, epoch, bootstrapHash, actorId, storeGeneration, locked));
            } catch (PeerException e) {
                throw new IllegalArgumentException("invalid local OPEN", e);
            }
        }

        private static Map<String, Object> json(
                String repoId,
                int format,
                int b,
                int epoch,
                String hash,
                String actor,
                String generation,
                boolean locked) {
            return PeerWire.message(
                    "OPEN",
                    "repoId",
                    repoId,
                    "formatMajor",
                    format,
                    "B",
                    b,
                    "epoch",
                    epoch,
                    "bootstrapHash",
                    hash,
                    "actorId",
                    actor,
                    "storeGeneration",
                    generation,
                    "keyState",
                    locked ? "LOCKED" : "UNLOCKED");
        }

        public Map<String, Object> json() {
            return json(repoId, formatMajor, B, epoch, bootstrapHash, actorId, storeGeneration, locked);
        }

        public static Open from(Map<String, Object> m) {
            return new Open(
                    PeerWire.string(m, "repoId"),
                    PeerWire.integer(m, "formatMajor"),
                    PeerWire.integer(m, "B"),
                    PeerWire.integer(m, "epoch"),
                    PeerWire.string(m, "bootstrapHash"),
                    PeerWire.string(m, "actorId"),
                    PeerWire.string(m, "storeGeneration"),
                    PeerWire.string(m, "keyState").equals("LOCKED"));
        }
    }

    @FunctionalInterface
    interface Writer {
        void writeTo(OutputStream out) throws IOException;
    }

    record Control(String hash, int B, Writer writer) {
        public Control {
            PeerWire.hex(hash, 32);
            new io.fginc.syncr.crypto.WireSize(B);
        }
    }

    Path root();

    Open open() throws IOException;
    /** Returns a disposable derived HMAC key, never the epoch root. Caller wipes it. */
    byte[] authKey() throws IOException;
    /** Durably raise floor / preserve conflicting same-epoch hash before any other work. */
    void observe(Open peer) throws IOException;
    /** No nonnull refusal permits AUTH/data. KEY_UPDATE_REQUIRED still permits exact encrypted controls. */
    PeerException.Code refusal() throws IOException;

    Set<String> retiredActors() throws IOException;

    Control control(String namespace, String name) throws IOException;

    AutoCloseable onChange(Runnable callback);
}
