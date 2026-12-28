package io.fginc.syncr.engine.peer;

import io.fginc.syncr.crypto.Aead;
import io.fginc.syncr.crypto.Argon2;
import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Hkdf;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.crypto.SecretBytes;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;

/**
 * An offer travels sealed under the repository's own passphrase, with the salt in the clear.
 *
 * <p>This is [Syncany's answer](https://syncany.readthedocs.io/en/latest/security.html) to the same
 * problem: a link that carries everything needed to join is encrypted with the repository password
 * so that it can be sent over a channel nobody trusts. Discovery is such a channel by construction
 * — a datagram anybody on the link or the tailnet can ask for — and the device that is meant to
 * join already needs that passphrase, so requiring it here costs the right person nothing.
 *
 * <p>What stays in the clear is the label, because a browse nobody can read is a browse nobody
 * uses. A stranger therefore learns that this device offers something called Notes, and not the
 * repository it belongs to, the epoch it is at, its bootstrap or the actor that writes it.
 *
 * <p>The key is derived once, when the offer is armed. Deriving per datagram would let anyone on
 * the network spend a responder's CPU at 64 MiB a probe; sealing per datagram is AES-GCM and
 * costs nothing, which matters because the invite differs per asker.
 */
final class OfferSeal {
    /** Domain separation, as everywhere else keys are derived in this repository. */
    private static final byte[] INFO = "syncr/p2p/v1/offer".getBytes(StandardCharsets.US_ASCII);

    static final int SALT_BYTES = Argon2.SALT_LENGTH;

    private OfferSeal() {}

    static byte[] salt(RandomSource random) {
        return random.bytes(SALT_BYTES);
    }

    /**
     * The key an offer is sealed with: Argon2id over the passphrase and the published salt, then
     * HKDF so that this key cannot be confused with the key the same passphrase produces anywhere
     * else in the format.
     */
    static SecretBytes key(char[] passphrase, byte[] salt) {
        if (salt.length != SALT_BYTES) throw new IllegalArgumentException("an offer salt is 16 bytes");
        // deriveKek wipes the array it is handed, by contract. A browse opens one offer after
        // another with the same passphrase, and a caller whose characters vanished after the first
        // would derive every later key from zeroes and report the right passphrase as the wrong
        // one. The clone is what gets wiped.
        byte[] raw = null;
        try (SecretBytes kek = Argon2.deriveKek(passphrase.clone(), salt, Argon2.Params.recommended())) {
            raw = kek.reveal();
            return SecretBytes.adopt(Hkdf.derive(raw, salt, INFO, Aead.KEY_LENGTH));
        } finally {
            if (raw != null) Arrays.fill(raw, (byte) 0);
        }
    }

    /**
     * Seals one invite. The device and the label are authenticated but not encrypted, so a sealed
     * offer cannot be lifted out of one device's announcement and replayed in another's, or
     * relabelled to look like a folder it is not.
     */
    static byte[] seal(SecretBytes key, String deviceId, String label, String invite, RandomSource random) {
        byte[] nonce = random.bytes(Aead.NONCE_LENGTH);
        byte[] sealed = Aead.seal(key, nonce, aad(deviceId, label), invite.getBytes(StandardCharsets.US_ASCII));
        byte[] out = new byte[nonce.length + sealed.length];
        System.arraycopy(nonce, 0, out, 0, nonce.length);
        System.arraycopy(sealed, 0, out, nonce.length, sealed.length);
        return out;
    }

    /**
     * The invite, if this passphrase is the repository's. A wrong one is an empty answer rather
     * than an exception: on a network anyone can announce anything, so "this did not open" is an
     * ordinary outcome and not a fault to report.
     */
    static Optional<String> open(SecretBytes key, String deviceId, String label, byte[] sealed) {
        if (sealed.length <= Aead.NONCE_LENGTH) return Optional.empty();
        byte[] nonce = Arrays.copyOf(sealed, Aead.NONCE_LENGTH);
        byte[] body = Arrays.copyOfRange(sealed, Aead.NONCE_LENGTH, sealed.length);
        try {
            return Optional.of(
                    new String(Aead.open(key, nonce, aad(deviceId, label), body), StandardCharsets.US_ASCII));
        } catch (FormatException wrongKeyOrTampered) {
            return Optional.empty();
        }
    }

    private static byte[] aad(String deviceId, String label) {
        byte[] device = HexFormat.of().parseHex(deviceId);
        byte[] name = label.getBytes(StandardCharsets.UTF_8);
        byte[] aad = new byte[device.length + name.length];
        System.arraycopy(device, 0, aad, 0, device.length);
        System.arraycopy(name, 0, aad, device.length, name.length);
        return aad;
    }
}
