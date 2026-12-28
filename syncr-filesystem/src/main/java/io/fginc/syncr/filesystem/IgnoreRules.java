package io.fginc.syncr.filesystem;

import io.fginc.syncr.model.RepositoryPath;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * NS-12 and the ignore-rule syntax documented in LOCAL-STATE.md: a
 * {@code .syncrignore} file at the root in the gitignore dialect. Excluded
 * paths are never inventoried, so a path missing from an inventory is a
 * deletion only when {@link #excludes} says it is not covered here.
 *
 * <ul>
 *   <li>one pattern per line; blank lines and lines starting with {@code #} are ignored</li>
 *   <li>{@code *} matches within a segment, {@code **} across segments, {@code ?} one character,
 *       {@code [abc]} a class</li>
 *   <li>a pattern without {@code /} matches a name at any depth; a leading {@code /} anchors it to the root;
 *       a {@code /} elsewhere makes it relative to the root</li>
 *   <li>a trailing {@code /} matches directories only</li>
 *   <li>{@code !pattern} re-includes; the last matching rule wins</li>
 *   <li>the state directory {@code .syncr} and generated artifacts are always excluded</li>
 * </ul>
 */
public final class IgnoreRules {

    public static final String FILE_NAME = ".syncrignore";
    public static final String STATE_DIRECTORY = ".syncr";

    private record Rule(Pattern pattern, boolean directoriesOnly, String source) {}

    private final List<Rule> rules;
    /** Canonical paths left out whatever the rules say. */
    private final Set<String> reserved;

    private IgnoreRules(List<Rule> rules) {
        this(rules, Set.of());
    }

    private IgnoreRules(List<Rule> rules, Set<String> reserved) {
        this.rules = List.copyOf(rules);
        this.reserved = Set.copyOf(reserved);
    }

    /** The same rules, which also leave out {@code directory} and all below it; no pattern re-includes it. */
    public IgnoreRules leavingOut(RepositoryPath directory) {
        Set<String> more = new HashSet<>(reserved);
        more.add(directory.value());
        return new IgnoreRules(rules, more);
    }

    public static IgnoreRules none() {
        return new IgnoreRules(List.of());
    }

    /**
     * @throws IllegalArgumentException naming the line, when a pattern cannot be read. A file
     *     edited by hand or through the web interface is worth refusing with the line at fault:
     *     the alternative is a regex error from deep inside a scan, hours later.
     */
    public static IgnoreRules parse(String text) {
        List<Rule> rules = new ArrayList<>();
        String[] lines = text.split("\n");
        for (int number = 1; number <= lines.length; number++) {
            String raw = lines[number - 1];
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            boolean negated = line.startsWith("!");
            if (negated) {
                line = line.substring(1);
            }
            boolean directoriesOnly = line.endsWith("/");
            if (directoriesOnly) {
                line = line.substring(0, line.length() - 1);
            }
            boolean anchored = line.startsWith("/") || line.contains("/");
            if (line.startsWith("/")) {
                line = line.substring(1);
            }
            String regex = (anchored ? "^" : "^(?:.*/)?") + toRegex(line) + "(?:/.*)?$";
            try {
                rules.add(new Rule(Pattern.compile(regex), directoriesOnly, raw.strip()));
            } catch (java.util.regex.PatternSyntaxException malformed) {
                throw new IllegalArgumentException(
                        "line " + number + " is not a pattern syncr can read: " + raw.strip(), malformed);
            }
        }
        return new IgnoreRules(rules);
    }

    /** Reads {@code root/.syncrignore} if present. */
    public static IgnoreRules load(Path root) throws IOException {
        Path file = root.resolve(FILE_NAME);
        return Files.isRegularFile(file) ? parse(Files.readString(file, StandardCharsets.UTF_8)) : none();
    }

    /**
     * Replaces {@code root/.syncrignore} with {@code text}, or removes it when the text is
     * empty: "delete the file to sync everything" is what the defaults promise, so an emptied
     * box has to mean the same thing. A file of nothing but comments is kept — commenting every
     * rule out is a decision, and it is not the same one.
     *
     * <p>The text is parsed before anything is written, so a folder is never left with rules its
     * own scanner cannot read. The replacement is atomic through a temporary file beside it,
     * named so that the scanner ignores it whatever happens: every top-level {@code .syncr*}
     * entry is syncr's.
     *
     * @throws IllegalArgumentException naming the line, when a pattern cannot be read
     */
    public static void save(Path root, String text) throws IOException {
        parse(text);
        Path file = root.resolve(FILE_NAME);
        if (text.isBlank()) {
            Files.deleteIfExists(file);
            return;
        }
        String content = text.endsWith("\n") ? text : text + "\n";
        Path temporary = root.resolve(FILE_NAME + ".writing");
        Files.writeString(temporary, content, StandardCharsets.UTF_8);
        try {
            Files.move(
                    temporary,
                    file,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException notAtomic) {
            Files.move(temporary, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Whether a scan leaves {@code path} out, by a rule on the path itself or on a directory above
     * it: an excluded directory is not entered, so a negated rule below it re-includes nothing.
     * Answers for a path that is not on disk too; {@code directory} is then the kind it was
     * tracked as.
     */
    public boolean excludes(String path, boolean directory) {
        return !exclusion(path, directory).isEmpty();
    }

    /** Whether a rule matches this canonical path itself; {@link #excludes} also asks for the directories above it. */
    public boolean ignores(String path, boolean directory) {
        return !matchingExclusion(path, directory).isEmpty();
    }

    /** Winning pattern for a path, including the first ancestor the scanner skips. */
    public String exclusion(String path, boolean directory) {
        for (int slash = path.indexOf('/'); slash >= 0; slash = path.indexOf('/', slash + 1)) {
            String rule = matchingExclusion(path.substring(0, slash), true);
            if (!rule.isEmpty()) return rule;
        }
        return matchingExclusion(path, directory);
    }

    private String matchingExclusion(String path, boolean directory) {
        String pattern = winningPattern(path, directory);
        return pattern.startsWith("!") ? "" : pattern;
    }

    /** Winning pattern for this entry only, including a re-inclusion. */
    String winningPattern(String path, boolean directory) {
        // The state directory, a copy of it moved aside by a rebuild (.syncr.broken-<time>) and the ignore file:
        // every top-level entry whose name starts with ".syncr" belongs to syncr, never to the user's tree.
        String first = path.contains("/") ? path.substring(0, path.indexOf('/')) : path;
        if (first.startsWith(STATE_DIRECTORY)) {
            return "reserved local state";
        }
        for (String left : reserved) {
            if (path.equals(left) || path.startsWith(left + "/")) {
                return "reserved repository";
            }
        }
        String ignored = "";
        for (Rule rule : rules) {
            if (rule.directoriesOnly()
                    && !directory
                    && !rule.pattern().matcher(parentOf(path)).matches()) {
                continue;
            }
            if (rule.pattern().matcher(path).matches()) {
                ignored = rule.source();
            }
        }
        return ignored;
    }

    private static String parentOf(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }

    static String toRegex(String glob) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            switch (c) {
                case '*' -> {
                    if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                        i++;
                        if (i + 1 < glob.length() && glob.charAt(i + 1) == '/') {
                            i++;
                            sb.append("(?:.*/)?");
                        } else {
                            sb.append(".*");
                        }
                    } else {
                        sb.append("[^/]*");
                    }
                }
                case '?' -> sb.append("[^/]");
                case '[' -> {
                    int end = glob.indexOf(']', i);
                    if (end < 0) {
                        sb.append("\\[");
                    } else {
                        sb.append('[').append(glob, i + 1, end).append(']');
                        i = end;
                    }
                }
                default -> sb.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return sb.toString();
    }
}
