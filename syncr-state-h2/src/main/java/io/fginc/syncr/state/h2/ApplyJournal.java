package io.fginc.syncr.state.h2;

import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.VersionId;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The filesystem replacement journal, STATE-MACHINES.md section 2 (path
 * apply). A database transaction cannot make a rename atomic with itself, so
 * every step is recorded before its side effect and {@link #unfinished()}
 * tells a restart what to inspect.
 */
public final class ApplyJournal {

    public enum State {
        PLANNED,
        STAGED,
        CHECKED,
        LOCAL_CHANGED,
        REPLACING,
        MATERIALIZED;

        private static final Map<State, Set<State>> NEXT = Map.of(
                PLANNED, EnumSet.of(STAGED),
                STAGED, EnumSet.of(CHECKED, LOCAL_CHANGED, PLANNED),
                CHECKED, EnumSet.of(REPLACING, LOCAL_CHANGED),
                LOCAL_CHANGED, EnumSet.of(PLANNED),
                REPLACING, EnumSet.of(MATERIALIZED, REPLACING, LOCAL_CHANGED),
                MATERIALIZED, EnumSet.noneOf(State.class));

        public boolean canAdvanceTo(State next) {
            return NEXT.get(this).contains(next);
        }
    }

    public record Entry(
            long id,
            RepositoryPath path,
            VersionId target,
            String expectedPredecessorDigest,
            String stagedPath,
            State state) {}

    private final Connection c;

    ApplyJournal(Connection c) {
        this.c = c;
    }

    public Entry plan(RepositoryPath path, VersionId target, String expectedPredecessorDigest) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "INSERT INTO apply_journal (path, target_version_id, expected_predecessor_digest, state) VALUES (?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            p.setString(1, path.value());
            p.setString(2, target.value());
            p.setString(3, expectedPredecessorDigest);
            p.setString(4, State.PLANNED.name());
            p.executeUpdate();
            try (ResultSet keys = p.getGeneratedKeys()) {
                keys.next();
                return new Entry(keys.getLong(1), path, target, expectedPredecessorDigest, null, State.PLANNED);
            }
        }
    }

    /** Discard only a redundant or superseded plan with no filesystem side effects. */
    public void discardPlan(long id) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("DELETE FROM apply_journal WHERE id = ? AND state = 'PLANNED'")) {
            p.setLong(1, id);
            if (p.executeUpdate() != 1) throw new StateException("cannot discard journal entry " + id);
        }
    }

    public Entry advance(long id, State next, String stagedPath) throws SQLException {
        Entry entry = get(id).orElseThrow(() -> new StateException("journal entry " + id + " does not exist"));
        if (!entry.state().canAdvanceTo(next)) {
            throw new StateException("journal entry " + id + " cannot go from " + entry.state() + " to " + next);
        }
        try (PreparedStatement p = c.prepareStatement(
                "UPDATE apply_journal SET state = ?, staged_path = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?")) {
            p.setString(1, next.name());
            p.setString(2, stagedPath);
            p.setLong(3, id);
            p.executeUpdate();
        }
        return new Entry(id, entry.path(), entry.target(), entry.expectedPredecessorDigest(), stagedPath, next);
    }

    public Optional<Entry> get(long id) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT id, path, target_version_id, expected_predecessor_digest, staged_path, state FROM apply_journal WHERE id = ?")) {
            p.setLong(1, id);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    /** Entries a restart must inspect before the daemon resumes; LOCAL_CHANGED is settled until a new head re-plans the path. */
    public List<Entry> unfinished() throws SQLException {
        List<Entry> entries = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement(
                        "SELECT id, path, target_version_id, expected_predecessor_digest, staged_path, state FROM apply_journal WHERE state NOT IN ('MATERIALIZED', 'LOCAL_CHANGED') ORDER BY id");
                ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                entries.add(read(rs));
            }
        }
        return entries;
    }

    private static Entry read(ResultSet rs) throws SQLException {
        return new Entry(
                rs.getLong(1),
                new RepositoryPath(rs.getString(2)),
                new VersionId(rs.getString(3)),
                rs.getString(4),
                rs.getString(5),
                State.valueOf(rs.getString(6)));
    }
}
