package io.fginc.syncr.model;

import static io.fginc.syncr.model.Fixtures.A;
import static io.fginc.syncr.model.Fixtures.B;
import static io.fginc.syncr.model.Fixtures.create;
import static io.fginc.syncr.model.Fixtures.edit;
import static io.fginc.syncr.model.Fixtures.heads;
import static io.fginc.syncr.model.Fixtures.history;
import static io.fginc.syncr.model.Fixtures.raw;
import static io.fginc.syncr.model.Fixtures.vector;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Set;
import org.junit.jupiter.api.Test;

/** PROTOCOL.md section 3: identity, counters and what a history refuses. */
class ConsistencyRulesTest {

    private final Version v1 = create("v1", A, 1, "start");

    @Test
    void identicalRecordsAreIdempotent() {
        PathHistory history = history(v1);
        assertEquals(PathHistory.AddResult.DUPLICATE, history.add(v1));
        assertEquals(Set.of("v1"), heads(history));
    }

    @Test
    void sameOperationIdentityWithDifferentContentIsRejected() {
        PathHistory history = history(v1);
        Version other = raw("v1-other", Kind.FILE, new Dot(A, 1), vector(A, 1), Set.of(), "different bytes");
        assertThrows(InconsistentHistoryException.class, () -> history.add(other));
        assertEquals(Set.of("v1"), heads(history), "a rejected record leaves history untouched");
    }

    @Test
    void sameDotOnAnotherPathIsAnOrdinaryMultiFileCommit() {
        PathHistory other = new PathHistory(new RepositoryPath("dir/other.txt"));
        Version sameDot = Operations.create(
                new VersionId("o1"), other.path(), new Dot(A, 1), Fixtures.bytes("x"), Attributes.none());
        assertEquals(PathHistory.AddResult.ADDED, other.add(sameDot));
    }

    @Test
    void equalVectorsOnDistinctVersionsAreRejected() {
        Version first = raw("a", Kind.FILE, new Dot(A, 1), vector(A, 1, B, 1), Set.of(), "start");
        PathHistory history = history(first);
        Version clash = raw("b", Kind.FILE, new Dot(B, 1), vector(A, 1, B, 1), Set.of(), "start");
        assertThrows(InconsistentHistoryException.class, () -> history.add(clash));
        assertEquals(Set.of("a"), heads(history));
        assertEquals(PathHistory.AddResult.ADDED, history.add(create("b", B, 1, "other")));
    }

    @Test
    void aChildMustDescendFromItsNamedParent() {
        PathHistory history = history(v1);
        Version notDescending = raw("bad", Kind.FILE, new Dot(B, 1), vector(B, 1), Set.of("v1"), "claims v1 as parent");
        assertThrows(InconsistentHistoryException.class, () -> history.add(notDescending));
    }

    @Test
    void theAuthorSequenceMustExceedTheParentsSelfComponent() {
        Version a2 = edit("a2", v1, A, 2, "second");
        PathHistory history = history(v1, a2);
        Version stale = raw("stale", Kind.FILE, new Dot(A, 2), vector(A, 2, B, 1), Set.of("a2"), "reuses A:2");
        assertThrows(InconsistentHistoryException.class, () -> history.add(stale));
        assertThrows(IllegalArgumentException.class, () -> edit("too-low", a2, A, 2, "same sequence again"));
    }

    @Test
    void theParentCheckAlsoRunsWhenTheParentArrivesLate() {
        Version child = raw("child", Kind.FILE, new Dot(B, 1), vector(B, 1), Set.of("v1"), "arrived first");
        PathHistory history = history(child);
        assertThrows(InconsistentHistoryException.class, () -> history.add(v1));
    }

    @Test
    void versionsAreSelfConsistentOnConstruction() {
        assertThrows(
                IllegalArgumentException.class,
                () -> raw("x", Kind.FILE, new Dot(A, 2), vector(A, 1), Set.of(), "vector disagrees with dot"));
        assertThrows(
                IllegalArgumentException.class,
                () -> raw("x", Kind.TOMBSTONE, new Dot(A, 1), vector(A, 1), Set.of("x"), null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new Version(
                        new VersionId("x"),
                        Fixtures.NOTES,
                        Kind.TOMBSTONE,
                        new Dot(A, 1),
                        vector(A, 1),
                        Set.of(),
                        Fixtures.bytes("tombstone with bytes"),
                        Attributes.none()));
    }

    @Test
    void localAuthorNeverReusesASequence() {
        LocalAuthor author = new LocalAuthor(A);
        assertEquals(new Dot(A, 1), author.reserve());
        assertEquals(new Dot(A, 2), author.reserve());
        author.observe(vector(A, 7, B, 3));
        assertEquals(new Dot(A, 8), author.reserve(), "a known self component raises the floor");
        assertEquals(
                new Dot(A, 11), new LocalAuthor(A, 10).reserve(), "restored state resumes above its last reservation");
    }
}
