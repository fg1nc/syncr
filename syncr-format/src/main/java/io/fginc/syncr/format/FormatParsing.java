package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;

/** Converts malformed authenticated payloads into the integrity failure understood by callers. */
final class FormatParsing {

    private FormatParsing() {}

    static <T> T decode(String type, Supplier<T> parser) {
        try {
            return parser.get();
        } catch (BufferUnderflowException | IllegalArgumentException e) {
            throw new FormatException("invalid " + type + " payload", e);
        }
    }

    static String utf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new FormatException("invalid UTF-8", e);
        }
    }
}
