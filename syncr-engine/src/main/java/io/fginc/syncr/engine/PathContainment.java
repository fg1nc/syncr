package io.fginc.syncr.engine;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Where one location physically lies relative to another. Spelling does not matter: symbolic links
 * are followed (including those above a path that does not exist yet, and links whose target is
 * missing), and names compare the way the volume holding them compares them.
 *
 * <p>Neither location has to exist and nothing is created to find out. A {@code ..} after a link
 * leaves the link's target, as it does for the operating system; a caller that normalizes a path
 * before opening it has to ask about the normalized path.
 */
public final class PathContainment {

    /** What the location is to the root. */
    public enum Relation {
        /** Neither contains the other. */
        OUTSIDE,
        /** The location is somewhere beneath the root. */
        INSIDE,
        /** Both are the same place. */
        EQUAL,
        /** The root is somewhere beneath the location. */
        ENCLOSING;

        /** True when what is written at the location is part of the root's tree. */
        public boolean within() {
            return this == INSIDE || this == EQUAL;
        }
    }

    private static final int MAX_LINKS = 40;
    private static final int MAX_PROBED_NAMES = 64;

    /** The part of a location that exists, as a real path, and the names below it that do not. */
    private record Place(Path existing, List<String> missing) {}

    private PathContainment() {}

    /**
     * @throws IOException when a location cannot be resolved, for example because a directory on the
     *     way cannot be searched; a caller protecting something treats that as a refusal
     */
    public static Relation relation(Path location, Path root) throws IOException {
        Place place = place(location);
        Place base = place(root);
        boolean below = within(place, base);
        boolean above = within(base, place);
        if (below && above) return Relation.EQUAL;
        return below ? Relation.INSIDE : above ? Relation.ENCLOSING : Relation.OUTSIDE;
    }

    /** The location with every link on the way resolved; the names that do not exist yet are kept as given. */
    public static Path physical(Path location) throws IOException {
        Place place = place(location);
        Path path = place.existing();
        for (String name : place.missing()) path = path.resolve(name);
        return path;
    }

    /**
     * The way down from the root to a location strictly beneath it, with the names the volume holds;
     * empty when the location is anywhere else. The root has to exist.
     */
    public static Optional<Path> beneath(Path location, Path root) throws IOException {
        Path physical = physical(location);
        for (Path p = physical.getParent(); p != null; p = p.getParent()) {
            if (Files.exists(p) && Files.isSameFile(p, root)) return Optional.of(p.relativize(physical));
        }
        return Optional.empty();
    }

    private static Place place(Path location) throws IOException {
        Path current = location.toAbsolutePath();
        List<String> missing = new ArrayList<>();
        int links = 0;
        while (true) {
            try {
                Path real = current.toRealPath();
                if (missing.contains("..") || missing.contains(".")) {
                    // Nothing below the real part exists, so no link can change what these mean.
                    for (String name : missing) real = real.resolve(name);
                    return place(real.normalize());
                }
                return new Place(real, List.copyOf(missing));
            } catch (NoSuchFileException absent) {
                if (Files.isSymbolicLink(current)) {
                    if (++links > MAX_LINKS) throw new IOException("too many symbolic links in " + location, absent);
                    current = current.resolveSibling(Files.readSymbolicLink(current));
                    continue;
                }
                Path name = current.getFileName();
                Path parent = current.getParent();
                if (name == null || parent == null) throw absent;
                missing.addFirst(name.toString());
                current = parent;
            }
        }
    }

    private static boolean within(Place inner, Place outer) throws IOException {
        if (outer.missing().isEmpty()) {
            // By identity rather than by name: case, normalization and mounts that show one
            // directory at two paths are the file system's to answer.
            for (Path p = inner.existing(); p != null; p = p.getParent()) {
                if (Files.isSameFile(p, outer.existing())) return true;
            }
            return false;
        }
        int depth = outer.missing().size();
        if (inner.missing().size() < depth || !Files.isSameFile(inner.existing(), outer.existing())) return false;
        List<String> names = inner.missing().subList(0, depth);
        if (names.equals(outer.missing())) return true;
        boolean ignoreCase = ignoresCase(outer.existing());
        for (int i = 0; i < depth; i++) {
            if (!comparable(names.get(i), ignoreCase)
                    .equals(comparable(outer.missing().get(i), ignoreCase))) return false;
        }
        return true;
    }

    private static String comparable(String name, boolean ignoreCase) {
        String composed = Normalizer.normalize(name, Normalizer.Form.NFC);
        return ignoreCase ? composed.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT) : composed;
    }

    /**
     * Whether names in this directory differ by case alone, found by asking for an existing name in
     * the other case. A directory that offers nothing to ask about counts as ignoring case, which
     * at worst calls two unborn siblings the same place.
     */
    private static boolean ignoresCase(Path directory) {
        try (DirectoryStream<Path> children = Files.newDirectoryStream(directory)) {
            int probed = 0;
            for (Path child : children) {
                if (++probed > MAX_PROBED_NAMES) break;
                Boolean answer = sameInOtherCase(child);
                if (answer != null) return answer;
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException unreadable) {
            // The directory's own name, below, answers for most volumes.
        }
        try {
            for (Path p = directory; p.getParent() != null; p = p.getParent()) {
                if (!Files.getFileStore(p).equals(Files.getFileStore(p.getParent()))) break;
                Boolean answer = sameInOtherCase(p);
                if (answer != null) return answer;
            }
        } catch (IOException unknown) {
            // Falls through to the careful answer.
        }
        return true;
    }

    /** Null when the name has no case, or the file went away. */
    private static Boolean sameInOtherCase(Path path) throws IOException {
        String name = path.getFileName().toString();
        String other = name.toUpperCase(Locale.ROOT);
        if (other.equals(name)) other = name.toLowerCase(Locale.ROOT);
        if (other.equals(name) || other.length() != name.length()) return null;
        if (Files.isSymbolicLink(path) || !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        Path flipped = path.resolveSibling(other);
        return Files.exists(flipped, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(path, flipped);
    }
}
