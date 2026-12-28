package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectEnvelope;
import io.fginc.syncr.crypto.UnsupportedFormatException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The two RECREATED records (FORMAT.md section 8, kind 8) of repository
 * re-creation. The {@link Pointer}, at {@code meta/recreated} in the old
 * repository, says where the repository went: the new repository's
 * identifier, wire size and provider configuration. Members read it,
 * stop publishing into the old namespace, switch, and leave an
 * {@link Ack} at {@code recreated/acks/<actor>}; the old namespace is
 * only removed once every member has.
 */
public final class RecreatedRecord {

    public static final String NAMESPACE = "meta";
    public static final String NAME = "recreated";
    public static final String ACKS = "recreated/acks";
    public static final int MAX_ENTRIES = 256;
    public static final int MAX_STRING = 4096;
    private static final int TYPE_POINTER = 1;
    private static final int TYPE_ACK = 2;

    private RecreatedRecord() {}

    /** Where the repository went. */
    public record Pointer(
            Identifier repoId,
            int epoch,
            Identifier actor,
            long displayTimestamp,
            Identifier newRepoId,
            int objectSize,
            String providerId,
            Map<String, String> providerConfig) {
        public Pointer {
            if (providerConfig.size() > MAX_ENTRIES) {
                throw new FormatException("too many provider configuration entries");
            }
            providerConfig = Map.copyOf(providerConfig);
        }

        public byte[] encode() {
            ByteBuffer out = ByteBuffer.allocate(size());
            common(out, repoId, TYPE_POINTER, epoch, actor, displayTimestamp);
            out.put(newRepoId.bytes());
            out.putInt(objectSize);
            string(out, providerId);
            out.putInt(providerConfig.size());
            for (Map.Entry<String, String> e : new java.util.TreeMap<>(providerConfig).entrySet()) {
                string(out, e.getKey());
                string(out, e.getValue());
            }
            return out.array();
        }

        private int size() {
            int n = COMMON + Identifier.LENGTH + 4 + 2 + utf8(providerId).length + 4;
            for (Map.Entry<String, String> e : providerConfig.entrySet()) {
                n += 2 + utf8(e.getKey()).length + 2 + utf8(e.getValue()).length;
            }
            return n;
        }

        public static Pointer decode(byte[] payload) {
            return FormatParsing.decode("RecreatedRecord Pointer", () -> decodePayload(payload));
        }

        private static Pointer decodePayload(byte[] payload) {
            ByteBuffer in = ByteBuffer.wrap(payload);
            Header h = header(in, TYPE_POINTER);
            Identifier newRepoId = RecordCodec.readId(in);
            int objectSize = in.getInt();
            String providerId = string(in);
            int count = in.getInt();
            if (count < 0 || count > MAX_ENTRIES) {
                throw new FormatException("provider configuration entry count out of bounds");
            }
            Map<String, String> config = new LinkedHashMap<>();
            for (int i = 0; i < count; i++) {
                config.put(string(in), string(in));
            }
            if (in.hasRemaining()) {
                throw new FormatException("trailing bytes in recreated pointer");
            }
            return new Pointer(
                    h.repoId(), h.epoch(), h.actor(), h.timestamp(), newRepoId, objectSize, providerId, config);
        }
    }

    /** One member's word that it switched to the new repository. */
    public record Ack(Identifier repoId, int epoch, Identifier actor, long displayTimestamp, Identifier newRepoId) {
        public String name() {
            return actor.encoded();
        }

        public byte[] encode() {
            ByteBuffer out = ByteBuffer.allocate(COMMON + Identifier.LENGTH);
            common(out, repoId, TYPE_ACK, epoch, actor, displayTimestamp);
            out.put(newRepoId.bytes());
            return out.array();
        }

        public static Ack decode(byte[] payload) {
            return FormatParsing.decode("RecreatedRecord Ack", () -> decodePayload(payload));
        }

        private static Ack decodePayload(byte[] payload) {
            ByteBuffer in = ByteBuffer.wrap(payload);
            Header h = header(in, TYPE_ACK);
            if (in.remaining() != Identifier.LENGTH) {
                throw new FormatException("recreated ack length is wrong");
            }
            return new Ack(h.repoId(), h.epoch(), h.actor(), h.timestamp(), RecordCodec.readId(in));
        }
    }

    private static final int COMMON = Identifier.LENGTH + 2 + 4 + 1 + 4 + Identifier.LENGTH + 8;

    private record Header(Identifier repoId, int epoch, Identifier actor, long timestamp) {}

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void string(ByteBuffer out, String s) {
        byte[] bytes = utf8(s);
        if (bytes.length > MAX_STRING) {
            throw new FormatException("string too long for a recreated record");
        }
        out.putShort((short) bytes.length).put(bytes);
    }

    private static String string(ByteBuffer in) {
        int length = in.getShort() & 0xffff;
        if (length > MAX_STRING || length > in.remaining()) {
            throw new FormatException("string length out of bounds in recreated record");
        }
        byte[] bytes = new byte[length];
        in.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void common(ByteBuffer out, Identifier repoId, int type, int epoch, Identifier actor, long ts) {
        out.put(repoId.bytes());
        out.putShort((short) ObjectEnvelope.FORMAT_MAJOR);
        out.putInt(0);
        out.put((byte) type);
        out.putInt(epoch);
        out.put(actor.bytes());
        out.putLong(ts);
    }

    private static Header header(ByteBuffer in, int expectedType) {
        if (in.remaining() < COMMON) {
            throw new FormatException("recreated record too short");
        }
        Identifier repoId = RecordCodec.readId(in);
        int major = in.getShort() & 0xffff;
        UnsupportedFormatException.requireMajor("the re-creation record", major);
        int flags = in.getInt();
        UnsupportedFormatException.requireNoFlags("the re-creation record", flags);
        int type = in.get() & 0xff;
        if (type != expectedType) {
            throw new FormatException("recreated record type " + type + " where " + expectedType + " was expected");
        }
        int epoch = in.getInt();
        Identifier actor = RecordCodec.readId(in);
        long ts = in.getLong();
        return new Header(repoId, epoch, actor, ts);
    }
}
