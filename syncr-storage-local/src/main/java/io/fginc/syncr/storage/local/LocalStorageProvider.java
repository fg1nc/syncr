package io.fginc.syncr.storage.local;

import io.fginc.syncr.storage.spi.Capabilities;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/** See the package documentation. Sessions are cheap and hold no resources between calls. */
public final class LocalStorageProvider implements StorageProvider {

    static final String TEMP_PREFIX = ".tmp-";
    private static final Capabilities CAPABILITIES =
            new Capabilities(false, false, false, false, true, false, false, true);
    private static final int SETTLE_ATTEMPTS = 20;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Path root;
    private final int pageSize;
    private final HardLinks hardLinks;

    LocalStorageProvider(Path root, int pageSize) {
        this(root, pageSize, Files::createLink);
    }

    /** {@code hardLinks} replaces the volume's own, so a test can stand on a volume that has none. */
    LocalStorageProvider(Path root, int pageSize, HardLinks hardLinks) {
        this.root = root.toAbsolutePath();
        this.pageSize = pageSize;
        this.hardLinks = hardLinks;
    }

    /** {@link Files#createLink}: gives {@code existing} the additional name {@code link}, never replacing one. */
    @FunctionalInterface
    interface HardLinks {
        void create(Path link, Path existing) throws IOException;
    }

    public Path root() {
        return root;
    }

    @Override
    public Capabilities capabilities() {
        return CAPABILITIES;
    }

    private Path file(ObjectKey key) {
        return root.resolve(key.namespace()).resolve(key.name());
    }

    @Override
    public ListPage list(String namespace, Optional<String> pageToken) {
        Path dir = root.resolve(namespace);
        if (!Files.isDirectory(dir)) {
            return new ListPage(List.of(), Optional.empty());
        }
        List<String> names = new ArrayList<>();
        List<String> children = new ArrayList<>();
        try (Stream<Path> entries = Files.list(dir)) {
            entries.forEach(p -> {
                String name = p.getFileName().toString();
                if (name.startsWith(TEMP_PREFIX) || name.startsWith(".")) {
                    return;
                }
                if (Files.isDirectory(p)) {
                    children.add(name);
                } else if (Files.isRegularFile(p)) {
                    names.add(name);
                }
            });
        } catch (IOException e) {
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot list " + dir, null, e);
        }
        Collections.sort(names);
        Collections.sort(children);
        int start = pageToken.map(Integer::parseInt).orElse(0);
        int end = Math.min(names.size(), start + pageSize);
        Optional<String> next = end < names.size() ? Optional.of(Integer.toString(end)) : Optional.empty();
        return new ListPage(names.subList(start, end), start == 0 ? children : List.of(), next);
    }

    @Override
    public long get(ObjectKey key, OutputStream destination, long maxLength) {
        Path file = file(key);
        long size;
        try {
            size = Files.size(file);
        } catch (NoSuchFileException e) {
            throw new StorageException(FailureKind.NOT_FOUND, key.toString(), null, e);
        } catch (IOException e) {
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot stat " + key, null, e);
        }
        if (size > maxLength) {
            throw new StorageException(
                    FailureKind.INTEGRITY_FAILURE, key + " is " + size + " bytes, caller accepts " + maxLength);
        }
        try (InputStream in = Files.newInputStream(file)) {
            long copied = 0;
            byte[] buffer = new byte[64 * 1024];
            while (true) {
                // A successful stat is only a hint: the source may grow before or during the read.
                int allowed = (int) Math.min(buffer.length, maxLength - copied);
                int count = in.read(buffer, 0, allowed == 0 ? 1 : allowed);
                if (count < 0) {
                    break;
                }
                if (count > maxLength - copied) {
                    throw new StorageException(
                            FailureKind.INTEGRITY_FAILURE, key + " exceeds " + maxLength + " bytes while reading");
                }
                destination.write(buffer, 0, count);
                copied += count;
            }
            if (copied != size) {
                throw new StorageException(FailureKind.INTEGRITY_FAILURE, key + " changed while reading");
            }
            return copied;
        } catch (NoSuchFileException e) {
            throw new StorageException(FailureKind.NOT_FOUND, key.toString(), null, e);
        } catch (IOException e) {
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot read " + key, null, e);
        }
    }

    @Override
    public PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
        Path target = file(key);
        if (Files.exists(target)) {
            return settle(key, target, source, length);
        }
        Path dir = target.getParent();
        Path temp = dir.resolve(TEMP_PREFIX + key.name() + "-" + randomHex());
        try {
            Files.createDirectories(dir);
            long copied;
            try (InputStream in = source.open();
                    FileChannel out = FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                copied = in.transferTo(java.nio.channels.Channels.newOutputStream(out));
                if (copied != length) {
                    throw new StorageException(
                            FailureKind.INTEGRITY_FAILURE,
                            key + ": source has " + copied + " bytes, declared " + length);
                }
                out.force(true);
            }
            return publish(key, temp, target, source, length);
        } catch (IOException e) {
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot write " + key, null, e);
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // a leftover temp file is invisible to listings and harmless
            }
        }
    }

    /**
     * Gives the completed upload its final name without ever replacing one: a hard link where the
     * volume has them, a {@link NameClaim} elsewhere.
     */
    private PutOutcome publish(ObjectKey key, Path temp, Path target, ReplayableSource source, long length)
            throws IOException {
        NameClaim claim = NameClaim.on(target);
        try {
            hardLinks.create(target, temp);
        } catch (FileAlreadyExistsException raced) {
            return settle(key, target, source, length);
        } catch (IOException | UnsupportedOperationException e) {
            if (supportsHardLinks(temp)) {
                throw e;
            }
            return publishUnderClaim(key, claim, temp, target, source, length);
        }
        // A client that sees no hard links on this same volume may have looked for the target before the link.
        if (!claim.present()) {
            return PutOutcome.CONFIRMED;
        }
        return claim.awaitRelease() ? settle(key, target, source, length) : PutOutcome.UNKNOWN;
    }

    private PutOutcome publishUnderClaim(
            ObjectKey key, NameClaim claim, Path temp, Path target, ReplayableSource source, long length)
            throws IOException {
        if (!claim.acquire(temp)) {
            throw new StorageException(
                    FailureKind.INTEGRITY_FAILURE, key + " is claimed for different bytes by " + claim);
        }
        if (present(target)) {
            claim.release();
            return settle(key, target, source, length);
        }
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            // Windows refuses to replace a file somebody is reading, here one with the same bytes.
            if (!present(target)) {
                throw e;
            }
            claim.release();
            return settle(key, target, source, length);
        }
        claim.release();
        return PutOutcome.CONFIRMED;
    }

    /** Whether the volume makes hard links at all, asked with a hidden name after one could not be made. */
    private boolean supportsHardLinks(Path temp) {
        Path probe = temp.resolveSibling(TEMP_PREFIX + "link-" + randomHex());
        try {
            hardLinks.create(probe, temp);
        } catch (IOException | UnsupportedOperationException e) {
            return false;
        }
        try {
            Files.deleteIfExists(probe);
        } catch (IOException ignored) {
            // as invisible and harmless as a leftover temp file
        }
        return true;
    }

    /** Unlike {@link Files#exists}, a target that cannot be examined is an error and not an absence. */
    private static boolean present(Path target) throws IOException {
        try {
            Files.readAttributes(target, BasicFileAttributes.class);
            return true;
        } catch (NoSuchFileException e) {
            return false;
        }
    }

    /**
     * The name is taken: identical bytes are a retry, anything else is refused. HFS+ can report a
     * file missing for an instant while its writer removes the temporary name, hence the attempts.
     */
    private static PutOutcome settle(ObjectKey key, Path target, ReplayableSource source, long length) {
        for (int attempt = 1; ; attempt++) {
            try {
                if (sameBytes(target, source, length)) {
                    return PutOutcome.CONFIRMED;
                }
                throw new StorageException(FailureKind.INTEGRITY_FAILURE, "different bytes under existing " + key);
            } catch (IOException e) {
                if (!(e instanceof NoSuchFileException) || attempt == SETTLE_ATTEMPTS) {
                    throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot compare " + target, null, e);
                }
                NameClaim.pause();
            }
        }
    }

    private static boolean sameBytes(Path existing, ReplayableSource source, long length) throws IOException {
        if (Files.size(existing) != length) {
            return false;
        }
        try (InputStream a = Files.newInputStream(existing);
                InputStream b = source.open()) {
            byte[] bufA = new byte[8192];
            byte[] bufB = new byte[8192];
            while (true) {
                int na = a.readNBytes(bufA, 0, bufA.length);
                int nb = b.readNBytes(bufB, 0, bufB.length);
                if (na != nb || !java.util.Arrays.equals(bufA, 0, na, bufB, 0, nb)) {
                    return false;
                }
                if (na == 0) {
                    return true;
                }
            }
        }
    }

    /** The directory's modification time in nanoseconds; it moves whenever a direct entry appears or goes. */
    @Override
    public Optional<String> changeToken(String namespace) {
        Path dir = root.resolve(namespace);
        try {
            return Optional.of(Long.toString(Files.readAttributes(dir, BasicFileAttributes.class)
                    .lastModifiedTime()
                    .to(java.util.concurrent.TimeUnit.NANOSECONDS)));
        } catch (NoSuchFileException e) {
            return Optional.of("absent");
        } catch (IOException e) {
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot stat " + dir, null, e);
        }
    }

    @Override
    public void delete(ObjectKey key) {
        try {
            Files.deleteIfExists(file(key));
        } catch (IOException e) {
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot delete " + key, null, e);
        }
    }

    @Override
    public void close() {}

    private static String randomHex() {
        byte[] b = new byte[8];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }
}
