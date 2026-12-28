package io.fginc.syncr.crypto;

import java.security.GeneralSecurityException;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** AES-256-GCM with a 12-byte nonce and a 16-byte tag, from the JDK provider. */
public final class Aead {

    public static final int KEY_LENGTH = 32;
    public static final int NONCE_LENGTH = 12;
    public static final int TAG_LENGTH = 16;
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private Aead() {}

    /** Returns ciphertext followed by the tag. */
    public static byte[] seal(SecretBytes key, byte[] nonce, byte[] aad, byte[] plaintext) {
        return run(Cipher.ENCRYPT_MODE, key, nonce, aad, plaintext);
    }

    /**
     * Verifies the tag and returns the plaintext, or throws {@link FormatException}.
     *
     * @param sealed ciphertext followed by the tag
     */
    public static byte[] open(SecretBytes key, byte[] nonce, byte[] aad, byte[] sealed) {
        if (sealed.length < TAG_LENGTH) {
            throw new FormatException("sealed data shorter than the tag");
        }
        return run(Cipher.DECRYPT_MODE, key, nonce, aad, sealed);
    }

    private static byte[] run(int mode, SecretBytes key, byte[] nonce, byte[] aad, byte[] input) {
        if (nonce.length != NONCE_LENGTH) {
            throw new IllegalArgumentException("nonce must be " + NONCE_LENGTH + " bytes");
        }
        if (key.length() != KEY_LENGTH) {
            throw new IllegalArgumentException("key must be " + KEY_LENGTH + " bytes");
        }
        byte[] raw = key.reveal();
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(mode, new SecretKeySpec(raw, "AES"), new GCMParameterSpec(TAG_LENGTH * 8, nonce));
            cipher.updateAAD(aad);
            return cipher.doFinal(input);
        } catch (AEADBadTagException e) {
            throw new FormatException("authentication failed", e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM unavailable", e);
        } finally {
            SecretBytes.wipe(raw);
        }
    }
}
