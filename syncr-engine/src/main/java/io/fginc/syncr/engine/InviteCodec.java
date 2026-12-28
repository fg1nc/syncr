package io.fginc.syncr.engine;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The shared wire form behind every invite: a versioned prefix, then one unpadded base64url token
 * holding percent-escaped key/value pairs and a short checksum.
 *
 * <p>The checksum is four bytes of SHA-256 over the payload. It is not a signature and protects
 * nothing against whoever holds the value; it exists so a truncated or mistyped invite is refused
 * as damaged rather than decoding into something subtly different, such as a shorter passphrase
 * that then fails as a wrong one and sends people looking in the wrong place.
 *
 * <p>Each kind of invite owns its prefix, so feeding a peer invite to a command expecting a backend
 * one is refused by name instead of half-understood.
 */
final class InviteCodec {
    private InviteCodec() {}

    private static final int CHECK_BYTES = 4;

    static String encode(String prefix, Map<String, String> fields) {
        StringBuilder payload = new StringBuilder();
        fields.forEach((key, value) -> {
            if (!payload.isEmpty()) payload.append('&');
            payload.append(escape(key)).append('=').append(escape(value));
        });
        byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        byte[] framed = Arrays.copyOf(bytes, bytes.length + CHECK_BYTES);
        System.arraycopy(check(bytes), 0, framed, bytes.length, CHECK_BYTES);
        return prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(framed);
    }

    static Map<String, String> decode(String prefix, String text) {
        String trimmed = text == null ? "" : text.trim();
        if (!trimmed.startsWith(prefix)) {
            throw new IllegalArgumentException("not the expected invite; it should start with " + prefix);
        }
        byte[] framed;
        try {
            framed = Base64.getUrlDecoder().decode(trimmed.substring(prefix.length()));
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException("invite is damaged; copy the whole value", malformed);
        }
        if (framed.length <= CHECK_BYTES) throw new IllegalArgumentException("invite is damaged; copy the whole value");
        byte[] bytes = Arrays.copyOf(framed, framed.length - CHECK_BYTES);
        byte[] expected = Arrays.copyOfRange(framed, framed.length - CHECK_BYTES, framed.length);
        if (!java.security.MessageDigest.isEqual(expected, check(bytes))) {
            throw new IllegalArgumentException("invite is damaged; copy the whole value");
        }
        Map<String, String> fields = new LinkedHashMap<>();
        for (String pair : new String(bytes, StandardCharsets.UTF_8).split("&", -1)) {
            if (pair.isEmpty()) continue;
            int equals = pair.indexOf('=');
            if (equals < 0) throw new IllegalArgumentException("invite is damaged; copy the whole value");
            String key = unescape(pair.substring(0, equals));
            if (fields.put(key, unescape(pair.substring(equals + 1))) != null) {
                throw new IllegalArgumentException("invite repeats " + key);
            }
        }
        return fields;
    }

    static String required(Map<String, String> fields, String key, String pattern) {
        String value = fields.get(key);
        if (value == null || !value.matches(pattern)) {
            throw new IllegalArgumentException("invite is missing or malformed: " + key);
        }
        return value;
    }

    private static byte[] check(byte[] payload) {
        try {
            return Arrays.copyOf(
                    java.security.MessageDigest.getInstance("SHA-256").digest(payload), CHECK_BYTES);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String escape(String value) {
        StringBuilder out = new StringBuilder();
        for (byte raw : value.getBytes(StandardCharsets.UTF_8)) {
            int b = raw & 0xff;
            boolean plain = (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9') || b == '.';
            if (plain) {
                out.append((char) b);
            } else {
                out.append('%').append(String.format("%02X", b));
            }
        }
        return out.toString();
    }

    private static String unescape(String value) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '%') {
                out.write(c);
                continue;
            }
            if (i + 2 >= value.length()) throw new IllegalArgumentException("invite is damaged; copy the whole value");
            try {
                out.write(Integer.parseInt(value.substring(i + 1, i + 3), 16));
            } catch (NumberFormatException malformed) {
                throw new IllegalArgumentException("invite is damaged; copy the whole value", malformed);
            }
            i += 2;
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
