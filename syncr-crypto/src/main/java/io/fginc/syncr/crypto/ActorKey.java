package io.fginc.syncr.crypto;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;

/**
 * The Ed25519 key of one actor incarnation (FORMAT.md section 8). The actor's
 * identifier is a hash of its public key, so a record that carries the key and
 * a signature proves by itself which device wrote it. A device keeps the seed
 * in its local state and never shares it; a new incarnation gets a new key.
 */
public final class ActorKey {

    public static final int SEED_LENGTH = 32;
    public static final int PUBLIC_LENGTH = 32;
    public static final int SIGNATURE_LENGTH = 64;
    private static final byte[] ACTOR_DOMAIN = "syncr/v2/actor".getBytes(StandardCharsets.US_ASCII);

    private final Ed25519PrivateKeyParameters privateKey;
    private final byte[] publicKey;
    private final Identifier actor;

    private ActorKey(byte[] seed) {
        privateKey = new Ed25519PrivateKeyParameters(seed, 0);
        publicKey = privateKey.generatePublicKey().getEncoded();
        actor = actorOf(publicKey);
    }

    public static ActorKey generate(RandomSource random) {
        byte[] seed = random.bytes(SEED_LENGTH);
        try {
            return new ActorKey(seed);
        } finally {
            SecretBytes.wipe(seed);
        }
    }

    /** Reads back what {@link #seed()} returned. */
    public static ActorKey fromSeed(byte[] seed) {
        if (seed.length != SEED_LENGTH) {
            throw new IllegalArgumentException("actor seed must be " + SEED_LENGTH + " bytes");
        }
        return new ActorKey(seed);
    }

    /** The only secret part, for durable local storage; wipe the copy afterwards. */
    public byte[] seed() {
        return privateKey.getEncoded();
    }

    public byte[] publicKey() {
        return publicKey.clone();
    }

    public Identifier actor() {
        return actor;
    }

    public byte[] sign(byte[] message) {
        Ed25519Signer signer = new Ed25519Signer();
        signer.init(true, privateKey);
        signer.update(message, 0, message.length);
        return signer.generateSignature();
    }

    /** The identifier of the actor that holds the private half of {@code publicKey}. */
    public static Identifier actorOf(byte[] publicKey) {
        if (publicKey.length != PUBLIC_LENGTH) {
            throw new FormatException("actor public key must be " + PUBLIC_LENGTH + " bytes");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(ACTOR_DOMAIN);
            return new Identifier(Arrays.copyOf(digest.digest(publicKey), Identifier.LENGTH));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from this runtime", e);
        }
    }

    /** False for a wrong signature and for bytes that are not a public key. */
    public static boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
        if (publicKey.length != PUBLIC_LENGTH || signature.length != SIGNATURE_LENGTH) {
            return false;
        }
        Ed25519PublicKeyParameters key;
        try {
            key = new Ed25519PublicKeyParameters(publicKey, 0);
        } catch (IllegalArgumentException e) {
            return false;
        }
        Ed25519Signer verifier = new Ed25519Signer();
        verifier.init(false, key);
        verifier.update(message, 0, message.length);
        return verifier.verifySignature(signature);
    }

    @Override
    public String toString() {
        return "ActorKey[" + actor + ", private key redacted]";
    }
}
