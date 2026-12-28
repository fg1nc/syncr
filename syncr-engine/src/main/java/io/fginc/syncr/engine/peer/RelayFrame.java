package io.fginc.syncr.engine.peer;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/**
 * The bounded relay control envelope {@code u32be payloadLength || u8 kind || u64 requestId}.
 *
 * <p>Only kind 1 with request ID zero exists before READY, and nothing is framed after it. The
 * reader is deliberately unbuffered, so the peer TLS handshake that follows READY starts at the
 * first tunnel byte the relay forwarded.
 */
final class RelayFrame {
    static final int MAX_CONTROL = 16_384;

    private RelayFrame() {}

    static byte[] read(DataInputStream input) throws IOException {
        long size = Integer.toUnsignedLong(input.readInt());
        int kind = input.readUnsignedByte();
        long requestId = input.readLong();
        if (size == 0 || size > MAX_CONTROL || kind != 1 || requestId != 0) {
            throw new RelayException(RelayCode.PROTOCOL, false, "invalid control frame");
        }
        byte[] payload = new byte[(int) size];
        input.readFully(payload);
        return payload;
    }

    static void write(DataOutputStream output, byte[] payload) throws IOException {
        if (payload.length == 0 || payload.length > MAX_CONTROL) {
            throw new RelayException(RelayCode.PROTOCOL, false, "invalid control frame");
        }
        output.writeInt(payload.length);
        output.writeByte(1);
        output.writeLong(0L);
        output.write(payload);
        output.flush();
    }
}
