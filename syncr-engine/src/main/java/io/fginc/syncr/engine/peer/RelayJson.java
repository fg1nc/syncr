package io.fginc.syncr.engine.peer;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Strict canonical JSON for relay admission only.
 *
 * <p>It is deliberately separate from {@link PeerWire}: RELAY.md section 2.2 forbids relay
 * identifiers and tokens in the peer codec, and the relay control grammar has no peer operation.
 * Encoding is canonical — the listed key order, no whitespace, no floating point — because the
 * operator's credential signature and the device proof are computed over these exact bytes.
 */
final class RelayJson {
    private static final int MAX_DEPTH = 8;

    private RelayJson() {}

    static byte[] encode(Map<String, Object> message) {
        StringBuilder out = new StringBuilder();
        encodeValue(message, out, 0);
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    static Map<String, Object> decode(byte[] bytes) throws RelayException {
        if (bytes.length == 0 || bytes.length > RelayFrame.MAX_CONTROL) throw invalid();
        try {
            String text = StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            Parser parser = new Parser(text);
            Map<String, Object> object = object(parser.value(0));
            parser.space();
            if (parser.position != text.length()) throw new IllegalArgumentException("trailing bytes");
            return object;
        } catch (CharacterCodingException | RuntimeException e) {
            throw invalid();
        }
    }

    static Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?> source)) throw new IllegalArgumentException("object required");
        Map<String, Object> result = new LinkedHashMap<>();
        for (var entry : source.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw new IllegalArgumentException("string key required");
            result.put(key, entry.getValue());
        }
        return result;
    }

    static String string(Map<String, Object> object, String key) {
        Object value = object.get(key);
        if (!(value instanceof String text)) throw new IllegalArgumentException("string required: " + key);
        return text;
    }

    static int integer(Map<String, Object> object, String key) {
        Object value = object.get(key);
        if (!(value instanceof Long number)) throw new IllegalArgumentException("integer required: " + key);
        return Math.toIntExact(number);
    }

    static boolean bool(Map<String, Object> object, String key) {
        Object value = object.get(key);
        if (!(value instanceof Boolean flag)) throw new IllegalArgumentException("boolean required: " + key);
        return flag;
    }

    /** Canonical nonnegative decimal string, as used for every relay time and counter. */
    static long decimal(Map<String, Object> object, String key) {
        String value = string(object, key);
        if (!value.matches("0|[1-9][0-9]{0,18}")) throw new IllegalArgumentException("decimal required: " + key);
        return Long.parseLong(value);
    }

    static void fields(Map<String, Object> object, String... expected) {
        if (!object.keySet().equals(Set.of(expected))) throw new IllegalArgumentException("unexpected fields");
    }

    static RelayException invalid() {
        return new RelayException(RelayCode.PROTOCOL, false, "invalid relay control message");
    }

    private static void encodeValue(Object value, StringBuilder out, int depth) {
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("JSON too deep");
        switch (value) {
            case String text -> {
                out.append('"');
                for (char character : text.toCharArray()) {
                    switch (character) {
                        case '"' -> out.append("\\\"");
                        case '\\' -> out.append("\\\\");
                        case '\b' -> out.append("\\b");
                        case '\f' -> out.append("\\f");
                        case '\n' -> out.append("\\n");
                        case '\r' -> out.append("\\r");
                        case '\t' -> out.append("\\t");
                        default -> {
                            if (character < 32) out.append(String.format("\\u%04x", (int) character));
                            else out.append(character);
                        }
                    }
                }
                out.append('"');
            }
            case Map<?, ?> map -> {
                out.append('{');
                boolean first = true;
                for (var entry : map.entrySet()) {
                    if (!(entry.getKey() instanceof String key)) throw new IllegalArgumentException("string key");
                    if (!first) out.append(',');
                    first = false;
                    encodeValue(key, out, depth + 1);
                    out.append(':');
                    encodeValue(entry.getValue(), out, depth + 1);
                }
                out.append('}');
            }
            case Integer number -> out.append(number.intValue());
            case Long number -> out.append(number.longValue());
            case Boolean flag -> out.append(flag.booleanValue());
            default -> throw new IllegalArgumentException("unsupported JSON value");
        }
    }

    private static final class Parser {
        private final String input;
        private int position;

        private Parser(String input) {
            this.input = input;
        }

        private void space() {
            while (position < input.length() && " \t\r\n".indexOf(input.charAt(position)) >= 0) position++;
        }

        private char take() {
            if (position >= input.length()) throw new IllegalArgumentException("unexpected end");
            return input.charAt(position++);
        }

        private Object value(int depth) {
            if (depth > MAX_DEPTH) throw new IllegalArgumentException("JSON too deep");
            space();
            char first = take();
            return switch (first) {
                case '{' -> objectValue(depth);
                case '"' -> text();
                case 't' -> {
                    literal("rue");
                    yield Boolean.TRUE;
                }
                case 'f' -> {
                    literal("alse");
                    yield Boolean.FALSE;
                }
                default -> number(first);
            };
        }

        private Map<String, Object> objectValue(int depth) {
            Map<String, Object> object = new LinkedHashMap<>();
            space();
            if (position < input.length() && input.charAt(position) == '}') {
                position++;
                return object;
            }
            while (true) {
                space();
                if (take() != '"') throw new IllegalArgumentException("object key");
                String key = text();
                space();
                if (take() != ':') throw new IllegalArgumentException("object colon");
                if (object.containsKey(key)) throw new IllegalArgumentException("duplicate key");
                object.put(key, value(depth + 1));
                space();
                char end = take();
                if (end == '}') return object;
                if (end != ',') throw new IllegalArgumentException("object separator");
            }
        }

        private Long number(char first) {
            int start = position - 1;
            char character = first;
            if (character < '0' || character > '9') throw new IllegalArgumentException("number");
            if (character != '0') {
                while (position < input.length() && Character.isDigit(input.charAt(position))) position++;
            } else if (position < input.length() && Character.isDigit(input.charAt(position))) {
                throw new IllegalArgumentException("leading zero");
            }
            if (position < input.length() && ".eE".indexOf(input.charAt(position)) >= 0) {
                throw new IllegalArgumentException("floating point");
            }
            return Long.parseLong(input.substring(start, position));
        }

        private void literal(String suffix) {
            if (!input.startsWith(suffix, position)) throw new IllegalArgumentException("literal");
            position += suffix.length();
        }

        private String text() {
            StringBuilder result = new StringBuilder();
            while (true) {
                char character = take();
                if (character == '"') return result.toString();
                if (character < 32) throw new IllegalArgumentException("control character");
                if (character != '\\') {
                    result.append(character);
                    continue;
                }
                character = take();
                switch (character) {
                    case '"', '\\', '/' -> result.append(character);
                    case 'b' -> result.append('\b');
                    case 'f' -> result.append('\f');
                    case 'n' -> result.append('\n');
                    case 'r' -> result.append('\r');
                    case 't' -> result.append('\t');
                    case 'u' -> {
                        if (position + 4 > input.length()) throw new IllegalArgumentException("unicode escape");
                        String hex = input.substring(position, position + 4);
                        if (!hex.matches("[0-9a-fA-F]{4}")) throw new IllegalArgumentException("unicode escape");
                        result.append((char) Integer.parseInt(hex, 16));
                        position += 4;
                    }
                    default -> throw new IllegalArgumentException("escape");
                }
            }
        }
    }
}
