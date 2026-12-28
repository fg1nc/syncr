/**
 * The fixed-size object layer of FORMAT.md sections 4, 7 and 8 (SYN-010):
 * packing file bytes into DATA objects, manifests and their continuation
 * pages, changeset trees, commit roots, and the writer and reader facades
 * the engine uses. Everything below the payload is
 * {@code syncr-crypto}'s {@code ObjectEnvelope}; everything above is the
 * engine's.
 *
 * <p>Every reader verifies an object's SHA-256 against the reference that
 * named it before opening it, so a provider that swaps same-named bytes is
 * caught before decryption is attempted. Every writer produces objects of
 * exactly B bytes and hands them back in upload order, commit root last.
 */
package io.fginc.syncr.format;
