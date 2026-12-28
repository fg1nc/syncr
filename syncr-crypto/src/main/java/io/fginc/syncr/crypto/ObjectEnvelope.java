package io.fginc.syncr.crypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The B-byte wire object of FORMAT.md section 3.
 *
 * <pre>
 * 0      8   "SYNCROBJ"
 * 8      2   formatMajor
 * 10     2   reserved
 * 12     12  nonce
 * 24     B-40 ciphertext of: kind(1) flags(1) reserved(2) payloadLength(4) payload padding
 * B-16   16  tag
 * </pre>
 * Associated data: magic, formatMajor, repoId, B, namespace (2-byte length), name (2-byte length).
 */
public final class ObjectEnvelope {

    public static final byte[] MAGIC = "SYNCROBJ".getBytes(StandardCharsets.US_ASCII);
    public static final int FORMAT_MAJOR = 2;

    /** The identity an object is bound to; any difference fails authentication. */
    public record Identity(Identifier repoId, WireSize size, String namespace, String name) {
        byte[] associatedData() {
            byte[] ns = namespace.getBytes(StandardCharsets.UTF_8);
            byte[] nm = name.getBytes(StandardCharsets.UTF_8);
            ByteBuffer aad = ByteBuffer.allocate(8 + 2 + Identifier.LENGTH + 4 + 2 + ns.length + 2 + nm.length);
            aad.put(MAGIC).putShort((short) FORMAT_MAJOR).put(repoId.bytes()).putInt(size.b());
            aad.putShort((short) ns.length).put(ns).putShort((short) nm.length).put(nm);
            return aad.array();
        }
    }

    /** A decrypted, verified body. */
    public record Body(ObjectKind kind, int flags, byte[] payload) {}

    private ObjectEnvelope() {}

    /** Seals a payload into exactly B bytes. The nonce comes from the caller and is used once per name. */
    public static byte[] seal(
            Identity identity, SecretBytes key, byte[] nonce, ObjectKind kind, int flags, byte[] payload) {
        WireSize size = identity.size();
        if (payload.length > size.payloadCapacity()) {
            throw new FormatException("payload of " + payload.length + " bytes exceeds P = " + size.payloadCapacity());
        }
        if (flags != 0) {
            throw new FormatException("flags must be zero in format 2");
        }
        byte[] body = new byte[size.ciphertextLength()];
        ByteBuffer b = ByteBuffer.wrap(body);
        b.put((byte) kind.code())
                .put((byte) flags)
                .putShort((short) 0)
                .putInt(payload.length)
                .put(payload);
        byte[] sealed;
        try {
            sealed = Aead.seal(key, nonce, identity.associatedData(), body);
        } finally {
            SecretBytes.wipe(body);
        }
        ByteBuffer out = ByteBuffer.allocate(size.b());
        out.put(MAGIC)
                .putShort((short) FORMAT_MAJOR)
                .putShort((short) 0)
                .put(nonce)
                .put(sealed);
        if (out.hasRemaining()) {
            throw new IllegalStateException("envelope arithmetic is wrong");
        }
        return out.array();
    }

    /** Verifies every public field and the tag before parsing the body; any failure is a {@link FormatException}. */
    public static Body open(Identity identity, SecretBytes key, byte[] object) {
        WireSize size = identity.size();
        if (object.length != size.b()) {
            throw new FormatException("object is " + object.length + " bytes, B is " + size.b());
        }
        ByteBuffer in = ByteBuffer.wrap(object);
        byte[] magic = new byte[MAGIC.length];
        in.get(magic);
        if (!Arrays.equals(magic, MAGIC)) {
            throw new FormatException("bad magic");
        }
        int major = in.getShort() & 0xffff;
        UnsupportedFormatException.requireMajor("the object", major);
        if (in.getShort() != 0) {
            throw new FormatException("reserved envelope bytes are not zero");
        }
        byte[] nonce = new byte[Aead.NONCE_LENGTH];
        in.get(nonce);
        byte[] sealed = new byte[in.remaining()];
        in.get(sealed);
        byte[] body = Aead.open(key, nonce, identity.associatedData(), sealed);
        try {
            ByteBuffer b = ByteBuffer.wrap(body);
            ObjectKind kind = ObjectKind.fromCode(b.get() & 0xff);
            int flags = b.get() & 0xff;
            UnsupportedFormatException.requireNoFlags("the object", flags);
            if (b.getShort() != 0) {
                throw new FormatException("reserved body bytes are not zero");
            }
            int length = b.getInt();
            if (length < 0 || length > size.payloadCapacity()) {
                throw new FormatException("payload length out of bounds");
            }
            byte[] payload = new byte[length];
            b.get(payload);
            while (b.hasRemaining()) {
                if (b.get() != 0) {
                    throw new FormatException("padding is not zero");
                }
            }
            return new Body(kind, flags, payload);
        } finally {
            SecretBytes.wipe(body);
        }
    }
}
