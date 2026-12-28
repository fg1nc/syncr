package io.fginc.syncr.filesystem;

import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Deterministic recursive inventory of a root. Directories are visited in
 * sorted order, symlinks are reported and not followed, names go through
 * {@link PathPolicy}, ignore rules apply before anything is read, and a
 * subtree that fails to open or to enumerate is marked inaccessible rather
 * than absent. A root that fails, disappears or is replaced during the walk
 * yields {@code rootAccessible=false} and no entries.
 *
 * <p>Hashing follows a policy: {@link HashPolicy#CHANGED} hashes a file when
 * its metadata differs from the previous inventory, {@link HashPolicy#ALL}
 * hashes everything and catches same-size, same-mtime edits.
 */
public final class Scanner {

    // A 128-bit version id has 25 full base32 digits and three bits in the last one.
    // Collision names instead require the repository path and are resolved by LocalNames.
    private static final Pattern CONFLICT_COPY = Pattern.compile("[^/]+\\.syncr-conflict-[a-z2-7]{25}[aeimquy4]");

    public enum HashPolicy {
        METADATA_ONLY,
        CHANGED,
        ALL
    }

    /** The previous inventory's view of a path, so unchanged files are not rehashed. */
    public record Previous(String metadataKey, String fingerprint) {}

    /** Test seam: drives the visitor over the tree. */
    interface Walk {
        void over(Path root, FileVisitor<Path> visitor) throws IOException;
    }

    private final Path root;
    private final IgnoreRules ignore;
    private final HashPolicy hashPolicy;
    private final Function<RepositoryPath, Optional<Previous>> previous;
    private final Walk walk;

    public Scanner(
            Path root,
            IgnoreRules ignore,
            HashPolicy hashPolicy,
            Function<RepositoryPath, Optional<Previous>> previous) {
        this(
                root,
                ignore,
                hashPolicy,
                previous,
                (start, visitor) -> Files.walkFileTree(start, Set.of(), Integer.MAX_VALUE, visitor));
    }

    Scanner(
            Path root,
            IgnoreRules ignore,
            HashPolicy hashPolicy,
            Function<RepositoryPath, Optional<Previous>> previous,
            Walk walk) {
        this.root = root.toAbsolutePath().normalize();
        this.ignore = ignore;
        this.hashPolicy = hashPolicy;
        this.previous = previous;
        this.walk = walk;
    }

    public static Scanner fresh(Path root, IgnoreRules ignore) {
        return new Scanner(root, ignore, HashPolicy.ALL, p -> Optional.empty());
    }

    /**
     * Counts and sizes without opening content streams. No fingerprints are available.
     */
    public static Scanner metadataOnly(Path root, IgnoreRules ignore) {
        return new Scanner(root, ignore, HashPolicy.METADATA_ONLY, p -> Optional.empty());
    }

    public ScanResult scan() {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return ScanResult.blocked(root.toString(), "root is not a readable directory");
        }
        List<ScanResult.Entry> entries = new ArrayList<>();
        List<ScanResult.Problem> problems = new ArrayList<>();
        Set<RepositoryPath> inaccessible = new TreeSet<>();
        Set<RepositoryPath> obstructed = new TreeSet<>();
        Set<RepositoryPath> excluded = new TreeSet<>();
        boolean[] unattributed = new boolean[1];
        int[] counters = new int[2];
        try {
            Object identity = rootIdentity();
            walk.over(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(root)) {
                        return FileVisitResult.CONTINUE;
                    }
                    Optional<PathPolicy.Canonical> canonical = canonical(dir, problems);
                    if (canonical.isEmpty()) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    String path = canonical.get().path().value();
                    if (ignore.ignores(path, true)) {
                        excluded.add(canonical.get().path());
                        counters[1]++;
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (!Files.isReadable(dir) || !Files.isExecutable(dir)) {
                        inaccessible.add(canonical.get().path());
                        problems.add(new ScanResult.Problem(
                                relative(dir), ScanResult.Problem.Reason.INACCESSIBLE, "cannot enter directory"));
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    boolean artifact =
                            CONFLICT_COPY.matcher(dir.getFileName().toString()).matches();
                    entries.add(new ScanResult.Entry(
                            canonical.get().path(),
                            canonical.get().displaySpelling(),
                            Kind.DIRECTORY,
                            0,
                            attrs.lastModifiedTime().toMillis(),
                            false,
                            Optional.empty(),
                            artifact));
                    if (artifact) {
                        obstructed.add(canonical.get().path());
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isSymbolicLink()) {
                        problems.add(new ScanResult.Problem(
                                relative(file), ScanResult.Problem.Reason.SYMLINK, "not followed"));
                        obstruct(file);
                        return FileVisitResult.CONTINUE;
                    }
                    if (!attrs.isRegularFile()) {
                        problems.add(new ScanResult.Problem(
                                relative(file), ScanResult.Problem.Reason.SPECIAL_FILE, "not a regular file"));
                        obstruct(file);
                        return FileVisitResult.CONTINUE;
                    }
                    Optional<PathPolicy.Canonical> canonical = canonical(file, problems);
                    if (canonical.isEmpty()) {
                        return FileVisitResult.CONTINUE;
                    }
                    RepositoryPath path = canonical.get().path();
                    if (path.value().equals(IgnoreRules.FILE_NAME)) {
                        return FileVisitResult.CONTINUE; // syncr's own file, neither inventoried nor counted
                    }
                    if (ignore.ignores(path.value(), false)) {
                        excluded.add(path);
                        counters[1]++;
                        return FileVisitResult.CONTINUE;
                    }
                    boolean executable = Files.isExecutable(file) && !isWindows();
                    long size = attrs.size();
                    long mtime = attrs.lastModifiedTime().toMillis();
                    String metadataKey = Kind.FILE + ":" + size + ":" + mtime + ":" + executable;
                    Optional<Previous> known = previous.apply(path);
                    Optional<String> fingerprint;
                    if (hashPolicy == HashPolicy.METADATA_ONLY) {
                        fingerprint = Optional.empty();
                    } else if (hashPolicy == HashPolicy.CHANGED
                            && known.isPresent()
                            && known.get().metadataKey().equals(metadataKey)) {
                        fingerprint = Optional.of(known.get().fingerprint());
                    } else {
                        try {
                            fingerprint = Optional.of(hash(file));
                            counters[0]++;
                        } catch (IOException e) {
                            problems.add(new ScanResult.Problem(
                                    relative(file),
                                    ScanResult.Problem.Reason.INACCESSIBLE,
                                    "cannot read: " + e.getMessage()));
                            inaccessible.add(path);
                            return FileVisitResult.CONTINUE;
                        }
                    }
                    String name = file.getFileName().toString();
                    boolean artifact = CONFLICT_COPY.matcher(name).matches();
                    entries.add(new ScanResult.Entry(
                            path,
                            canonical.get().displaySpelling(),
                            Kind.FILE,
                            size,
                            mtime,
                            executable,
                            fingerprint,
                            artifact));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) throws IOException {
                    return failed(file, e);
                }

                /** An enumeration that stopped early: the children not listed are unknown, not gone. */
                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException e) throws IOException {
                    return e == null ? FileVisitResult.CONTINUE : failed(dir, e);
                }

                private FileVisitResult failed(Path file, IOException e) throws IOException {
                    if (file.equals(root)) {
                        throw e;
                    }
                    String rel = relative(file);
                    problems.add(new ScanResult.Problem(
                            rel,
                            ScanResult.Problem.Reason.INACCESSIBLE,
                            e.getClass().getSimpleName()));
                    PathPolicy.canonicalize(rel)
                            .canonical()
                            .ifPresentOrElse(c -> inaccessible.add(c.path()), () -> unattributed[0] = true);
                    return FileVisitResult.CONTINUE;
                }

                private void obstruct(Path file) {
                    PathPolicy.canonicalize(relative(file)).canonical().ifPresent(c -> obstructed.add(c.path()));
                }
            });
            // A directory removed or unmounted while it is being listed ends early without an error.
            if (!Objects.equals(identity, rootIdentity())) {
                return ScanResult.blocked(root.toString(), "root was replaced during the scan");
            }
        } catch (IOException e) {
            return ScanResult.blocked(root.toString(), e.toString());
        }
        // Collisions are judged per directory over the names actually present (NS-02).
        detectCollisions(entries, problems, obstructed);
        entries.sort(java.util.Comparator.comparing(e -> e.path().value()));
        return new ScanResult(
                true,
                unattributed[0],
                inaccessible,
                obstructed,
                ignore,
                excluded,
                entries,
                problems,
                counters[0],
                counters[1]);
    }

    /** What tells the root from another directory at the same path; null where the platform has no file key. */
    private Object rootIdentity() throws IOException {
        BasicFileAttributes attributes =
                Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory()) {
            throw new NotDirectoryException(root.toString());
        }
        return attributes.fileKey();
    }

    private Optional<PathPolicy.Canonical> canonical(Path p, List<ScanResult.Problem> problems) {
        String rel = relative(p);
        PathPolicy.Result result = PathPolicy.canonicalize(rel);
        if (result.problem().isPresent()) {
            problems.add(new ScanResult.Problem(
                    rel,
                    ScanResult.Problem.Reason.UNSUPPORTED_NAME,
                    result.problem().get().name()));
        }
        return result.canonical();
    }

    private String relative(Path p) {
        Path rel = root.relativize(p.toAbsolutePath().normalize());
        StringBuilder sb = new StringBuilder();
        for (Path segment : rel) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(segment);
        }
        return sb.toString();
    }

    private static void detectCollisions(
            List<ScanResult.Entry> entries, List<ScanResult.Problem> problems, Set<RepositoryPath> obstructed) {
        Map<String, List<ScanResult.Entry>> byCanonical = new java.util.HashMap<>();
        for (ScanResult.Entry e : entries) {
            byCanonical
                    .computeIfAbsent(e.path().value(), k -> new ArrayList<>())
                    .add(e);
        }
        List<ScanResult.Entry> colliding = new ArrayList<>();
        byCanonical.values().stream().filter(group -> group.size() > 1).forEach(group -> {
            group.forEach(e -> problems.add(new ScanResult.Problem(
                    e.displaySpelling(), ScanResult.Problem.Reason.CANONICAL_COLLISION, "collapses to " + e.path())));
            colliding.addAll(group);
            obstructed.add(group.getFirst().path());
        });
        entries.removeAll(colliding);
    }

    /** The content fingerprint the scanner would record for a file: lowercase SHA-256 hex. */
    public static String fingerprint(Path file) throws IOException {
        return hash(file);
    }

    static String hash(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1 << 16];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "")
                .toLowerCase(java.util.Locale.ROOT)
                .contains("win");
    }
}
