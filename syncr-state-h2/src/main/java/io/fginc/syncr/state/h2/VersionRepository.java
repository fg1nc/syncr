package io.fginc.syncr.state.h2;

import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.Attributes;
import io.fginc.syncr.model.Content;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.InconsistentHistoryException;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.PathHistory;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.model.VersionVector;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Persists {@link Version} records and rebuilds a {@link PathHistory} from
 * them. The repository stores facts; supersession is recomputed by the model
 * on load, so nothing here can disagree with it.
 */
public final class VersionRepository {

    private final Connection c;

    VersionRepository(Connection c) {
        this.c = c;
    }

    /** Stores a version; storing an identical record again is a no-op, a different record with the same id is refused. */
    public boolean save(Version v) throws SQLException {
        Optional<Version> existing = load(v.id());
        if (existing.isPresent()) {
            if (existing.get().equals(v)) {
                return false;
            }
            throw new InconsistentHistoryException("version id " + v.id() + " already stored with a different record");
        }
        try (PreparedStatement p = c.prepareStatement("INSERT INTO version (id, path, kind, actor_id, seq, "
                + "content_digest, content_length, attributes) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            p.setString(1, v.id().value());
            p.setString(2, v.path().value());
            p.setString(3, v.kind().name());
            p.setString(4, v.dot().actor().value());
            p.setLong(5, v.dot().sequence());
            if (v.content() == null) {
                p.setNull(6, java.sql.Types.VARCHAR);
                p.setNull(7, java.sql.Types.BIGINT);
            } else {
                p.setString(6, v.content().digest());
                p.setLong(7, v.content().length());
            }
            p.setString(8, encodeAttributes(v.attributes()));
            p.executeUpdate();
        }
        try (PreparedStatement p =
                c.prepareStatement("INSERT INTO version_clock (version_id, actor_id, counter) VALUES (?, ?, ?)")) {
            for (Map.Entry<ActorId, Long> e : v.vector().counters().entrySet()) {
                p.setString(1, v.id().value());
                p.setString(2, e.getKey().value());
                p.setLong(3, e.getValue());
                p.addBatch();
            }
            p.executeBatch();
        }
        try (PreparedStatement p =
                c.prepareStatement("INSERT INTO version_parent (child_id, parent_id) VALUES (?, ?)")) {
            for (VersionId parent : v.parents()) {
                p.setString(1, v.id().value());
                p.setString(2, parent.value());
                p.addBatch();
            }
            p.executeBatch();
        }
        return true;
    }

    public Optional<Version> load(VersionId id) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT id, path, kind, actor_id, seq, content_digest, content_length, attributes FROM version WHERE id = ?")) {
            p.setString(1, id.value());
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(read(rs));
            }
        }
    }

    /** Every stored version of the path, assembled into a history; order of insertion is irrelevant (INV-02). */
    public PathHistory history(RepositoryPath path) throws SQLException {
        PathHistory history = new PathHistory(path);
        scan(false, path, history::add);
        return history;
    }

    /** The author's versions up to and including commit {@code lastSequence}. */
    public List<Version> byAuthor(ActorId author, long lastSequence) throws SQLException {
        List<VersionId> ids = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement("SELECT id FROM version WHERE actor_id = ? AND seq <= ?")) {
            p.setString(1, author.value());
            p.setLong(2, lastSequence);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    ids.add(new VersionId(rs.getString(1)));
                }
            }
        }
        List<Version> versions = new ArrayList<>();
        for (VersionId id : ids) {
            versions.add(load(id).orElseThrow());
        }
        return versions;
    }

    public List<RepositoryPath> paths() throws SQLException {
        List<RepositoryPath> paths = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement("SELECT DISTINCT path FROM version ORDER BY path");
                ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                paths.add(new RepositoryPath(rs.getString(1)));
            }
        }
        return paths;
    }

    Map<RepositoryPath, PathHistory> histories() throws SQLException {
        Map<RepositoryPath, PathHistory> histories = new TreeMap<>();
        scan(
                false,
                null,
                v -> histories.computeIfAbsent(v.path(), PathHistory::new).add(v));
        return histories;
    }

    Map<RepositoryPath, PathHistory> directory(String prefix) throws SQLException {
        Map<RepositoryPath, PathHistory> histories = new TreeMap<>();
        scan(
                false,
                " WHERE v.parent_directory = ?",
                prefix,
                v -> histories.computeIfAbsent(v.path(), PathHistory::new).add(v));
        return histories;
    }

    /** Only materialized predecessors count, even when the index knows newer versions. */
    Map<RepositoryPath, Version> applied() throws SQLException {
        Map<RepositoryPath, Version> versions = new TreeMap<>();
        scan(true, null, v -> versions.put(v.path(), v));
        return versions;
    }

    /**
     * Three set-based reads under the store lock. A single join of parents
     * and clock entries multiplies both for a resolution with many siblings. Release
     * each temporary group as its version is assembled.
     */
    private void scan(boolean appliedOnly, RepositoryPath path, Consumer<Version> sink) throws SQLException {
        scan(appliedOnly, path == null ? "" : " WHERE v.path = ?", path == null ? null : path.value(), sink);
    }

    private void scan(boolean appliedOnly, String where, String key, Consumer<Version> sink) throws SQLException {
        String from = " FROM version v"
                + (appliedOnly
                        ? " JOIN local_materialization m ON m.applied_version_id = v.id AND m.path = v.path"
                        : "");
        Map<VersionId, Map<ActorId, Long>> clocks = new HashMap<>();
        try (PreparedStatement p = c.prepareStatement("SELECT v.id, k.actor_id, k.counter" + from
                        + " JOIN version_clock k ON k.version_id = v.id" + where);
                ResultSet rs = query(p, key)) {
            while (rs.next()) {
                clocks.computeIfAbsent(new VersionId(rs.getString(1)), ignored -> new TreeMap<>())
                        .put(new ActorId(rs.getString(2)), rs.getLong(3));
            }
        }
        Map<VersionId, Set<VersionId>> parents = new HashMap<>();
        try (PreparedStatement p = c.prepareStatement(
                        "SELECT v.id, p.parent_id" + from + " JOIN version_parent p ON p.child_id = v.id" + where);
                ResultSet rs = query(p, key)) {
            while (rs.next()) {
                parents.computeIfAbsent(new VersionId(rs.getString(1)), ignored -> new LinkedHashSet<>())
                        .add(new VersionId(rs.getString(2)));
            }
        }
        try (PreparedStatement p = c.prepareStatement(
                        "SELECT v.id, v.path, v.kind, v.actor_id, v.seq, v.content_digest, v.content_length, v.attributes"
                                + from + where);
                ResultSet rs = query(p, key)) {
            while (rs.next()) {
                VersionId id = new VersionId(rs.getString(1));
                var counters = clocks.remove(id);
                var edges = parents.remove(id);
                sink.accept(read(
                        rs,
                        id,
                        VersionVector.of(counters == null ? Map.of() : counters),
                        edges == null ? Set.of() : edges));
            }
        }
    }

    private static ResultSet query(PreparedStatement p, String key) throws SQLException {
        if (key != null) p.setString(1, key);
        return p.executeQuery();
    }

    private Version read(ResultSet rs) throws SQLException {
        VersionId id = new VersionId(rs.getString(1));
        return read(rs, id, vector(id), parents(id));
    }

    private static Version read(ResultSet rs, VersionId id, VersionVector vector, Set<VersionId> parents)
            throws SQLException {
        RepositoryPath path = new RepositoryPath(rs.getString(2));
        Kind kind = Kind.valueOf(rs.getString(3));
        Dot dot = new Dot(new ActorId(rs.getString(4)), rs.getLong(5));
        String digest = rs.getString(6);
        Content content = digest == null ? null : new Content(digest, rs.getLong(7));
        Attributes attributes = decodeAttributes(rs.getString(8));
        return new Version(id, path, kind, dot, vector, parents, content, attributes);
    }

    private VersionVector vector(VersionId id) throws SQLException {
        Map<ActorId, Long> counters = new TreeMap<>();
        try (PreparedStatement p =
                c.prepareStatement("SELECT actor_id, counter FROM version_clock WHERE version_id = ?")) {
            p.setString(1, id.value());
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    counters.put(new ActorId(rs.getString(1)), rs.getLong(2));
                }
            }
        }
        return VersionVector.of(counters);
    }

    private Set<VersionId> parents(VersionId id) throws SQLException {
        Set<VersionId> parents = new LinkedHashSet<>();
        try (PreparedStatement p = c.prepareStatement("SELECT parent_id FROM version_parent WHERE child_id = ?")) {
            p.setString(1, id.value());
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    parents.add(new VersionId(rs.getString(1)));
                }
            }
        }
        return parents;
    }

    static String encodeAttributes(Attributes attributes) {
        StringBuilder sb = new StringBuilder();
        attributes.entries().forEach((k, v) -> {
            if (k.indexOf('\n') >= 0 || k.indexOf('=') >= 0 || v.indexOf('\n') >= 0) {
                throw new IllegalArgumentException(
                        "attribute keys may not contain '=' or newlines, values no newlines");
            }
            sb.append(k).append('=').append(v).append('\n');
        });
        return sb.toString();
    }

    static Attributes decodeAttributes(String text) {
        Map<String, String> entries = new TreeMap<>();
        for (String line : text.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            int eq = line.indexOf('=');
            entries.put(line.substring(0, eq), line.substring(eq + 1));
        }
        return Attributes.of(entries);
    }
}
