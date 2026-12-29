package io.fginc.syncr.state.h2;

import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.VersionId;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The object addresses behind a file version, in order. Stored as plain
 * strings so the state module stays independent of the format module; the
 * engine converts.
 */
public final class ManifestRepository {

    public record Entry(String objectName, int offset, int length, String objectHashHex) {}

    @FunctionalInterface
    public interface EntryConsumer {
        void accept(Entry entry) throws SQLException;
    }

    @FunctionalInterface
    public interface EntrySource {
        void forEach(EntryConsumer consumer) throws SQLException;
    }

    private final Connection c;

    ManifestRepository(Connection c) {
        this.c = c;
    }

    /** Idempotent: an already stored manifest is left untouched. */
    public void save(VersionId version, List<Entry> entries) throws SQLException {
        if (!load(version).isEmpty()) {
            return;
        }
        try (PreparedStatement p = c.prepareStatement("INSERT INTO version_object (version_id, ordinal, object_name, "
                + "object_offset, object_length, object_hash) VALUES (?, ?, ?, ?, ?, ?)")) {
            for (int i = 0; i < entries.size(); i++) {
                Entry e = entries.get(i);
                p.setString(1, version.value());
                p.setInt(2, i);
                p.setString(3, e.objectName());
                p.setInt(4, e.offset());
                p.setInt(5, e.length());
                p.setString(6, e.objectHashHex());
                p.addBatch();
            }
            p.executeBatch();
        }
    }

    public List<Entry> load(VersionId version) throws SQLException {
        List<Entry> out = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement("SELECT object_name, object_offset, object_length, object_hash "
                + "FROM version_object WHERE version_id = ? ORDER BY ordinal")) {
            p.setString(1, version.value());
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    out.add(new Entry(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getString(4)));
                }
            }
        }
        return out;
    }

    /**
     * The actor's latest version of the path whose objects the actor uploaded itself: it has a manifest
     * and shares no object with another actor's version of the path. Objects are borrowed along one path
     * only, so the versions of this path are enough to tell.
     */
    public Optional<VersionId> latestOwned(RepositoryPath path, ActorId actor) throws SQLException {
        List<VersionId> own = new ArrayList<>();
        try (PreparedStatement p =
                c.prepareStatement("SELECT id FROM version WHERE path = ? AND actor_id = ? ORDER BY seq DESC")) {
            p.setString(1, path.value());
            p.setString(2, actor.value());
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    own.add(new VersionId(rs.getString(1)));
                }
            }
        }
        if (own.isEmpty()) {
            return Optional.empty();
        }
        Set<String> foreign = new HashSet<>();
        try (PreparedStatement p = c.prepareStatement("SELECT DISTINCT o.object_name FROM version v "
                + "JOIN version_object o ON o.version_id = v.id WHERE v.path = ? AND v.actor_id <> ?")) {
            p.setString(1, path.value());
            p.setString(2, actor.value());
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    foreign.add(rs.getString(1));
                }
            }
        }
        for (VersionId id : own) {
            List<Entry> entries = load(id);
            if (!entries.isEmpty() && entries.stream().noneMatch(e -> foreign.contains(e.objectName()))) {
                return Optional.of(id);
            }
        }
        return Optional.empty();
    }

    Map<VersionId, List<Entry>> all() throws SQLException {
        Map<VersionId, List<Entry>> out = new HashMap<>();
        try (PreparedStatement p =
                        c.prepareStatement("SELECT object_name, object_offset, object_length, object_hash, version_id "
                                + "FROM version_object ORDER BY version_id, ordinal");
                ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                out.computeIfAbsent(new VersionId(rs.getString(5)), ignored -> new ArrayList<>())
                        .add(new Entry(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getString(4)));
            }
        }
        return out;
    }

    /** Inserts a validated manifest from a bounded cursor, within the caller's version transaction. */
    public void saveStreaming(VersionId version, EntrySource source) throws SQLException {
        try (PreparedStatement exists =
                c.prepareStatement("SELECT 1 FROM version_object WHERE version_id=? FETCH FIRST 1 ROW ONLY")) {
            exists.setString(1, version.value());
            try (ResultSet rs = exists.executeQuery()) {
                if (rs.next()) return;
            }
        }
        try (PreparedStatement p = c.prepareStatement("INSERT INTO version_object (version_id, ordinal, object_name, "
                + "object_offset, object_length, object_hash) VALUES (?, ?, ?, ?, ?, ?)")) {
            int[] ordinal = {0};
            source.forEach(entry -> {
                p.setString(1, version.value());
                p.setInt(2, ordinal[0]++);
                p.setString(3, entry.objectName());
                p.setInt(4, entry.offset());
                p.setInt(5, entry.length());
                p.setString(6, entry.objectHashHex());
                p.executeUpdate();
            });
        }
    }
}
