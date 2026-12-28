package io.fginc.syncr.engine.peer;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.Workspace;
import io.fginc.syncr.format.MembershipRecord;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Strict peer-major-1 envelopes. No generic administration dispatcher is shared with this codec. */
public final class PeerWire {
    public static final int MAX_FRAME = 65_536;

    public record Frame(int kind, long requestId, byte[] payload) {
        public Frame {
            payload = payload.clone();
        }

        @Override
        public byte[] payload() {
            return payload.clone();
        }
    }

    public record Limits(int maxFrameBytes, int maxEntries, int maxRequests, int maxObjectStreams) {
        public Limits {
            if (maxFrameBytes < 1024
                    || maxFrameBytes > MAX_FRAME
                    || maxEntries < 1
                    || maxEntries > 128
                    || maxRequests < 1
                    || maxRequests > 8
                    || maxObjectStreams < 1
                    || maxObjectStreams > 2
                    || maxObjectStreams > maxRequests) throw new IllegalArgumentException("invalid receive limits");
        }

        public static Limits defaults() {
            return new Limits(MAX_FRAME, 128, 1, 1);
        }

        Map<String, Object> json() {
            return message(
                    null,
                    "maxFrameBytes",
                    maxFrameBytes,
                    "maxEntries",
                    maxEntries,
                    "maxRequests",
                    maxRequests,
                    "maxObjectStreams",
                    maxObjectStreams);
        }

        static Limits from(Map<String, Object> m) {
            fields(m, "maxFrameBytes", "maxEntries", "maxRequests", "maxObjectStreams");
            return new Limits(
                    integer(m, "maxFrameBytes"),
                    integer(m, "maxEntries"),
                    integer(m, "maxRequests"),
                    integer(m, "maxObjectStreams"));
        }

        Limits min(Limits other) {
            return new Limits(
                    Math.min(maxFrameBytes, other.maxFrameBytes),
                    Math.min(maxEntries, other.maxEntries),
                    Math.min(maxRequests, other.maxRequests),
                    Math.min(maxObjectStreams, other.maxObjectStreams));
        }
    }

    private PeerWire() {}

    public static Frame read(DataInputStream input, int limit) throws IOException {
        long size = Integer.toUnsignedLong(input.readInt());
        int kind = input.readUnsignedByte();
        long id = input.readLong();
        if (size > limit || size == 0 || (kind != 1 && kind != 2) || id < 0) throw invalid();
        byte[] payload = new byte[(int) size];
        input.readFully(payload);
        return new Frame(kind, id, payload);
    }

    public static void write(DataOutputStream output, Frame frame, int limit) throws IOException {
        if (frame.payload.length > limit
                || frame.payload.length == 0
                || frame.requestId < 0
                || (frame.kind != 1 && frame.kind != 2)) throw invalid();
        output.writeInt(frame.payload.length);
        output.writeByte(frame.kind);
        output.writeLong(frame.requestId);
        output.write(frame.payload);
        output.flush();
    }

    public static Map<String, Object> message(String op, Object... pairs) {
        if (pairs.length % 2 != 0) throw new IllegalArgumentException();
        Map<String, Object> m = new LinkedHashMap<>();
        if (op != null) m.put("op", op);
        for (int i = 0; i < pairs.length; i += 2) m.put((String) pairs[i], pairs[i + 1]);
        return m;
    }

    public static byte[] encode(Map<String, Object> message) throws PeerException {
        validate(message);
        StringBuilder out = new StringBuilder();
        encodeValue(message, out);
        byte[] bytes = out.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_FRAME) throw invalid();
        return bytes;
    }

    public static Map<String, Object> decode(byte[] bytes) throws PeerException {
        if (bytes.length == 0 || bytes.length > MAX_FRAME) throw invalid();
        try {
            String text = StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            Parser p = new Parser(text);
            Map<String, Object> map = object(p.value(0));
            p.space();
            if (p.pos != text.length()) throw new IllegalArgumentException();
            validate(map);
            return map;
        } catch (CharacterCodingException | RuntimeException e) {
            throw invalid();
        }
    }

    public static String string(Map<String, Object> m, String key) {
        Object value = m.get(key);
        if (!(value instanceof String s)) throw new IllegalArgumentException();
        return s;
    }

    static int integer(Map<String, Object> m, String key) {
        Object n = m.get(key);
        if (!(n instanceof Long) && !(n instanceof Integer)) throw new IllegalArgumentException();
        return Math.toIntExact(((Number) n).longValue());
    }

    static void hex(String value, int bytes) {
        if (value == null || !value.matches("[0-9a-f]{" + (bytes * 2) + "}"))
            throw new IllegalArgumentException("invalid fixed-width identifier");
    }

    static long decimal(Object o) {
        if (!(o instanceof String s) || !s.matches("0|[1-9][0-9]{0,18}")) throw new IllegalArgumentException();
        return Long.parseLong(s);
    }

    static void fields(Map<String, Object> m, String... expected) {
        if (!m.keySet().equals(Set.of(expected))) throw new IllegalArgumentException("unexpected control fields");
    }

    static Map<String, Object> object(Object o) {
        if (!(o instanceof Map<?, ?> m)) throw new IllegalArgumentException();
        Map<String, Object> out = new LinkedHashMap<>();
        for (var e : m.entrySet()) {
            if (!(e.getKey() instanceof String s)) throw new IllegalArgumentException();
            out.put(s, e.getValue());
        }
        return out;
    }

    private static List<?> array(Object o, int min, int max) {
        if (!(o instanceof List<?> a) || a.size() < min || a.size() > max) throw new IllegalArgumentException();
        return a;
    }

    private static void bool(Object o) {
        if (!(o instanceof Boolean)) throw new IllegalArgumentException();
    }

    public static boolean controlKey(String namespace, String name) {
        if (namespace.equals("meta")) {
            int epoch;
            try {
                epoch = name.equals("bootstrap")
                        ? 1
                        : name.startsWith("bootstrap.") ? Integer.parseInt(name.substring(10)) : -1;
            } catch (NumberFormatException e) {
                return false;
            }
            return epoch >= 1
                    && epoch <= 1024
                    && Workspace.bootstrapKey(epoch).name().equals(name);
        }
        if (!namespace.equals("membership") || !name.matches("[0-9]{10}")) return false;
        int epoch;
        try {
            epoch = Integer.parseInt(name);
        } catch (NumberFormatException e) {
            return false;
        }
        return epoch >= 2 && epoch <= 1024 && MembershipRecord.name(epoch).equals(name);
    }

    public static void objectKey(String namespace, String name) {
        if ((namespace + name).getBytes(StandardCharsets.UTF_8).length > 512) throw new IllegalArgumentException();
        if (controlKey(namespace, name)) return;
        if (namespace.startsWith("objects/")) {
            Identifier id = Identifier.parse(name);
            if (namespace.equals("objects/" + id.prefix())) return;
        } else if (namespace.startsWith("commits/")) {
            String[] parts = namespace.split("/", -1);
            if (parts.length == 3) {
                Identifier.parse(parts[1]);
                long bucket = decimal(parts[2]);
                long seq = sequence(name);
                if (seq > 0 && seq / 1000 == bucket) return;
            }
        } else if (namespace.startsWith("checkpoints/")) {
            Identifier.parse(namespace.substring("checkpoints/".length()));
            sequence(name);
            return;
        }
        throw new IllegalArgumentException("unknown object grammar");
    }

    private static long sequence(String name) {
        if (!name.matches("[0-9]{20}")) throw new IllegalArgumentException();
        return Long.parseLong(name);
    }

    private static void reference(Object o, boolean commitOnly) {
        Map<String, Object> m = object(o);
        fields(m, "namespace", "name", "B", "hash");
        String namespace = string(m, "namespace");
        objectKey(namespace, string(m, "name"));
        if (!namespace.startsWith("commits/") && (commitOnly || !namespace.startsWith("checkpoints/")))
            throw new IllegalArgumentException();
        new WireSize(integer(m, "B"));
        hex(string(m, "hash"), 32);
    }

    public static void validate(Map<String, Object> m) throws PeerException {
        try {
            String op = string(m, "op");
            switch (op) {
                case "HELLO" -> {
                    fields(m, "op", "deviceId", "nonce", "minMajor", "maxMajor", "limits");
                    hex(string(m, "deviceId"), 32);
                    hex(string(m, "nonce"), 32);
                    int min = integer(m, "minMajor"), max = integer(m, "maxMajor");
                    if (min < 1 || max < min || max > 65535) throw new IllegalArgumentException();
                    Limits.from(object(m.get("limits")));
                }
                case "OPEN" -> {
                    fields(
                            m,
                            "op",
                            "repoId",
                            "formatMajor",
                            "B",
                            "epoch",
                            "bootstrapHash",
                            "actorId",
                            "storeGeneration",
                            "keyState");
                    hex(string(m, "repoId"), 16);
                    hex(string(m, "actorId"), 16);
                    hex(string(m, "storeGeneration"), 16);
                    hex(string(m, "bootstrapHash"), 32);
                    integer(m, "formatMajor");
                    new WireSize(integer(m, "B"));
                    int e = integer(m, "epoch");
                    if (e < 1 || e > 1024 || !Set.of("LOCKED", "UNLOCKED").contains(string(m, "keyState")))
                        throw new IllegalArgumentException();
                }
                case "AUTH" -> {
                    fields(m, "op", "mac");
                    hex(string(m, "mac"), 32);
                }
                case "CONTROL_GET" -> {
                    fields(m, "op", "repoId", "namespace", "name");
                    hex(string(m, "repoId"), 16);
                    if (!controlKey(string(m, "namespace"), string(m, "name"))) throw new IllegalArgumentException();
                }
                case "PING", "PONG", "OBJECT_END" -> fields(m, "op");
                case "ERROR" -> {
                    fields(m, "op", "code", "retryable");
                    PeerException.Code.valueOf(string(m, "code"));
                    bool(m.get("retryable"));
                }
                case "GET_OBJECT" -> {
                    fields(m, "op", "namespace", "name", "expectedHash");
                    objectKey(string(m, "namespace"), string(m, "name"));
                    hex(string(m, "expectedHash"), 32);
                }
                case "OBJECT_BEGIN" -> {
                    fields(m, "op", "namespace", "name", "B", "hash");
                    objectKey(string(m, "namespace"), string(m, "name"));
                    new WireSize(integer(m, "B"));
                    hex(string(m, "hash"), 32);
                }
                case "INVENTORY" -> {
                    fields(m, "op", "after", "through");
                    decimal(m.get("after"));
                    if (m.get("through") != null) decimal(m.get("through"));
                }
                case "INVENTORY_PAGE" -> {
                    fields(m, "op", "storeGeneration", "through", "entries", "next", "done");
                    hex(string(m, "storeGeneration"), 16);
                    decimal(m.get("through"));
                    decimal(m.get("next"));
                    bool(m.get("done"));
                    for (Object row : array(m.get("entries"), 0, 128)) {
                        Map<String, Object> r = object(row);
                        fields(r, "offset", "root");
                        decimal(r.get("offset"));
                        reference(r.get("root"), false);
                    }
                }
                case "STATUS" -> {
                    fields(m, "op", "commits");
                    List<?> refs = array(m.get("commits"), 1, 128);
                    Set<Object> seen = new java.util.HashSet<>();
                    for (Object r : refs) {
                        reference(r, true);
                        if (!seen.add(r)) throw new IllegalArgumentException();
                    }
                }
                case "STATUS_RESULT" -> {
                    fields(m, "op", "storeGeneration", "entries");
                    hex(string(m, "storeGeneration"), 16);
                    for (Object value : array(m.get("entries"), 1, 128)) {
                        Map<String, Object> e = object(value);
                        fields(e, "root", "state", "retained", "indexed", "application", "error");
                        reference(e.get("root"), true);
                        bool(e.get("retained"));
                        bool(e.get("indexed"));
                        if (!Set.of("UNKNOWN", "DISCOVERED", "PENDING_DEPENDENCIES", "RETAINED", "INDEXED", "INVALID")
                                .contains(string(e, "state"))) throw new IllegalArgumentException();
                        if (e.get("error") != null) PeerException.Code.valueOf(string(e, "error"));
                        if (e.get("application") != null) {
                            Map<String, Object> a = object(e.get("application"));
                            fields(a, "projectionToken", "state", "pendingPaths");
                            hex(string(a, "projectionToken"), 32);
                            decimal(a.get("pendingPaths"));
                            if (!Set.of("APPLICATION_PENDING", "APPLIED").contains(string(a, "state")))
                                throw new IllegalArgumentException();
                        }
                    }
                }
                default -> throw new IllegalArgumentException();
            }
        } catch (RuntimeException e) {
            throw invalid();
        }
    }

    static PeerException invalid() {
        return new PeerException(PeerException.Code.INVALID_OBJECT);
    }

    private static void encodeValue(Object v, StringBuilder out) {
        if (v == null) out.append("null");
        else if (v instanceof String s) {
            out.append('"');
            for (char c : s.toCharArray()) {
                switch (c) {
                    case '"' -> out.append("\\\"");
                    case '\\' -> out.append("\\\\");
                    default -> {
                        if (c < 32) out.append(String.format("\\u%04x", (int) c));
                        else out.append(c);
                    }
                }
            }
            out.append('"');
        } else if (v instanceof Map<?, ?> map) {
            out.append('{');
            boolean first = true;
            for (var e : map.entrySet()) {
                if (!first) out.append(',');
                first = false;
                encodeValue(e.getKey(), out);
                out.append(':');
                encodeValue(e.getValue(), out);
            }
            out.append('}');
        } else if (v instanceof List<?> list) {
            out.append('[');
            boolean first = true;
            for (Object o : list) {
                if (!first) out.append(',');
                first = false;
                encodeValue(o, out);
            }
            out.append(']');
        } else if (v instanceof Integer || v instanceof Long || v instanceof Boolean) out.append(v);
        else throw new IllegalArgumentException();
    }

    private static final class Parser {
        private final String input;
        private int pos;

        Parser(String input) {
            this.input = input;
        }

        void space() {
            while (pos < input.length() && " \r\n\t".indexOf(input.charAt(pos)) >= 0) pos++;
        }

        char take() {
            if (pos >= input.length()) throw new IllegalArgumentException();
            return input.charAt(pos++);
        }

        Object value(int depth) {
            if (depth > 8) throw new IllegalArgumentException();
            space();
            char c = take();
            switch (c) {
                case '{': {
                    Map<String, Object> m = new LinkedHashMap<>();
                    space();
                    if (pos < input.length() && input.charAt(pos) == '}') {
                        pos++;
                        return m;
                    }
                    while (true) {
                        space();
                        if (take() != '"') throw new IllegalArgumentException();
                        String k = text();
                        space();
                        if (take() != ':') throw new IllegalArgumentException();
                        if (m.containsKey(k)) throw new IllegalArgumentException();
                        m.put(k, value(depth + 1));
                        space();
                        char end = take();
                        if (end == '}') return m;
                        if (end != ',') throw new IllegalArgumentException();
                    }
                }
                case '[': {
                    List<Object> list = new ArrayList<>();
                    space();
                    if (pos < input.length() && input.charAt(pos) == ']') {
                        pos++;
                        return list;
                    }
                    while (true) {
                        if (list.size() >= 128) throw new IllegalArgumentException();
                        list.add(value(depth + 1));
                        space();
                        char end = take();
                        if (end == ']') return list;
                        if (end != ',') throw new IllegalArgumentException();
                    }
                }
                case '"':
                    return text();
                case 't':
                    literal("rue");
                    return true;
                case 'f':
                    literal("alse");
                    return false;
                case 'n':
                    literal("ull");
                    return null;
                default: {
                    int start = pos - 1;
                    if (c == '-') {
                        c = take();
                    }
                    if (c < '0' || c > '9') throw new IllegalArgumentException();
                    if (c != '0')
                        while (pos < input.length() && input.charAt(pos) >= '0' && input.charAt(pos) <= '9') pos++;
                    return Long.parseLong(input.substring(start, pos));
                }
            }
        }

        void literal(String suffix) {
            if (!input.startsWith(suffix, pos)) throw new IllegalArgumentException();
            pos += suffix.length();
        }

        String text() {
            StringBuilder out = new StringBuilder();
            while (true) {
                char c = take();
                if (c == '"') break;
                if (c < 32) throw new IllegalArgumentException();
                if (c == '\\') {
                    c = take();
                    switch (c) {
                        case '"', '\\', '/' -> out.append(c);
                        case 'b' -> out.append('\b');
                        case 'f' -> out.append('\f');
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        case 'u' -> {
                            if (pos + 4 > input.length()
                                    || !input.substring(pos, pos + 4).matches("[0-9a-fA-F]{4}"))
                                throw new IllegalArgumentException();
                            out.append((char) Integer.parseInt(input.substring(pos, pos + 4), 16));
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException();
                    }
                } else out.append(c);
            }
            String s = out.toString();
            for (int i = 0; i < s.length(); i++) {
                if (Character.isHighSurrogate(s.charAt(i))) {
                    if (++i >= s.length() || !Character.isLowSurrogate(s.charAt(i)))
                        throw new IllegalArgumentException();
                } else if (Character.isLowSurrogate(s.charAt(i))) throw new IllegalArgumentException();
            }
            return s;
        }
    }
}
