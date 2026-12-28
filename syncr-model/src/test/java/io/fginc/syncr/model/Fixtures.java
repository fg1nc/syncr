package io.fginc.syncr.model;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** Shorthand shared by the model tests. Ids are readable on purpose; the engine will use random ones. */
final class Fixtures {

    static final ActorId A = new ActorId("A");
    static final ActorId B = new ActorId("B");
    static final ActorId C = new ActorId("C");
    static final RepositoryPath NOTES = new RepositoryPath("notes.txt");

    private Fixtures() {}

    static VersionId id(String value) {
        return new VersionId(value);
    }

    static Content bytes(String text) {
        return new Content("sha256:" + text, text.length());
    }

    static Dot dot(ActorId actor, long sequence) {
        return new Dot(actor, sequence);
    }

    static VersionVector vector(Object... actorsAndCounters) {
        Map<ActorId, Long> counters = new LinkedHashMap<>();
        for (int i = 0; i < actorsAndCounters.length; i += 2) {
            counters.put((ActorId) actorsAndCounters[i], ((Number) actorsAndCounters[i + 1]).longValue());
        }
        return VersionVector.of(counters);
    }

    /** A raw version, bypassing {@link Operations}, for records that arrive from other clients. */
    static Version raw(String id, Kind kind, Dot dot, VersionVector vector, Set<String> parents, String text) {
        Set<VersionId> parentIds = parents.stream().map(VersionId::new).collect(Collectors.toSet());
        Content content = kind == Kind.FILE ? bytes(text) : null;
        return new Version(id(id), NOTES, kind, dot, vector, parentIds, content, Attributes.none());
    }

    static Version create(String id, ActorId actor, long sequence, String text) {
        return Operations.create(id(id), NOTES, dot(actor, sequence), bytes(text), Attributes.none());
    }

    static Version edit(String id, Version materialized, ActorId actor, long sequence, String text) {
        return Operations.edit(id(id), materialized, dot(actor, sequence), bytes(text), Attributes.none());
    }

    static Version delete(String id, Version materialized, ActorId actor, long sequence) {
        return Operations.delete(id(id), materialized, dot(actor, sequence));
    }

    static Version resolve(String id, Collection<Version> parents, ActorId actor, long sequence, String text) {
        return Operations.resolve(
                id(id), parents, dot(actor, sequence), text == null ? null : bytes(text), Attributes.none());
    }

    static PathHistory history(Version... versions) {
        PathHistory history = new PathHistory(NOTES);
        history.addAll(List.of(versions));
        return history;
    }

    static Set<String> ids(Collection<Version> versions) {
        return versions.stream().map(v -> v.id().value()).collect(Collectors.toCollection(TreeSet::new));
    }

    static Set<String> heads(PathHistory history) {
        return ids(history.heads());
    }
}
