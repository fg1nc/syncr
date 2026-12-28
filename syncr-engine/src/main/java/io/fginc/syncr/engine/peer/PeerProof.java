package io.fginc.syncr.engine.peer;

import io.fginc.syncr.format.Sha256;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Fixed transcript and role domains from P2P.md; exact payload bytes are retained, never reserialized. */
public final class PeerProof {
    private PeerProof() {}

    public static byte[] transcript(byte[] helloI, byte[] helloR, byte[] openI, byte[] openR) {
        var digest = Sha256.newDigest();
        for (byte[] payload : new byte[][] {helloI, helloR, openI, openR}) {
            digest.update(ByteBuffer.allocate(4).putInt(payload.length).array());
            digest.update(payload);
        }
        return digest.digest();
    }

    public static byte[] mac(byte[] key, byte[] transcript, boolean initiator) {
        if (key.length != 32 || transcript.length != 32) throw new IllegalArgumentException();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update("syncr/p2p/v1/open-proof".getBytes(StandardCharsets.US_ASCII));
            mac.update(transcript);
            return mac.doFinal(new byte[] {(byte) (initiator ? 0 : 1)});
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC unavailable", e);
        }
    }

    public static String sessionId(byte[] transcript) {
        var hash = Sha256.newDigest();
        hash.update("syncr/p2p/v1/session".getBytes(StandardCharsets.US_ASCII));
        hash.update(transcript);
        return Sha256.hex(hash.digest());
    }
}
