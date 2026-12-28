package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectEnvelope;
import io.fginc.syncr.crypto.UnsupportedFormatException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * The two MAINTENANCE records (FORMAT.md section 8, kind 7) of the
 * quiescence barrier. An {@link Intent} is a proposed sweep: the objects a
 * collector found unreachable at one moment, numbered so acknowledgments
 * refer to it. An {@link Ack} is one member saying it has no publication
 * in flight that could still reference any of them. Objects the intent
 * does not name are never touched by its sweep, so anything uploaded
 * after the intent, by anyone, is safe by construction.
 */
public final class MaintenanceRecord {

    public static final String INTENTS = "maintenance/intents";
    public static final String ACKS = "maintenance/acks";
    public static final int MAX_CANDIDATES = 1_000_000;
    private static final int TYPE_INTENT = 1;
    private static final int TYPE_ACK = 2;
    private static final int COMMON = Identifier.LENGTH + 2 + 4 + 1 + 4 + Identifier.LENGTH + 8 + 8;

    private MaintenanceRecord() {}

    public static String name(long seq) {
        return String.format("%010d", seq);
    }

    /** The sequence a name in the intents namespace denotes, or -1 when it is not one. */
    public static long seqOf(String name) {
        if (name.length() != 10 || !name.chars().allMatch(Character::isDigit)) {
            return -1;
        }
        try {
            return Long.parseLong(name);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public static String acksNamespace(long seq) {
        return ACKS + "/" + name(seq);
    }

    /** How many candidates fit in one intent for a payload of {@code capacity} bytes. */
    public static int capacity(int payloadCapacity) {
        return Math.min(MAX_CANDIDATES, (payloadCapacity - SignedRecord.OVERHEAD - COMMON - 4) / Identifier.LENGTH);
    }

    /** A proposed sweep: the unreachable objects (by name; they live under {@code objects/<xx>}) at proposal time. */
    public record Intent(
            Identifier repoId,
            int epoch,
            Identifier actor,
            long seq,
            long displayTimestamp,
            List<Identifier> candidates) {
        public Intent {
            if (seq < 1) {
                throw new FormatException("intent sequence must be positive");
            }
            if (candidates.size() > MAX_CANDIDATES) {
                throw new FormatException("too many candidates");
            }
            candidates = List.copyOf(candidates);
        }

        public String name() {
            return MaintenanceRecord.name(seq);
        }

        public byte[] encode() {
            ByteBuffer out = ByteBuffer.allocate(COMMON + 4 + candidates.size() * Identifier.LENGTH);
            common(out, repoId, TYPE_INTENT, epoch, actor, seq, displayTimestamp);
            out.putInt(candidates.size());
            for (Identifier c : candidates) {
                out.put(c.bytes());
            }
            return out.array();
        }

        public static Intent decode(byte[] payload) {
            return FormatParsing.decode("MaintenanceRecord Intent", () -> decodePayload(payload));
        }

        private static Intent decodePayload(byte[] payload) {
            ByteBuffer in = ByteBuffer.wrap(payload);
            Header h = header(in, TYPE_INTENT);
            int count = in.getInt();
            if (count < 0 || count > MAX_CANDIDATES || count > in.remaining() / Identifier.LENGTH) {
                throw new FormatException("candidate count out of bounds");
            }
            List<Identifier> candidates = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                candidates.add(RecordCodec.readId(in));
            }
            if (in.hasRemaining()) {
                throw new FormatException("trailing bytes in maintenance intent");
            }
            return new Intent(h.repoId(), h.epoch(), h.actor(), h.seq(), h.timestamp(), candidates);
        }
    }

    /**
     * One member's acknowledgment of an intent: nothing in flight on its
     * side, its last published sequence, and the intent's own timestamp so
     * an acknowledgment of an earlier intent that happened to carry the
     * same number counts for nothing.
     */
    public record Ack(
            Identifier repoId,
            int epoch,
            Identifier actor,
            long seq,
            long displayTimestamp,
            long lastPublished,
            long intentTimestamp) {
        public Ack {
            if (seq < 1) {
                throw new FormatException("intent sequence must be positive");
            }
        }

        public String namespace() {
            return acksNamespace(seq);
        }

        public String name() {
            return actor.encoded();
        }

        public byte[] encode() {
            ByteBuffer out = ByteBuffer.allocate(COMMON + 16);
            common(out, repoId, TYPE_ACK, epoch, actor, seq, displayTimestamp);
            out.putLong(lastPublished);
            out.putLong(intentTimestamp);
            return out.array();
        }

        public static Ack decode(byte[] payload) {
            return FormatParsing.decode("MaintenanceRecord Ack", () -> decodePayload(payload));
        }

        private static Ack decodePayload(byte[] payload) {
            ByteBuffer in = ByteBuffer.wrap(payload);
            Header h = header(in, TYPE_ACK);
            if (in.remaining() != 16) {
                throw new FormatException("maintenance ack length is wrong");
            }
            long last = in.getLong();
            long intentTimestamp = in.getLong();
            return new Ack(h.repoId(), h.epoch(), h.actor(), h.seq(), h.timestamp(), last, intentTimestamp);
        }
    }

    private record Header(Identifier repoId, int epoch, Identifier actor, long seq, long timestamp) {}

    private static void common(
            ByteBuffer out, Identifier repoId, int type, int epoch, Identifier actor, long seq, long timestamp) {
        out.put(repoId.bytes());
        out.putShort((short) ObjectEnvelope.FORMAT_MAJOR);
        out.putInt(0); // mandatory feature flags
        out.put((byte) type);
        out.putInt(epoch);
        out.put(actor.bytes());
        out.putLong(seq);
        out.putLong(timestamp);
    }

    private static Header header(ByteBuffer in, int expectedType) {
        if (in.remaining() < COMMON) {
            throw new FormatException("maintenance record too short");
        }
        Identifier repoId = RecordCodec.readId(in);
        int major = in.getShort() & 0xffff;
        UnsupportedFormatException.requireMajor("the maintenance record", major);
        int flags = in.getInt();
        UnsupportedFormatException.requireNoFlags("the maintenance record", flags);
        int type = in.get() & 0xff;
        if (type != expectedType) {
            throw new FormatException("maintenance record type " + type + " where " + expectedType + " was expected");
        }
        int epoch = in.getInt();
        Identifier actor = RecordCodec.readId(in);
        long seq = in.getLong();
        long timestamp = in.getLong();
        return new Header(repoId, epoch, actor, seq, timestamp);
    }
}
