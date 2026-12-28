package io.fginc.syncr.filesystem;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/**
 * What a set of rules would do to a folder, without applying them to anything. Editing ignore
 * rules blind is guesswork: a rule either drops more than its author meant or nothing at all, and
 * both look the same until the next sync.
 *
 * <p>A scan answers a different question — it inventories what is already included and counts the
 * rest — so this walks separately and names what the rules leave out. An ignored directory is not
 * descended into, here as in the scanner, which is what keeps a preview of a dependency tree
 * cheap.
 */
public final class IgnorePreview {

    /** How many excluded paths are named before the list is cut; the count stays exact. */
    public static final int NAMED = 50;

    /**
     * @param files files that would be inventoried
     * @param bytes their total size
     * @param excluded how many paths the rules leave out, each standing for everything below it
     * @param named the first of those paths, in walk order
     * @param truncated whether more paths were excluded than {@link #NAMED}
     */
    public record Preview(long files, long bytes, int excluded, List<String> named, boolean truncated) {
        public Preview {
            named = List.copyOf(named);
        }
    }

    private IgnorePreview() {}

    public static Preview of(Path root, IgnoreRules rules) throws IOException {
        return compare(root, rules, rules).preview();
    }

    /** A directory represents its subtree. Only names are capped, never counts. */
    public record Delta(int count, List<String> examples) {
        public Delta {
            examples = List.copyOf(examples);
        }
    }

    public record Comparison(Preview preview, Delta added, Delta removed, int unreadable) {}

    /** Compare local path membership against the current rules during the same metadata walk. */
    public static Comparison compare(Path root, IgnoreRules before, IgnoreRules rules) throws IOException {
        List<String> added = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        int[] counts = new int[3];
        Path base = root.toAbsolutePath().normalize();
        long[] counters = new long[3]; // files, bytes, excluded
        List<String> named = new ArrayList<>();
        try {
            Files.walkFileTree(base, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                    if (directory.equals(base)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (syncrs(relative(base, directory))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    change(relative(base, directory), true);
                    if (rules.ignores(relative(base, directory), true)) {
                        exclude(relative(base, directory) + "/");
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    String path = relative(base, file);
                    if (syncrs(path)) {
                        return FileVisitResult.CONTINUE;
                    }
                    change(path, false);
                    if (rules.ignores(path, false)) {
                        exclude(path);
                        return FileVisitResult.CONTINUE;
                    }
                    if (attributes.isRegularFile()) {
                        counters[0]++;
                        counters[1] += attributes.size();
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException unreadable) {
                    if (!syncrs(relative(base, file))) counts[2]++;
                    return FileVisitResult.CONTINUE;
                }

                /**
                 * syncr's own top-level entries — the state directory and the ignore file itself
                 * — are never anyone's rule, and counting them would report a folder with no
                 * rules at all as leaving something out.
                 */
                private boolean syncrs(String path) {
                    String first = path.contains("/") ? path.substring(0, path.indexOf('/')) : path;
                    return first.startsWith(IgnoreRules.STATE_DIRECTORY);
                }

                private void change(String path, boolean directory) {
                    if (before == rules) return;
                    // If the old walk stopped above here, the directory is already named.
                    int slash = path.lastIndexOf('/');
                    if (slash >= 0 && before.excludes(path.substring(0, slash), true)) return;
                    String old = before.exclusion(path, directory);
                    String next = rules.exclusion(path, directory);
                    if (old.isEmpty() == next.isEmpty()) return;
                    boolean include = next.isEmpty();
                    counts[include ? 0 : 1]++;
                    List<String> examples = include ? added : removed;
                    if (examples.size() < NAMED) {
                        String now = include ? rules.winningPattern(path, directory) : "";
                        examples.add(path + (directory ? "/" : "") + " · "
                                + (include ? "previously excluded by " + old : "excluded by " + next)
                                + (now.isEmpty() ? "" : " · included by " + now));
                    }
                }

                private void exclude(String path) {
                    counters[2]++;
                    if (named.size() < NAMED) {
                        named.add(path);
                    }
                }
            });
        } catch (UncheckedIOException unwrapped) {
            throw unwrapped.getCause();
        }
        return new Comparison(
                new Preview(counters[0], counters[1], (int) counters[2], named, counters[2] > NAMED),
                new Delta(counts[0], added),
                new Delta(counts[1], removed),
                counts[2]);
    }

    private static String relative(Path base, Path path) {
        return base.relativize(path).toString().replace(java.io.File.separatorChar, '/');
    }
}
