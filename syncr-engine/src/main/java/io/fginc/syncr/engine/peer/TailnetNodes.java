package io.fginc.syncr.engine.peer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The nodes of a tailnet, asked of the local Tailscale daemon.
 *
 * <p>A tailnet is a routed mesh of unicast addresses with no broadcast domain, so multicast
 * discovery cannot reach across it and there is nothing to listen for. Discovery there is
 * enumerate-and-ask instead: find out which nodes exist, then send each one the same probe. A
 * personal tailnet is small enough that this costs one datagram per node.
 *
 * <p>Everything here degrades to an empty list. No Tailscale, a stopped daemon, a node that is
 * offline or refused by an ACL: each of those is a device that did not answer, never an error that
 * stops a browse. The local link half is unaffected either way.
 */
final class TailnetNodes {
    /**
     * Where the CLI is, including the places a daemon started by launchd will not find on PATH.
     * The Mac App Store build ships its binary inside the bundle and nowhere else.
     */
    private static final List<String> CANDIDATES = List.of(
            "/usr/local/bin/tailscale",
            "/opt/homebrew/bin/tailscale",
            "/usr/bin/tailscale",
            "/Applications/Tailscale.app/Contents/MacOS/Tailscale");

    /** Tailscale addresses come from 100.64.0.0/10 and fd7a:115c:a1e0::/48, and nowhere else. */
    private static final byte[] ULA_PREFIX = {(byte) 0xfd, 0x7a, 0x11, 0x5c, (byte) 0xa1, (byte) 0xe0};

    /** Asking a local daemon is fast or broken; a browse must not wait on a wedged CLI. */
    private static final int TIMEOUT_SECONDS = 5;

    private TailnetNodes() {}

    static boolean isTailnetAddress(InetAddress address) {
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int first = Byte.toUnsignedInt(bytes[0]);
            int second = Byte.toUnsignedInt(bytes[1]);
            return first == 100 && second >= 64 && second <= 127;
        }
        if (bytes.length != 16) return false;
        for (int i = 0; i < ULA_PREFIX.length; i++) {
            if (bytes[i] != ULA_PREFIX[i]) return false;
        }
        return true;
    }

    /** Every peer address this tailnet knows about, or nothing at all. */
    static List<InetAddress> addresses() {
        String status = status();
        return status == null ? List.of() : addressesFrom(status);
    }

    /**
     * The addresses in one {@code tailscale status --json} answer. A peer the daemon reports as
     * offline cannot answer a probe, so a tailnet of thirty machines with three awake costs six
     * datagrams rather than sixty; when nothing claims to be online, everything is asked, because
     * a browse that assumed the field was there and found it missing would find nobody.
     */
    static List<InetAddress> addressesFrom(String status) {
        List<InetAddress> out = new ArrayList<>();
        List<InetAddress> online = new ArrayList<>();
        try {
            Map<String, Object> root = Json.object(Json.parse(status));
            Object peers = root.get("Peer");
            if (!(peers instanceof Map<?, ?> byKey)) return List.of();
            for (Object node : byKey.values()) {
                if (!(node instanceof Map<?, ?> fields)) continue;
                Object addresses = fields.get("TailscaleIPs");
                if (!(addresses instanceof List<?> list)) continue;
                boolean awake = Boolean.TRUE.equals(fields.get("Online"));
                for (Object address : list) {
                    if (address instanceof String text) {
                        try {
                            InetAddress parsed = InetAddress.getByName(text);
                            out.add(parsed);
                            if (awake) online.add(parsed);
                        } catch (UnknownHostException malformed) {
                            // Not an address this host can use; the next one may be.
                        }
                    }
                }
            }
        } catch (RuntimeException unexpectedShape) {
            // The CLI answered something this does not understand. A browse over the local link
            // is still worth running, so this is an empty tailnet rather than a failure.
            return List.of();
        }
        return online.isEmpty() ? out : online;
    }

    private static String status() {
        for (String candidate : candidates()) {
            try {
                Process process = new ProcessBuilder(candidate, "status", "--json")
                        .redirectErrorStream(false)
                        .start();
                String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    return null;
                }
                if (process.exitValue() == 0 && !out.isBlank()) return out;
            } catch (IOException notHere) {
                // Try the next place it might be installed.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    private static List<String> candidates() {
        List<String> out = new ArrayList<>();
        String path = System.getenv("PATH");
        if (path != null) {
            for (String entry : path.split(java.io.File.pathSeparator)) {
                if (entry.isBlank()) continue;
                Path binary = Path.of(entry, "tailscale");
                if (Files.isExecutable(binary)) out.add(binary.toString());
            }
        }
        for (String candidate : CANDIDATES) {
            if (Files.isExecutable(Path.of(candidate))) out.add(candidate);
        }
        return out;
    }

    /**
     * Just enough JSON to read what the CLI reports. The relay's parser is deliberately narrower
     * than this — it has no arrays at all, because a relay control message must not contain one —
     * and widening it to read a local tool's output would widen a hardened wire parser for no
     * reason.
     */
    static final class Json {
        private static final int MAX_DEPTH = 32;

        private final String input;
        private int position;

        private Json(String input) {
            this.input = input;
        }

        static Object parse(String text) {
            Json json = new Json(text);
            Object value = json.value(0);
            json.space();
            if (json.position != text.length()) throw new IllegalArgumentException("trailing bytes");
            return value;
        }

        @SuppressWarnings("unchecked")
        static Map<String, Object> object(Object value) {
            if (!(value instanceof Map)) throw new IllegalArgumentException("object required");
            return (Map<String, Object>) value;
        }

        private Object value(int depth) {
            if (depth > MAX_DEPTH) throw new IllegalArgumentException("too deep");
            space();
            char first = take();
            return switch (first) {
                case '{' -> objectValue(depth);
                case '[' -> arrayValue(depth);
                case '"' -> text();
                case 't' -> {
                    literal("rue");
                    yield Boolean.TRUE;
                }
                case 'f' -> {
                    literal("alse");
                    yield Boolean.FALSE;
                }
                case 'n' -> {
                    literal("ull");
                    yield null;
                }
                default -> number(first);
            };
        }

        private Map<String, Object> objectValue(int depth) {
            Map<String, Object> object = new LinkedHashMap<>();
            space();
            if (peek() == '}') {
                position++;
                return object;
            }
            while (true) {
                space();
                if (take() != '"') throw new IllegalArgumentException("key required");
                String key = text();
                space();
                if (take() != ':') throw new IllegalArgumentException("colon required");
                object.put(key, value(depth + 1));
                space();
                char next = take();
                if (next == '}') return object;
                if (next != ',') throw new IllegalArgumentException("comma required");
            }
        }

        private List<Object> arrayValue(int depth) {
            List<Object> array = new ArrayList<>();
            space();
            if (peek() == ']') {
                position++;
                return array;
            }
            while (true) {
                array.add(value(depth + 1));
                space();
                char next = take();
                if (next == ']') return array;
                if (next != ',') throw new IllegalArgumentException("comma required");
            }
        }

        private String text() {
            StringBuilder out = new StringBuilder();
            while (true) {
                char c = take();
                if (c == '"') return out.toString();
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                char escape = take();
                switch (escape) {
                    case '"', '\\', '/' -> out.append(escape);
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> {
                        String hex = input.substring(position, position + 4);
                        position += 4;
                        out.append((char) Integer.parseInt(hex, 16));
                    }
                    default -> throw new IllegalArgumentException("unknown escape");
                }
            }
        }

        private Object number(char first) {
            int start = position - 1;
            while (position < input.length() && "+-.eE0123456789".indexOf(input.charAt(position)) >= 0) position++;
            String text = input.substring(start, position);
            if (first != '-' && (first < '0' || first > '9')) throw new IllegalArgumentException("value required");
            return text.contains(".") || text.contains("e") || text.contains("E")
                    ? Double.parseDouble(text)
                    : Long.parseLong(text);
        }

        private void literal(String rest) {
            for (char c : rest.toCharArray()) {
                if (take() != c) throw new IllegalArgumentException("unknown literal");
            }
        }

        private void space() {
            while (position < input.length() && " \t\r\n".indexOf(input.charAt(position)) >= 0) position++;
        }

        private char peek() {
            if (position >= input.length()) throw new IllegalArgumentException("unexpected end");
            return input.charAt(position);
        }

        private char take() {
            if (position >= input.length()) throw new IllegalArgumentException("unexpected end");
            return input.charAt(position++);
        }
    }
}
