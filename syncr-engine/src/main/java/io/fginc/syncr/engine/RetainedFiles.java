package io.fginc.syncr.engine;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Strict desktop durability primitives for the retained repository and its frozen intents. */
final class RetainedFiles {
    private RetainedFiles() {}

    static void check(Path path) throws IOException {
        Path current = path.toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isSymbolicLink(current)) {
                throw new IOException("symbolic link in retained state path: " + current);
            }
            current = current.getParent();
        }
    }

    /**
     * This platform cannot provide the durability retained P2P history depends on. It is a
     * refusal, not a disk, permission or integrity failure, and no retry or cleanup helps.
     */
    static final class UnsupportedPlatform extends IOException {
        UnsupportedPlatform(String message) {
            super(message);
        }
    }

    static void directory(Path dir) throws IOException {
        check(dir);
        if (!dir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            throw new UnsupportedPlatform("direct P2P keeps retained history, which needs POSIX owner-only "
                    + "permissions and tested file and directory forcing; this platform or filesystem does not "
                    + "provide them. Backend synchronization is unaffected");
        }
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            directory(dir.getParent());
            PrivateFiles.directory(dir);
            force(dir.getParent());
        }
        PrivateFiles.restrict(dir, true);
    }

    static void force(Path dir) throws IOException {
        check(dir);
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    static void write(Path file, byte[] bytes) throws IOException {
        check(file);
        try (FileChannel channel = FileChannel.open(
                file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            PrivateFiles.restrict(file, false);
            writeFully(channel, ByteBuffer.wrap(bytes));
            channel.force(true);
        }
    }

    static void writeFully(WritableByteChannel channel, ByteBuffer bytes) throws IOException {
        int stalled = 0;
        while (bytes.hasRemaining()) {
            if (channel.write(bytes) == 0) {
                if (++stalled > 100) {
                    throw new IOException("retained storage made no write progress; free space and retry");
                }
            } else {
                stalled = 0;
            }
        }
    }
}
