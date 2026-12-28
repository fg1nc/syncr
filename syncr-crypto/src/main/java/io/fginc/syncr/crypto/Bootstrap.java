package io.fginc.syncr.crypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;

/**
 * The bootstrap object of FORMAT.md section 6: a B-byte record whose public
 * header carries repository identity and KDF parameters, whose slots wrap the
 * epoch root and root secret under a passphrase and optionally a recovery
 * secret, and whose descriptor is sealed under a key derived from the root
 * secret. Unlocking bounds the public parameters before running Argon2id and
 * refuses on the first mismatch.
 */
public final class Bootstrap {

    public static final String NAME = "bootstrap";
    static final byte[] MAGIC = "SYNCRBOOT".getBytes(StandardCharsets.US_ASCII);
    static final int HEADER_END = 58;
    private static final int SLOT_PLAINTEXT = 64;
    private static final int SLOT_SEALED = SLOT_PLAINTEXT + Aead.TAG_LENGTH;
    private static final int DESCRIPTOR_OFFSET = 243;
    private static final int DESCRIPTOR_START = DESCRIPTOR_OFFSET + Aead.NONCE_LENGTH;
    private static final int KDF_ARGON2ID = 1;

    /** Authenticated repository settings (FORMAT.md section 6). */
    public record Descriptor(int version, int epoch, int pathPolicy, int attributeSet, Identifier initialActor) {
        static final int LENGTH = 2 + 4 + 2 + 1 + Identifier.LENGTH;

        public Descriptor {
            if (version != 1 || epoch < 1 || pathPolicy != 1 || attributeSet != 1) {
                throw new FormatException("unsupported bootstrap descriptor policy");
            }
        }

        public static Descriptor initial(Identifier initialActor) {
            return new Descriptor(1, 1, 1, 1, initialActor);
        }

        byte[] encode() {
            return ByteBuffer.allocate(LENGTH)
                    .putShort((short) version)
                    .putInt(epoch)
                    .putShort((short) pathPolicy)
                    .put((byte) attributeSet)
                    .put(initialActor.bytes())
                    .array();
        }

        static Descriptor decode(byte[] plaintext) {
            ByteBuffer b = ByteBuffer.wrap(plaintext);
            Descriptor d =
                    new Descriptor(b.getShort() & 0xffff, b.getInt(), b.getShort() & 0xffff, b.get() & 0xff, readId(b));
            while (b.hasRemaining()) {
                if (b.get() != 0) {
                    throw new FormatException("descriptor padding is not zero");
                }
            }
            return d;
        }
    }

    /** What an unlock yields. Close it when the keys are no longer needed. */
    public record Unlocked(
            Identifier repoId, WireSize size, SecretBytes rootSecret, SecretBytes epochRoot, Descriptor descriptor)
            implements AutoCloseable {
        @Override
        public void close() {
            rootSecret.close();
            epochRoot.close();
        }
    }

    /** The public parameters, readable and bounded without any secret. */
    public record Header(
            WireSize size, Identifier repoId, Argon2.Params params, byte[] salt, boolean hasRecoverySlot) {}

    private Bootstrap() {}

    /**
     * Creates the object. {@code passphrase} is wiped; {@code recoverySecret}
     * may be empty. The caller keeps the root and epoch secrets it passed in.
     */
    public static byte[] create(
            WireSize size,
            Identifier repoId,
            SecretBytes rootSecret,
            SecretBytes epochRoot,
            Descriptor descriptor,
            char[] passphrase,
            Argon2.Params params,
            Optional<SecretBytes> recoverySecret,
            RandomSource random) {
        byte[] object = new byte[size.b()];
        ByteBuffer out = ByteBuffer.wrap(object);
        byte[] salt = random.bytes(Argon2.SALT_LENGTH);
        out.put(MAGIC)
                .putShort((short) ObjectEnvelope.FORMAT_MAJOR)
                .put((byte) (recoverySecret.isPresent() ? 2 : 1))
                .putInt(size.b())
                .put(repoId.bytes())
                .put((byte) KDF_ARGON2ID)
                .putInt(params.memoryKib())
                .putInt(params.iterations())
                .put((byte) params.parallelism())
                .put(salt);
        if (out.position() != HEADER_END) {
            throw new IllegalStateException("header arithmetic is wrong");
        }
        byte[] aad = Arrays.copyOf(object, HEADER_END);
        byte[] slotPlain = slotPlaintext(epochRoot, rootSecret);
        try {
            try (SecretBytes kek = Argon2.deriveKek(passphrase, salt, params)) {
                writeSlot(out, kek, aad, slotPlain, random);
            }
            if (recoverySecret.isPresent()) {
                out.put((byte) 1);
                try (SecretBytes kek = KeyHierarchy.deriveWith(recoverySecret.get(), KeyHierarchy.INFO_RECOVERY)) {
                    writeSlot(out, kek, aad, slotPlain, random);
                }
            } else {
                out.put((byte) 0);
                out.position(out.position() + Aead.NONCE_LENGTH + SLOT_SEALED);
            }
        } finally {
            SecretBytes.wipe(slotPlain);
        }
        if (out.position() != DESCRIPTOR_OFFSET) {
            throw new IllegalStateException("slot arithmetic is wrong");
        }
        byte[] nonce = random.bytes(Aead.NONCE_LENGTH);
        out.put(nonce);
        byte[] plain = new byte[size.b() - DESCRIPTOR_START - Aead.TAG_LENGTH];
        System.arraycopy(descriptor.encode(), 0, plain, 0, Descriptor.LENGTH);
        try (SecretBytes key = KeyHierarchy.deriveWith(rootSecret, KeyHierarchy.INFO_DESCRIPTOR)) {
            out.put(Aead.seal(key, nonce, aad, plain));
        }
        if (out.hasRemaining()) {
            throw new IllegalStateException("descriptor arithmetic is wrong");
        }
        return object;
    }

    private static byte[] slotPlaintext(SecretBytes epochRoot, SecretBytes rootSecret) {
        byte[] e = epochRoot.reveal();
        byte[] r = rootSecret.reveal();
        try {
            if (e.length != 32 || r.length != 32) {
                throw new IllegalArgumentException("secrets must be 32 bytes");
            }
            byte[] plain = new byte[SLOT_PLAINTEXT];
            System.arraycopy(e, 0, plain, 0, 32);
            System.arraycopy(r, 0, plain, 32, 32);
            return plain;
        } finally {
            SecretBytes.wipe(e);
            SecretBytes.wipe(r);
        }
    }

    private static void writeSlot(ByteBuffer out, SecretBytes kek, byte[] aad, byte[] slotPlain, RandomSource random) {
        byte[] nonce = random.bytes(Aead.NONCE_LENGTH);
        out.put(nonce).put(Aead.seal(kek, nonce, aad, slotPlain));
    }

    /** Reads and bounds the public header; no secret needed, no expensive work done. */
    public static Header header(byte[] object) {
        if (object.length < DESCRIPTOR_START + Aead.TAG_LENGTH) {
            throw new FormatException("bootstrap too short");
        }
        ByteBuffer in = ByteBuffer.wrap(object);
        byte[] magic = new byte[MAGIC.length];
        in.get(magic);
        if (!Arrays.equals(magic, MAGIC)) {
            throw new FormatException("bad bootstrap magic");
        }
        int major = in.getShort() & 0xffff;
        UnsupportedFormatException.requireMajor("the repository", major);
        int slots = in.get() & 0xff;
        if (slots != 1 && slots != 2) {
            throw new FormatException("bootstrap slot count out of bounds");
        }
        WireSize size = new WireSize(in.getInt());
        if (object.length != size.b()) {
            throw new FormatException("bootstrap is " + object.length + " bytes, B says " + size.b());
        }
        Identifier repoId = readId(in);
        int kdf = in.get() & 0xff;
        if (kdf != KDF_ARGON2ID) {
            throw new FormatException("unknown KDF " + kdf);
        }
        int memory = in.getInt();
        int iterations = in.getInt();
        int parallelism = in.get() & 0xff;
        Argon2.Params params = new Argon2.Params(memory, iterations, parallelism);
        byte[] salt = new byte[Argon2.SALT_LENGTH];
        in.get(salt);
        int recoveryFlag = object[HEADER_END + Aead.NONCE_LENGTH + SLOT_SEALED] & 0xff;
        if (recoveryFlag > 1) {
            throw new FormatException("invalid recovery flag");
        }
        boolean recovery = recoveryFlag == 1;
        if (slots == 2 && !recovery || slots == 1 && recovery) {
            throw new FormatException("slot count disagrees with the recovery flag");
        }
        return new Header(size, repoId, params, salt, recovery);
    }

    public static Unlocked unlockWithPassphrase(byte[] object, char[] passphrase) {
        try {
            Header header = header(object);
            try (SecretBytes kek = Argon2.deriveKek(passphrase, header.salt(), header.params())) {
                return unlock(object, header, kek, HEADER_END);
            }
        } finally {
            Arrays.fill(passphrase, '\0');
        }
    }

    public static Unlocked unlockWithRecovery(byte[] object, SecretBytes recoverySecret) {
        Header header = header(object);
        if (!header.hasRecoverySlot()) {
            throw new FormatException("this bootstrap has no recovery slot");
        }
        try (SecretBytes kek = KeyHierarchy.deriveWith(recoverySecret, KeyHierarchy.INFO_RECOVERY)) {
            return unlock(object, header, kek, HEADER_END + Aead.NONCE_LENGTH + SLOT_SEALED + 1);
        }
    }

    private static Unlocked unlock(byte[] object, Header header, SecretBytes kek, int slotOffset) {
        byte[] aad = Arrays.copyOf(object, HEADER_END);
        byte[] nonce = Arrays.copyOfRange(object, slotOffset, slotOffset + Aead.NONCE_LENGTH);
        byte[] sealed = Arrays.copyOfRange(
                object, slotOffset + Aead.NONCE_LENGTH, slotOffset + Aead.NONCE_LENGTH + SLOT_SEALED);
        byte[] plain = Aead.open(kek, nonce, aad, sealed);
        SecretBytes epochRoot = SecretBytes.copyOf(Arrays.copyOfRange(plain, 0, 32));
        SecretBytes rootSecret = SecretBytes.copyOf(Arrays.copyOfRange(plain, 32, 64));
        SecretBytes.wipe(plain);
        byte[] descNonce = Arrays.copyOfRange(object, DESCRIPTOR_OFFSET, DESCRIPTOR_START);
        byte[] descSealed = Arrays.copyOfRange(object, DESCRIPTOR_START, object.length);
        Descriptor descriptor;
        try (SecretBytes key = KeyHierarchy.deriveWith(rootSecret, KeyHierarchy.INFO_DESCRIPTOR)) {
            byte[] descPlain = Aead.open(key, descNonce, aad, descSealed);
            try {
                descriptor = Descriptor.decode(descPlain);
            } finally {
                SecretBytes.wipe(descPlain);
            }
        } catch (RuntimeException e) {
            epochRoot.close();
            rootSecret.close();
            throw e;
        }
        return new Unlocked(header.repoId(), header.size(), rootSecret, epochRoot, descriptor);
    }

    private static Identifier readId(ByteBuffer in) {
        byte[] id = new byte[Identifier.LENGTH];
        in.get(id);
        return new Identifier(id);
    }
}
