/**
 * The cryptographic layer of FORMAT.md sections 3, 5 and 6 (SYN-009):
 * identifiers, HKDF, Argon2id, AES-256-GCM, the B-byte wire envelope with
 * its associated data, and the bootstrap object with passphrase and recovery
 * slots. It owns no layout above the envelope; manifests, changesets and
 * commits are {@code syncr-format}'s.
 *
 * <p>Rules: every secret lives in a {@link io.fginc.syncr.crypto.SecretBytes}
 * that never renders and can be wiped; a reader verifies the tag before
 * parsing a single body byte; bounds are checked before any allocation or
 * expensive derivation; a nonce is supplied by the caller from a
 * {@link io.fginc.syncr.crypto.RandomSource} exactly once per object
 * name, and retries reuse the frozen ciphertext rather than sealing again.
 */
package io.fginc.syncr.crypto;
