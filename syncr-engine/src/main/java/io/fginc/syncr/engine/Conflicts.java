package io.fginc.syncr.engine;

import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.PathHistory;
import io.fginc.syncr.model.Projection;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.state.h2.ConflictRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** {@code syncr conflicts list}: every path with more than one presented state, and where each state lives. */
public final class Conflicts {

    /** One concurrent state of a path. */
    public record Side(Version representative, int members, boolean presentedAtPath, Optional<String> artifactPath) {
        public String describe() {
            String kind = switch (representative.kind()) {
                case TOMBSTONE -> "deleted";
                case DIRECTORY -> "directory";
                case FILE -> representative.content().length() + " bytes";
            };
            String where = presentedAtPath
                    ? "at the path"
                    : artifactPath.map(a -> "copy at " + a).orElse("not materialized");
            return representative.id() + "  " + kind + " by "
                    + representative.dot().actor().value().substring(0, 6) + ", " + where
                    + (members > 1 ? " (" + members + " identical versions)" : "");
        }
    }

    public record Conflict(RepositoryPath path, List<Side> sides) {}

    private final Workspace ws;

    public Conflicts(Workspace ws) {
        this.ws = ws;
    }

    public List<Conflict> list() {
        var index = ws.state().reader().projection();
        List<Conflict> out = new ArrayList<>();
        for (Map.Entry<RepositoryPath, PathHistory> e : index.histories().entrySet()) {
            Projection projection = Projection.of(e.getValue().heads());
            if (projection.presented().size() < 2) {
                continue;
            }
            List<ConflictRepository.Row> rows = index.conflicts().getOrDefault(e.getKey(), List.of());
            List<Side> sides = new ArrayList<>();
            for (Projection.PresentedHead head : projection.presented()) {
                boolean normal =
                        projection.normalPath().map(n -> n.equals(head)).orElse(false);
                Optional<String> artifact = rows.stream()
                        .filter(r -> r.state() == ConflictRepository.State.OPEN
                                && head.members().stream().anyMatch(m -> m.id().equals(r.version())))
                        .map(ConflictRepository.Row::artifactPath)
                        .filter(a -> a != null)
                        .findFirst();
                sides.add(new Side(head.representative(), head.members().size(), normal, artifact));
            }
            out.add(new Conflict(e.getKey(), sides));
        }
        return out;
    }

    static boolean isContent(Version v) {
        return v.kind() != Kind.TOMBSTONE;
    }
}
