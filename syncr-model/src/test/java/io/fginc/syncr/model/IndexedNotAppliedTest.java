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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * INV-03: a local edit inherits its materialized path version. Indexing a
 * remote version does not make it a parent, and even a wrongly inflated vector
 * cannot suppress the unapplied version without ancestry.
 */
class IndexedNotAppliedTest {

    private final Version v1 = create("v1", A, 1, "shared start");
    /** B edited v1; A has indexed this record but not applied its bytes. */
    private final Version b1 = edit("b1", v1, B, 1, "B's change");

    @Test
    void anEditOfTheOldBytesBranchesFromTheMaterializedVersion() {
        Version a2 = edit("a2", v1, A, 2, "A edits what it sees");

        assertEquals(vector(A, 2), a2.vector(), "no B component: A never saw B's bytes");
        assertTrue(a2.vector().isConcurrentWith(b1.vector()));
        assertEquals(Set.of("a2", "b1"), heads(history(v1, b1, a2)));
    }

    @Test
    void repositoryKnowledgeFoldedIntoTheVectorStillCannotDiscardTheUnappliedVersion() {
        // A buggy client copies the indexed progress {A:1,B:1} into its edit's
        // vector while its only real parent is v1.
        Version bogus =
                raw("bogus", Kind.FILE, new Dot(A, 2), vector(A, 2, B, 1), Set.of("v1"), "A edits what it sees");
        assertTrue(b1.vector().isBefore(bogus.vector()), "dominance holds numerically");

        PathHistory history = history(v1, b1, bogus);
        assertEquals(Set.of("b1", "bogus"), heads(history), "b1 is not an ancestor, so it survives");
    }
}
