package io.fginc.syncr.format;

import io.fginc.syncr.crypto.ActorKey;
import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectKind;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The signed form of every record an actor writes, kinds 4 to 8 (FORMAT.md
 * section 8): the record, the writer's public key, and a signature over the
 * kind and the record. Every member holds the repository keys, so encryption
 * alone does not say which of them wrote a record; this does.
 */
public final class SignedRecord {

    /** What signing adds to a record. */
    public static final int OVERHEAD = ActorKey.PUBLIC_LENGTH + ActorKey.SIGNATURE_LENGTH;

    private static final byte[] DOMAIN = "syncr/v2/record".getBytes(StandardCharsets.US_ASCII);

    private SignedRecord() {}

    /** A record whose signature was verified; compare {@code signer} with the actor the record names. */
    public record Opened(Identifier signer, byte[] record) {}

    public static byte[] sign(ActorKey key, ObjectKind kind, byte[] record) {
        return ByteBuffer.allocate(record.length + OVERHEAD)
                .put(record)
                .put(key.publicKey())
                .put(key.sign(message(kind, record)))
                .array();
    }

    /** Verifies before the caller parses a single byte of the record. */
    public static Opened open(ObjectKind kind, byte[] payload) {
        int length = payload.length - OVERHEAD;
        if (length < 0) {
            throw new FormatException(kind + " record carries no signature");
        }
        byte[] record = Arrays.copyOf(payload, length);
        byte[] publicKey = Arrays.copyOfRange(payload, length, length + ActorKey.PUBLIC_LENGTH);
        byte[] signature = Arrays.copyOfRange(payload, length + ActorKey.PUBLIC_LENGTH, payload.length);
        if (!ActorKey.verify(publicKey, message(kind, record), signature)) {
            throw new FormatException(kind + " record signature does not verify");
        }
        return new Opened(ActorKey.actorOf(publicKey), record);
    }

    private static byte[] message(ObjectKind kind, byte[] record) {
        return ByteBuffer.allocate(DOMAIN.length + 1 + record.length)
                .put(DOMAIN)
                .put((byte) kind.code())
                .put(record)
                .array();
    }
}
