package io.fginc.syncr.state.h2;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Discovered commits and provider cursors, STATE-MACHINES.md section 2. A
 * discovery batch and the cursor that produced it are written in one call so
 * a crash can never advance the cursor past forgotten records.
 */
public final class Inbox {

    public enum State {
        DISCOVERED,
        FETCHED,
        PENDING_DEPENDENCIES,
        INDEXED,
        INVALID;

        private static final Map<State, Set<State>> NEXT = Map.of(
                DISCOVERED, EnumSet.of(FETCHED, INVALID),
                FETCHED, EnumSet.of(PENDING_DEPENDENCIES, INDEXED, INVALID),
                PENDING_DEPENDENCIES, EnumSet.of(FETCHED, INVALID),
                INDEXED, EnumSet.noneOf(State.class),
                INVALID, EnumSet.noneOf(State.class));

        public boolean canAdvanceTo(State next) {
            return NEXT.get(this).contains(next);
        }
    }

    public record Entry(String commitId, State state, String detail) {}

    private final Connection c;

    Inbox(Connection c) {
        this.c = c;
    }

    /** Records newly discovered commit ids (known ones are left alone) and the cursor, atomically with the enclosing transaction. */
    public int discover(Collection<String> commitIds, String cursorName, String cursor) throws SQLException {
        int added = 0;
        try (PreparedStatement p = c.prepareStatement(
                "MERGE INTO inbox (commit_id, state) KEY (commit_id) SELECT ?, ? FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM inbox WHERE commit_id = ?)")) {
            for (String id : commitIds) {
                p.setString(1, id);
                p.setString(2, State.DISCOVERED.name());
                p.setString(3, id);
                added += p.executeUpdate();
            }
        }
        try (PreparedStatement p = c.prepareStatement(
                "MERGE INTO remote_cursor (name, cursor, updated_at) KEY (name) VALUES (?, ?, CURRENT_TIMESTAMP)")) {
            p.setString(1, cursorName);
            p.setString(2, cursor);
            p.executeUpdate();
        }
        return added;
    }

    public Optional<String> cursor(String name) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT cursor FROM remote_cursor WHERE name = ?")) {
            p.setString(1, name);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
        }
    }

    public Entry advance(String commitId, State next, String detail) throws SQLException {
        Entry entry =
                get(commitId).orElseThrow(() -> new StateException("inbox entry " + commitId + " does not exist"));
        if (!entry.state().canAdvanceTo(next)) {
            throw new StateException("inbox entry " + commitId + " cannot go from " + entry.state() + " to " + next);
        }
        try (PreparedStatement p = c.prepareStatement(
                "UPDATE inbox SET state = ?, detail = ?, updated_at = CURRENT_TIMESTAMP WHERE commit_id = ?")) {
            p.setString(1, next.name());
            p.setString(2, detail);
            p.setString(3, commitId);
            p.executeUpdate();
        }
        return new Entry(commitId, next, detail);
    }

    public Optional<Entry> get(String commitId) throws SQLException {
        try (PreparedStatement p =
                c.prepareStatement("SELECT commit_id, state, detail FROM inbox WHERE commit_id = ?")) {
            p.setString(1, commitId);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next()
                        ? Optional.of(new Entry(rs.getString(1), State.valueOf(rs.getString(2)), rs.getString(3)))
                        : Optional.empty();
            }
        }
    }

    /** Entries that still need work, in discovery order. */
    public List<Entry> pending() throws SQLException {
        List<Entry> entries = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement(
                        "SELECT commit_id, state, detail FROM inbox WHERE state IN ('DISCOVERED', 'FETCHED', 'PENDING_DEPENDENCIES') ORDER BY discovered_at, commit_id");
                ResultSet rs = p.executeQuery()) {
            while (rs.next()) {
                entries.add(new Entry(rs.getString(1), State.valueOf(rs.getString(2)), rs.getString(3)));
            }
        }
        return entries;
    }
}
