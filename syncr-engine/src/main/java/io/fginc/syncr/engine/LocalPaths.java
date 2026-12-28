package io.fginc.syncr.engine;

import io.fginc.syncr.filesystem.PathPolicy;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;

/** Validates repository paths at the local I/O boundary, including existing symlink ancestors. */
final class LocalPaths {
    private LocalPaths() {}

    static void validate(String relative) {
        PathPolicy.Result result = PathPolicy.canonicalize(relative);
        if (!result.isValid()
                || !result.canonical().orElseThrow().path().value().equals(relative)) {
            throw new EngineException("unsafe or noncanonical repository path: " + relative);
        }
        String first = relative.split("/", 2)[0].toLowerCase(Locale.ROOT);
        if (first.startsWith(".syncr")) {
            throw new EngineException("repository path targets reserved local state: " + relative);
        }
    }

    static Path resolve(Path root, String relative) {
        validate(relative);
        Path base = root.toAbsolutePath().normalize();
        Path target = base.resolve(relative).normalize();
        if (!target.startsWith(base) || target.equals(base)) {
            throw new EngineException("repository path escapes its root: " + relative);
        }
        check(base, target);
        return target;
    }

    /** Repeat immediately before I/O after downloads or other callbacks that may change the tree. */
    static void check(Path root, Path target) {
        Path base = root.toAbsolutePath().normalize();
        Path file = target.toAbsolutePath().normalize();
        if (!file.startsWith(base)) {
            throw new EngineException("local path escapes its root: " + target);
        }
        Path current = base;
        refuseLink(current);
        for (Path part : base.relativize(file)) {
            current = current.resolve(part);
            refuseLink(current);
        }
    }

    private static void refuseLink(Path path) {
        if (Files.isSymbolicLink(path)
                || (Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))) {
            throw new EngineException("refusing symbolic link or special file in local path: " + path);
        }
    }
}
