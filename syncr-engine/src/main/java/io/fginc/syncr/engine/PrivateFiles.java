package io.fginc.syncr.engine;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;

/** Creates private local state before writing secret bytes; never follows a secret-file symlink. */
public final class PrivateFiles {
    private PrivateFiles() {}

    public static Path directory(Path directory) throws IOException {
        if (Files.isSymbolicLink(directory)) {
            throw new IOException("refusing symbolic link for private directory: " + directory);
        }
        Files.createDirectories(directory, attributes(directory, true));
        restrict(directory, true);
        return directory;
    }

    public static void restrict(Path path, boolean directory) throws IOException {
        if (Files.isSymbolicLink(path)) {
            throw new IOException("refusing symbolic link for private state: " + path);
        }
        if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
            return;
        }
        AclFileAttributeView view =
                Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) {
            throw new IOException("filesystem cannot enforce owner-only access for " + path);
        }
        AclEntry.Builder entry = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(view.getOwner())
                .setPermissions(EnumSet.allOf(AclEntryPermission.class));
        if (directory) {
            entry.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
        }
        view.setAcl(List.of(entry.build()));
    }

    public static void write(Path file, String text) throws IOException {
        Path target = file.toAbsolutePath().normalize();
        directory(target.getParent());
        publish(target, out -> out.write(text.getBytes(StandardCharsets.UTF_8)));
    }

    /** Serialize the reload and replacement, including callers in other JVMs. The lock
     * is a stable sibling because replacing the target changes its file identity. */
    static synchronized void update(Path file, Replace action) throws IOException {
        Path gate = file.resolveSibling(file.getFileName() + ".lock");
        try (FileChannel channel = FileChannel.open(
                        gate,
                        java.util.Set.of(
                                StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                        attributes(gate, false));
                var lock = channel.lock()) {
            if (!lock.isValid()) throw new IOException("cannot lock " + file);
            action.run();
        }
    }

    @FunctionalInterface
    interface Content {
        void write(OutputStream out) throws IOException;
    }

    enum Boundary {
        STAGED,
        WRITTEN,
        FLUSHED,
        BEFORE_REPLACE,
        REPLACED,
        DIRECTORY_FLUSHED
    }

    @FunctionalInterface
    interface Probe {
        void reached(Boundary boundary) throws IOException;
    }

    /** The caller owns parent directory policy. In particular exporting a recovery
     * kit must never change permissions on an arbitrary destination directory. */
    static void publish(Path file, Content content) throws IOException {
        publish(file, content, ignored -> {});
    }

    static void publish(Path file, Content content, Probe probe) throws IOException {
        Path target = file.toAbsolutePath();
        if (Files.isSymbolicLink(target)) {
            throw new IOException("refusing symbolic link for private file: " + target);
        }
        Path temporary = Files.createTempFile(target.getParent(), ".syncr-secret-", ".tmp", attributes(target, false));
        try {
            restrict(temporary, false);
            probe.reached(Boundary.STAGED);
            try (FileChannel channel =
                    FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                content.write(Channels.newOutputStream(channel));
                probe.reached(Boundary.WRITTEN);
                channel.force(true);
                probe.reached(Boundary.FLUSHED);
            }
            probe.reached(Boundary.BEFORE_REPLACE);
            replace(temporary, target);
            probe.reached(Boundary.REPLACED);
            forceDirectory(target.getParent());
            probe.reached(Boundary.DIRECTORY_FLUSHED);
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException cleanup) {
                // The same handle that can refuse a replace can refuse this delete, and a failure
                // here would replace the exception that says what actually went wrong. A leftover
                // temporary is owner-only and harmless; losing the diagnosis is not.
            }
        }
    }

    /**
     * Puts the finished bytes in place, retrying where a refusal can be somebody else looking.
     *
     * <p>Replacing a file on Windows fails with {@link AccessDeniedException} while any handle to
     * the target is open without delete sharing, and a virus scanner or an indexer opens files it
     * has just seen written. The refusal is real but momentary, and syncr's answer to it was to
     * stop: every private file goes through here, so a scanner glancing at an epoch anchor turned
     * into "cannot preserve local epoch anchor; refusing to continue".
     *
     * <p>On a POSIX filesystem a rename over an open file is not refused at all, so there is
     * nothing transient to wait for and an {@code AccessDeniedException} means what it says. The
     * retry is therefore Windows-only, bounded, and still ends in the original refusal.
     */
    static void replace(Path temporary, Path target) throws IOException {
        replace(
                temporary,
                target,
                () -> Files.move(
                        temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING));
    }

    /** What a replace does; a seam, so the retry can be tested without a Windows scanner. */
    @FunctionalInterface
    interface Replace {
        void run() throws IOException;
    }

    static final int REPLACE_ATTEMPTS = 10;

    static final Duration REPLACE_WAIT = Duration.ofMillis(50);

    static void replace(Path temporary, Path target, Replace move) throws IOException {
        replace(move, transientRefusalsArePossible(target));
    }

    /**
     * Whether a refusal here can be somebody else's handle rather than this caller's permissions.
     * A POSIX rename over an open file is not refused, so there is nothing to wait for.
     */
    static boolean transientRefusalsArePossible(Path target) {
        return !target.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    static void replace(Replace move, boolean transientRefusalsArePossible) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                move.run();
                return;
            } catch (AccessDeniedException refused) {
                if (!transientRefusalsArePossible || attempt == REPLACE_ATTEMPTS) throw refused;
                try {
                    Thread.sleep(REPLACE_WAIT.toMillis());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw refused;
                }
            }
        }
    }

    static void forceDirectory(Path directory) throws IOException {
        // Windows does not expose directory handles through FileChannel. On POSIX,
        // persist the rename as well as the file bytes before acknowledging it.
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
                channel.force(true);
            }
        }
    }

    private static FileAttribute<?>[] attributes(Path path, boolean directory) {
        return path.getFileSystem().supportedFileAttributeViews().contains("posix")
                ? new FileAttribute<?>[] {
                    PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"))
                }
                : new FileAttribute<?>[0];
    }
}
