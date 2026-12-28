package io.fginc.syncr.format;

import io.fginc.syncr.crypto.Aead;
import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.KeyHierarchy;
import io.fginc.syncr.crypto.ObjectEnvelope;
import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.crypto.SecretBytes;
import io.fginc.syncr.crypto.WireSize;
import java.util.List;

/**
 * Seals payloads into named wire objects and opens them back, using the
 * repository's key hierarchies: the current epoch's for sealing, and every
 * epoch this client may read for opening, newest first (an object does not
 * say which epoch sealed it; the tag tells). Names in the {@code objects}
 * namespace are random identifiers; commit names are deterministic
 * (FORMAT.md section 4).
 */
public final class ObjectSealer {

    private final List<KeyHierarchy> ring;
    private final KeyHierarchy keys;
    private final WireSize size;
    private final RandomSource random;

    public ObjectSealer(KeyHierarchy keys, WireSize size, RandomSource random) {
        this(List.of(keys), size, random);
    }

    /** {@code ring} holds the current epoch's hierarchy first, then older epochs this client still reads. */
    public ObjectSealer(List<KeyHierarchy> ring, WireSize size, RandomSource random) {
        if (ring.isEmpty()) {
            throw new IllegalArgumentException("a sealer needs at least one key hierarchy");
        }
        this.ring = List.copyOf(ring);
        this.keys = ring.getFirst();
        this.size = size;
        this.random = random;
    }

    public WireSize size() {
        return size;
    }

    public static String objectsNamespace(Identifier name) {
        return "objects/" + name.prefix();
    }

    public static String commitNamespace(Identifier actor, long seq) {
        return "commits/" + actor.encoded() + "/" + (seq / 1000);
    }

    public static String commitName(long seq) {
        return String.format("%020d", seq);
    }

    /** Seals under a fresh random identifier in the objects namespace. */
    public SealedObject seal(ObjectKind kind, byte[] payload) {
        Identifier name = Identifier.random(random);
        return sealAt(kind, objectsNamespace(name), name.encoded(), payload);
    }

    /** Seals under an explicit namespace and name, used for commit roots. */
    public SealedObject sealAt(ObjectKind kind, String namespace, String name, byte[] payload) {
        ObjectEnvelope.Identity identity = new ObjectEnvelope.Identity(keys.repoId(), size, namespace, name);
        try (SecretBytes key = keys.objectKey(kind, name)) {
            byte[] bytes = ObjectEnvelope.seal(identity, key, random.bytes(Aead.NONCE_LENGTH), kind, 0, payload);
            return new SealedObject(kind, namespace, name, bytes, Sha256.of(bytes));
        }
    }

    /**
     * Verifies and decrypts; the kind must match what the caller expects. An
     * object sealed in an earlier epoch opens under that epoch's keys; the
     * newest are tried first and the first failure is reported when none fit.
     */
    public byte[] open(ObjectKind expected, String namespace, String name, byte[] bytes) {
        ObjectEnvelope.Identity identity = new ObjectEnvelope.Identity(keys.repoId(), size, namespace, name);
        FormatException first = null;
        for (KeyHierarchy hierarchy : ring) {
            ObjectEnvelope.Body body;
            try (SecretBytes key = hierarchy.objectKey(expected, name)) {
                body = ObjectEnvelope.open(identity, key, bytes);
            } catch (FormatException e) {
                if (first == null) {
                    first = e;
                }
                continue;
            }
            if (body.kind() != expected) {
                throw new FormatException(
                        "expected " + expected + " but " + namespace + "/" + name + " is " + body.kind());
            }
            return body.payload();
        }
        throw first;
    }
}
