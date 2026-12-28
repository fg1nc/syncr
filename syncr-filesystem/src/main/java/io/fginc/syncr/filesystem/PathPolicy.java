package io.fginc.syncr.filesystem;

import io.fginc.syncr.model.RepositoryPath;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * NS-01, NS-05, NS-06 and NS-11: turns a local relative path into its
 * canonical repository form (UTF-8, NFC, {@code /} separators) or names the
 * rule it breaks. Names a platform cannot represent are rejected on every
 * platform so a repository stays portable, never renamed silently.
 */
public final class PathPolicy {

    public static final int MAX_PATH_BYTES = 4096;
    public static final int MAX_SEGMENT_BYTES = 255;

    private static final Set<String> WINDOWS_RESERVED = Set.of(
            "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9", "LPT1",
            "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");
    private static final String WINDOWS_FORBIDDEN = "<>:\"|?*";

    /** Why a name cannot be a repository path. */
    public enum Problem {
        EMPTY,
        TRAVERSAL,
        INVALID_CHARACTER,
        RESERVED_NAME,
        TRAILING_DOT_OR_SPACE,
        SEGMENT_TOO_LONG,
        PATH_TOO_LONG,
        CANONICAL_COLLISION
    }

    /** A canonical path and the spelling it had locally, kept as metadata when they differ (NS-11). */
    public record Canonical(RepositoryPath path, String displaySpelling) {
        public boolean spellingDiffers() {
            return !path.value().equals(displaySpelling);
        }
    }

    /** Either a canonical path or the problem that prevents one. */
    public record Result(Optional<Canonical> canonical, Optional<Problem> problem) {
        static Result ok(Canonical c) {
            return new Result(Optional.of(c), Optional.empty());
        }

        static Result fail(Problem p) {
            return new Result(Optional.empty(), Optional.of(p));
        }

        public boolean isValid() {
            return canonical.isPresent();
        }
    }

    private PathPolicy() {}

    /** Canonicalizes one relative path given with {@code /} separators. */
    public static Result canonicalize(String relative) {
        if (relative == null || relative.isEmpty()) {
            return Result.fail(Problem.EMPTY);
        }
        String nfc = Normalizer.normalize(relative, Normalizer.Form.NFC);
        if (nfc.getBytes(StandardCharsets.UTF_8).length > MAX_PATH_BYTES) {
            return Result.fail(Problem.PATH_TOO_LONG);
        }
        List<String> segments = new ArrayList<>();
        for (String segment : nfc.split("/", -1)) {
            if (segment.isEmpty()) {
                return Result.fail(segments.isEmpty() && nfc.startsWith("/") ? Problem.TRAVERSAL : Problem.EMPTY);
            }
            if (segment.equals(".") || segment.equals("..")) {
                return Result.fail(Problem.TRAVERSAL);
            }
            Optional<Problem> problem = checkSegment(segment);
            if (problem.isPresent()) {
                return Result.fail(problem.get());
            }
            segments.add(segment);
        }
        return Result.ok(new Canonical(new RepositoryPath(String.join("/", segments)), relative));
    }

    private static Optional<Problem> checkSegment(String segment) {
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '\\' || WINDOWS_FORBIDDEN.indexOf(c) >= 0) {
                return Optional.of(Problem.INVALID_CHARACTER);
            }
            if (Character.isSurrogate(c)
                    && (i + 1 >= segment.length() || !Character.isSurrogatePair(c, segment.charAt(i + 1)))) {
                return Optional.of(Problem.INVALID_CHARACTER);
            }
            if (Character.isHighSurrogate(c)) {
                i++;
            }
        }
        if (segment.endsWith(".") || segment.endsWith(" ")) {
            return Optional.of(Problem.TRAILING_DOT_OR_SPACE);
        }
        if (segment.getBytes(StandardCharsets.UTF_8).length > MAX_SEGMENT_BYTES) {
            return Optional.of(Problem.SEGMENT_TOO_LONG);
        }
        int dot = segment.indexOf('.');
        String stem = (dot < 0 ? segment : segment.substring(0, dot)).toUpperCase(Locale.ROOT);
        if (WINDOWS_RESERVED.contains(stem)) {
            return Optional.of(Problem.RESERVED_NAME);
        }
        return Optional.empty();
    }

    /**
     * NS-02: canonicalizes a set of sibling names and reports every group that
     * collapses to one canonical form. Members of a collision group are all
     * excluded; the caller quarantines and reports them.
     */
    public static Map<String, Result> canonicalizeAll(List<String> relatives) {
        Map<String, Result> results = new LinkedHashMap<>();
        Map<String, List<String>> byCanonical = new LinkedHashMap<>();
        for (String r : relatives) {
            Result result = canonicalize(r);
            results.put(r, result);
            result.canonical()
                    .ifPresent(c -> byCanonical
                            .computeIfAbsent(c.path().value(), k -> new ArrayList<>())
                            .add(r));
        }
        byCanonical.forEach((canonical, members) -> {
            if (members.size() > 1) {
                members.forEach(m -> results.put(m, Result.fail(Problem.CANONICAL_COLLISION)));
            }
        });
        return results;
    }
}
