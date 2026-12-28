package io.fginc.syncr.engine;

import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.state.h2.ApplyJournal;
import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Takes whatever stands at an apply destination out of the way with one
 * rename, so its bytes can be verified where no path leads to them. The
 * content waits at {@code .syncr/preimages/<journal id>.displaced}: the id of
 * the durable REPLACING row is all a restart needs to find it, so
 * {@link #take()} MUST only run once that row is committed.
 *
 * <p>Displaced content is never deleted. It goes back to its path
 * ({@link #settle}) or into the preimage area ({@link #retain}). Neither
 * overwrites a file that appeared at the path in the meantime.
 *
 * <p>Hashing a large file takes seconds. {@link #is} tells in one metadata
 * read whether the displaced file looks like the one last verified, so a
 * replacement can take the name first and call {@link #keep} afterwards. That
 * hash stays necessary: metadata alone misses an edit that restores it.
 */
final class Displacement {
    /** What a rename leaves alone. {@code key} is null where the platform has no file key, as on Windows. */
    record Identity(Object key, long size, FileTime modified) {
        /** Null when no regular file is there. */
        static Identity of(Path file) throws IOException {
            try {
                var a = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                return a.isRegularFile() ? new Identity(a.fileKey(), a.size(), a.lastModifiedTime()) : null;
            } catch (NoSuchFileException e) {
                return null;
            }
        }
    }

    private final Workspace ws;
    private final Path destination;
    private final Path preimages;
    private final Path aside;

    Displacement(Workspace ws, long journalId, Path destination) {
        this.ws = ws;
        this.destination = destination;
        this.preimages = Config.stateDirectory(ws.root()).resolve("preimages");
        this.aside = preimages.resolve(journalId + ".displaced");
    }

    /**
     * Settles every replacement a crash or an I/O error interrupted, so that
     * no path is missing only because its content was displaced. Anything that
     * reads an absent path as a deletion calls this first. The journal rows
     * stay unfinished for {@link Applier#resume()}. {@code names} says where
     * each path is on disk. Returns notes for the user.
     */
    static List<String> recover(Workspace ws, LocalNames names) throws IOException {
        List<String> notes = new ArrayList<>();
        for (ApplyJournal.Entry entry : ws.state().reader().unfinishedApplies()) {
            if (entry.state() != ApplyJournal.State.REPLACING) continue;
            Displacement displaced = new Displacement(
                    ws,
                    entry.id(),
                    ws.root()
                            .toAbsolutePath()
                            .normalize()
                            .resolve(names.local(entry.path().value())));
            if (!exists(displaced.aside)) continue;
            names.resolve(entry.path().value());
            displaced
                    .settle(entry.expectedPredecessorDigest())
                    .ifPresent(kept -> notes.add(keptNote(entry.path().value(), kept)));
        }
        return notes;
    }

    static String keptNote(String path, Path kept) {
        return path
                + ": a local edit was displaced while other content took its name; it is not published, and is kept at "
                + kept;
    }

    /** Moves the destination aside. False when nothing was there. */
    boolean take() throws IOException {
        Files.createDirectories(preimages);
        if (exists(aside)) {
            // Left by an earlier local database whose ids started over.
            retain(null);
        }
        try {
            Files.move(destination, aside, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (NoSuchFileException e) {
            return false;
        }
    }

    /** True when the displaced file has the metadata of {@code verified}; false when that is null. */
    boolean is(Identity verified) throws IOException {
        return verified != null && verified.equals(Identity.of(aside));
    }

    /** True when the displaced content is a regular file with exactly these bytes. */
    boolean holds(String digest) throws IOException {
        return digest != null
                && Files.isRegularFile(aside, LinkOption.NOFOLLOW_LINKS)
                && Scanner.fingerprint(aside).equals(digest);
    }

    /** Finishes a removal: an empty directory goes, the expected file becomes a preimage. False for anything else. */
    boolean release(String expected) throws IOException {
        if (Files.isDirectory(aside, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.delete(aside);
                return true;
            } catch (DirectoryNotEmptyException e) {
                return false;
            }
        }
        if (!holds(expected)) return false;
        retain(expected);
        return true;
    }

    /**
     * Puts displaced content back at its path, or keeps it as a preimage when
     * the path is occupied. Does nothing when nothing is displaced. Returns
     * where the content was kept, if it is not the {@code expected} one and did
     * not go back.
     */
    Optional<Path> settle(String expected) throws IOException {
        if (!exists(aside)) return Optional.empty();
        if (Files.isRegularFile(aside, LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)
                && Files.isSameFile(aside, destination)) {
            // Interrupted between the two steps of moveNew: the content is back already.
            Files.delete(aside);
            return Optional.empty();
        }
        if (!exists(destination) && parentUsable()) {
            LocalPaths.check(ws.root(), destination);
            Files.createDirectories(destination.getParent());
            try {
                moveNew(aside, destination);
                return Optional.empty();
            } catch (FileAlreadyExistsException e) {
                // Something took the name just now; both are kept.
            }
        }
        return keep(expected);
    }

    /** Verifies displaced content whose path is taken and files it as a preimage. Returns where, if it is an edit. */
    Optional<Path> keep(String expected) throws IOException {
        boolean predecessor = holds(expected);
        Path kept = retain(predecessor ? expected : null);
        return predecessor ? Optional.empty() : Optional.of(kept);
    }

    /** {@link #settle} on the way out of a failure, which stays the one reported. A restart settles what this cannot. */
    void settleAfter(Exception failure, String expected) {
        try {
            settle(expected);
        } catch (IOException | RuntimeException e) {
            failure.addSuppressed(e);
        }
    }

    /**
     * Files the displaced content under its digest, or under a free variant of
     * that name when other bytes are there already. {@code digest} saves
     * hashing when the caller has just verified it.
     */
    Path retain(String digest) throws IOException {
        String name = digest;
        if (name == null) {
            name = Files.isRegularFile(aside, LinkOption.NOFOLLOW_LINKS) ? Scanner.fingerprint(aside) : "displaced";
        }
        Path kept = preimages.resolve(name);
        for (int i = 1; exists(kept) && !sameBytes(kept, name); i++) {
            kept = preimages.resolve(name + "." + i);
        }
        // The same bytes: keep the inode just displaced, an application may still hold it open.
        Files.move(aside, kept, StandardCopyOption.ATOMIC_MOVE);
        return kept;
    }

    private static boolean sameBytes(Path file, String digest) throws IOException {
        return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                && Scanner.fingerprint(file).equals(digest);
    }

    private boolean parentUsable() {
        for (Path p = destination.getParent(); p != null && !p.equals(ws.root()); p = p.getParent()) {
            if (exists(p)) return Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS);
        }
        return true;
    }

    private static boolean exists(Path path) {
        return Files.exists(path, LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * Moves {@code source} to a name nothing uses, or throws
     * {@link FileAlreadyExistsException} and leaves both files alone. Linking refuses
     * an existing name atomically. Without hard links (FAT, exFAT, some network
     * mounts) and for directories a plain rename takes over: Windows refuses an
     * existing name there too, POSIX leaves a short gap between the existence
     * check and the rename.
     */
    static void moveNew(Path source, Path target) throws IOException {
        if (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createLink(target, source);
                Files.delete(source);
                return;
            } catch (FileAlreadyExistsException e) {
                throw e;
            } catch (UnsupportedOperationException | FileSystemException e) {
                if (e instanceof FileSystemException failure
                        && Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                        && Files.isSameFile(source, target)) {
                    throw failure; // linked, but the old name would not go
                }
            }
        }
        Files.move(source, target);
    }
}
