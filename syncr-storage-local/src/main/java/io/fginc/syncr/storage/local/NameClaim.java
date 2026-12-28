package io.fginc.syncr.storage.local;

import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Decides which bytes may be published under a name on a volume without hard links, using the one
 * no-replace operation every filesystem has: exclusive creation.
 *
 * <p>The claim is a hidden file beside the target holding the SHA-256 of the bytes the name is for.
 * Whoever creates it decides; a writer with the same bytes may continue in its place, which is how a
 * retry gets past the claim of an attempt that crashed; a writer with other bytes is refused. The
 * holder looks for the target after claiming, and removes the claim only once the target exists, so
 * every later claimant finds the target. A failed publication leaves its claim in place.
 *
 * <p>A claim without a complete digest belongs to a writer that is between creating and filling it,
 * or that died there. Others wait briefly, then fail with a retryable error, and remove the claim
 * once it is {@link #ABANDONED_AFTER} old. A writer that needed longer than {@link #FILL_WITHIN}
 * gives up its attempt, so a claim that gets removed was never acted on.
 */
final class NameClaim {

    static final String PREFIX = ".claim-";
    static final Duration ABANDONED_AFTER = Duration.ofMinutes(10);
    private static final Duration FILL_WITHIN = Duration.ofMinutes(1);
    private static final Duration WAIT = Duration.ofSeconds(2);
    private static final int DIGEST_LENGTH = 64;

    private final Path file;

    private NameClaim(Path file) {
        this.file = file;
    }

    static NameClaim on(Path target) {
        return new NameClaim(target.resolveSibling(PREFIX + target.getFileName()));
    }

    /**
     * Claims the name for the bytes of {@code upload}, a file this writer has just completed on the
     * same volume; its modification time serves as that volume's clock.
     *
     * @return false when the name is claimed for different bytes
     */
    boolean acquire(Path upload) throws IOException {
        String digest = sha256(upload);
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (true) {
            AccessDeniedException denied = null;
            try {
                create(digest);
                return true;
            } catch (FileAlreadyExistsException taken) {
                try {
                    Optional<String> holder = holder();
                    if (holder.isPresent()) {
                        return holder.get().equals(digest);
                    }
                    long age = Files.getLastModifiedTime(upload).toMillis()
                            - Files.getLastModifiedTime(file).toMillis();
                    if (age > ABANDONED_AFTER.toMillis()) {
                        Files.deleteIfExists(file);
                        continue;
                    }
                } catch (NoSuchFileException released) {
                    continue;
                } catch (AccessDeniedException e) {
                    denied = e;
                }
            } catch (AccessDeniedException e) {
                denied = e;
            }
            // Windows denies access to a claim while its holder removes it. A denial that lasts is a real one.
            if (System.nanoTime() > deadline) {
                if (denied != null) {
                    throw denied;
                }
                throw new StorageException(
                        FailureKind.RETRYABLE_TRANSPORT,
                        "another writer has started claiming the name and not finished: " + file + "; retry, or"
                                + " delete that file if no other device is writing to this repository");
            }
            pause();
        }
    }

    boolean present() {
        return Files.exists(file);
    }

    /** Waits for the claim to go; false when it is still there after the wait. */
    boolean awaitRelease() {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (present()) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            pause();
        }
        return true;
    }

    /**
     * Only for a holder that has seen the target exist, or never finished claiming. A claim that
     * cannot be removed is hidden and harmless.
     */
    void release() {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // writers find the target before they look at the claim, or see the claim expire
        }
    }

    private void create(String digest) throws IOException {
        long started = System.currentTimeMillis();
        FileChannel opened = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        // From here on the file is this writer's own, and it can be removed again when it cannot be filled.
        try (FileChannel out = opened) {
            ByteBuffer content = ByteBuffer.wrap(digest.getBytes(StandardCharsets.US_ASCII));
            while (content.hasRemaining()) {
                out.write(content);
            }
        } catch (IOException e) {
            if (inTime(started)) {
                release();
            }
            throw e;
        }
        if (!inTime(started)) {
            throw new IOException("claiming the name took too long: " + file);
        }
    }

    /** Wall-clock time, because the monotonic clock can stand still while the machine sleeps. */
    private static boolean inTime(long started) {
        return System.currentTimeMillis() - started <= FILL_WITHIN.toMillis();
    }

    @Override
    public String toString() {
        return file.toString();
    }

    /** The complete digest in the claim, or empty while it is not there. */
    private Optional<String> holder() throws IOException {
        byte[] content;
        try (InputStream in = Files.newInputStream(file)) {
            content = in.readNBytes(DIGEST_LENGTH + 1);
        }
        String text = new String(content, StandardCharsets.US_ASCII);
        return text.matches("[0-9a-f]{" + DIGEST_LENGTH + "}") ? Optional.of(text) : Optional.empty();
    }

    private static String sha256(Path upload) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new DigestInputStream(Files.newInputStream(upload), digest)) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java platform has SHA-256", e);
        }
    }

    static void pause() {
        try {
            Thread.sleep(10);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StorageException(
                    FailureKind.RETRYABLE_TRANSPORT, "interrupted while waiting for another writer", null, e);
        }
    }
}
