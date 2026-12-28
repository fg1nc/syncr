package io.fginc.syncr.cli;

import io.fginc.syncr.engine.Config;
import io.fginc.syncr.engine.EngineException;
import io.fginc.syncr.engine.Roots;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;

/** Resolve existing folders only. Creation and enrollment never walk up the tree. */
final class FolderContext {
    private FolderContext() {}

    static Optional<Path> enclosing(Path from) {
        for (Path dir = Roots.canonical(from); dir != null; dir = dir.getParent()) {
            // An incomplete or linked state directory is a boundary too. Never silently
            // apply a write intended for this folder to a different repository above it.
            if (!Files.notExists(Config.stateDirectory(dir), LinkOption.NOFOLLOW_LINKS)) {
                if (Config.exists(dir) && !Files.isSymbolicLink(Config.stateDirectory(dir))) return Optional.of(dir);
                throw new EngineException("cannot use Syncr state at " + dir + " (check .syncr/config.properties)");
            }
        }
        return Optional.empty();
    }

    static Path root(Path explicit) {
        if (explicit != null) return explicit.toAbsolutePath().normalize();
        return enclosing(Path.of("."))
                .orElseThrow(() -> new EngineException(
                        "outside a syncr folder. Use --folder <root>, syncr init or syncr connect"));
    }

    static String relative(Path root, Path from, String file) {
        Path path = Roots.canonical(from).resolve(file).normalize();
        if (!path.startsWith(root) || path.equals(root)) throw new EngineException("path outside " + root);
        return root.relativize(path).toString().replace(java.io.File.separatorChar, '/');
    }
}
