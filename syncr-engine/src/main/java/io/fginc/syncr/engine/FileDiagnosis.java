package io.fginc.syncr.engine;

import io.fginc.syncr.filesystem.PathPolicy;
import io.fginc.syncr.model.Projection;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Local evidence for one file. Directory permissions and destination reports can explain a
 * blockage, but a successful folder poll alone is never evidence that this file arrived.
 * Only the local display receives a matched rule. Never pass provider errors to the UI here.
 */
public record FileDiagnosis(Cause cause, String pattern, List<Route> routes) {
    public enum Cause {
        UNSUPPORTED_NAME,
        UNSAFE_PATH,
        EXCLUDED,
        INVALID_RULES,
        PERMISSION,
        CONFLICT,
        ABSENT,
        NO_LOCAL_BLOCKER
    }

    public enum Blocker {
        QUOTA,
        ACCESS,
        OFFLINE,
        NONE
    }

    public record Route(String destination, Destination.State state, Instant verified, Blocker blocker) {}

    public FileDiagnosis {
        routes = List.copyOf(routes);
    }

    static FileDiagnosis inspect(Workspace ws, String relative, List<Destination> destinations, String deliveryFailure)
            throws IOException {
        var routes = new ArrayList<Route>();
        for (Destination d : destinations) {
            Blocker reason = classify(d.detail());
            if (reason == Blocker.NONE && d.name().equals("backend")) reason = classify(deliveryFailure);
            if (reason == Blocker.NONE && d.state() == Destination.State.OFFLINE) reason = Blocker.OFFLINE;
            routes.add(new Route(d.name(), d.state(), d.lastVerified(), reason));
        }

        var parsed = PathPolicy.canonicalize(relative);
        if (!parsed.isValid()) return new FileDiagnosis(Cause.UNSUPPORTED_NAME, "", routes);
        var key = parsed.canonical().orElseThrow().path();
        Path file;
        try {
            file = LocalNames.load(ws).resolve(key.value());
        } catch (EngineException e) {
            return new FileDiagnosis(Cause.UNSAFE_PATH, "", routes);
        }
        try {
            String excluded =
                    ws.ignoreRules().exclusion(key.value(), Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS));
            if (!excluded.isEmpty()) return new FileDiagnosis(Cause.EXCLUDED, excluded, routes);
        } catch (IllegalArgumentException | IOException e) {
            return new FileDiagnosis(Cause.INVALID_RULES, "", routes);
        }
        var heads = ws.state().reader().history(key).heads();
        if (!heads.isEmpty() && !Projection.of(heads).isSettled()) return new FileDiagnosis(Cause.CONFLICT, "", routes);
        if (!accessible(file)) return new FileDiagnosis(Cause.PERMISSION, "", routes);
        return new FileDiagnosis(
                Files.notExists(file, LinkOption.NOFOLLOW_LINKS) ? Cause.ABSENT : Cause.NO_LOCAL_BLOCKER, "", routes);
    }

    private static boolean accessible(Path file) {
        if (!Files.notExists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isReadable(file)) return false;
        Path parent = file.getParent();
        while (parent != null && Files.notExists(parent, LinkOption.NOFOLLOW_LINKS)) parent = parent.getParent();
        return parent != null && Files.isDirectory(parent) && Files.isReadable(parent) && Files.isWritable(parent);
    }

    // Some providers supply only a diagnostic sentence. These are hints about the whole route.
    static Blocker classify(String diagnostic) {
        if (diagnostic == null) return Blocker.NONE;
        String text = diagnostic.toLowerCase(Locale.ROOT);
        if (text.contains("auth_required:")) return Blocker.ACCESS;
        if (text.contains("retryable_transport:")) return Blocker.OFFLINE;
        if (text.contains("quota")
                || text.contains("storage allocation exceeded")
                || text.contains("no space left")
                || text.contains("insufficient space")
                || text.contains("insufficient_space")
                || text.contains("disk full")
                || text.contains("insufficient storage")) return Blocker.QUOTA;
        if (text.contains("permission")
                || text.contains("access denied")
                || text.contains("accessdenied")
                || text.contains("unauthorized")
                || text.contains("forbidden")
                || text.contains("authentication failed")) return Blocker.ACCESS;
        return Blocker.NONE;
    }
}
