package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.state.h2.CommitLog;
import io.fginc.syncr.state.h2.StateReader;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * What stands between this device's index and the latest state it could know of. {@code commits}
 * are commits known to exist and not indexed. {@code unchecked} says why there can be others
 * nobody told this device about: the storage did not answer, or the repository moved to an epoch
 * this device has no key for. When both are empty the index holds everything that was announced.
 *
 * <p>For a folder that syncs from device to device, a commit is known once another device has
 * listed it. A device that is switched off is not a gap: nothing says it has anything new.
 *
 * <p>Commits published by a device after it was retired are not listed, since every member
 * leaves them out for good.
 */
public record Gaps(List<Commit> commits, Optional<String> unchecked) {

    public enum State {
        /** Something it needs is not here yet; a later discovery can index it. */
        WAITING,
        /** Failed validation. It is never indexed, and neither is what its author published on top of it. */
        REFUSED
    }

    /** {@code reason} is one plain clause without a final stop. */
    public record Commit(ActorId actor, long sequence, State state, String reason) {}

    public Gaps {
        commits = List.copyOf(commits);
    }

    /** What the local database knows, without contacting anything; {@code unchecked} is what discovery ran into. */
    static Gaps of(Workspace ws, Optional<String> unchecked) {
        Map<ActorId, Map<Long, Commit>> found = new TreeMap<>(Comparator.comparing(ActorId::value));
        StateReader.Backlog backlog = ws.state().reader().backlog();
        for (CommitLog.Entry e : backlog.known()) {
            State state = e.state() == CommitLog.State.INVALID ? State.REFUSED : State.WAITING;
            add(
                    ws,
                    found,
                    new Commit(e.actor(), e.seq(), state, Objects.requireNonNullElse(e.detail(), "unreadable")),
                    e.wireHash());
        }
        for (CommitLog.Announced a : backlog.announced()) {
            boolean refused = a.state().equals("INVALID");
            String reason = refused
                    ? a.detail().orElse("invalid history")
                    : a.state().equals("RETAINED")
                            ? "a commit it builds on is not here"
                            : a.detail()
                                    .filter(CommitLog.NEEDS_UPDATE::equals)
                                    .orElse("another device listed it and has not sent all of it");
            State state = refused ? State.REFUSED : State.WAITING;
            add(ws, found, new Commit(a.actor(), a.seq(), state, reason), Optional.of(a.wireHash()));
        }
        Optional<String> why = unchecked.isEmpty() && backlog.unfinished()
                ? Optional.of("another device has not finished listing what it has")
                : unchecked;
        List<Commit> commits = new ArrayList<>();
        found.values().forEach(bySequence -> commits.addAll(bySequence.values()));
        return new Gaps(commits, why);
    }

    private static void add(
            Workspace ws, Map<ActorId, Map<Long, Commit>> found, Commit commit, Optional<String> wireHash) {
        boolean fenced = ws.retirement(Identifier.parse(commit.actor().value()))
                .filter(r -> r.fences(
                        commit.sequence(), wireHash.map(Sha256::fromHex).orElse(r.lastHash())))
                .isPresent();
        if (!fenced) {
            found.computeIfAbsent(commit.actor(), actor -> new TreeMap<>())
                    .merge(commit.sequence(), commit, (known, other) -> known.state() == State.REFUSED ? known : other);
        }
    }

    public boolean none() {
        return commits.isEmpty() && unchecked.isEmpty();
    }

    /** One line per device and reason, for a person to read. */
    public List<String> describe() {
        record Group(ActorId actor, State state, String reason) {}
        Map<Group, List<Long>> groups = new LinkedHashMap<>();
        for (Commit c : commits) {
            groups.computeIfAbsent(new Group(c.actor(), c.state(), c.reason()), g -> new ArrayList<>())
                    .add(c.sequence());
        }
        List<String> lines = new ArrayList<>();
        groups.forEach((g, sequences) -> lines.add((sequences.size() == 1 ? "commit " : "commits ")
                + ranges(sequences) + " of device " + label(g.actor()) + " "
                + (g.state() == State.REFUSED ? "refused: " : "not available yet: ") + g.reason()));
        unchecked.ifPresent(why -> lines.add("newer commits can exist: " + why));
        return lines;
    }

    /** How the history of a file names a device. */
    static String label(ActorId actor) {
        return actor.value().substring(0, 6);
    }

    private static String ranges(List<Long> ascending) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < ascending.size(); ) {
            int end = i;
            while (end + 1 < ascending.size() && ascending.get(end + 1) == ascending.get(end) + 1) end++;
            out.append(out.isEmpty() ? "" : ", ").append(ascending.get(i));
            if (end > i) out.append('-').append(ascending.get(end));
            i = end + 1;
        }
        return out.toString();
    }
}
