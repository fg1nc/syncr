package io.fginc.syncr.model;

import static io.fginc.syncr.model.Fixtures.A;
import static io.fginc.syncr.model.Fixtures.B;
import static io.fginc.syncr.model.Fixtures.create;
import static io.fginc.syncr.model.Fixtures.edit;
import static io.fginc.syncr.model.Fixtures.heads;
import static io.fginc.syncr.model.Fixtures.history;
import static io.fginc.syncr.model.Fixtures.resolve;
import static io.fginc.syncr.model.Fixtures.vector;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * PROTOCOL.md section 3, the "subtler branch-switch bug": a vector that
 * numerically dominates every sibling must not discard the sibling it does not
 * descend from.
 */
class BranchSwitchTest {

    private final Version b1 = create("b1", B, 1, "draft");
    private final Version a1 = edit("a1", b1, A, 1, "A's take");
    private final Version b2 = edit("b2", b1, B, 2, "B's take");

    @Test
    void theTwoEditsConflict() {
        assertEquals(vector(A, 1, B, 1), a1.vector());
        assertEquals(vector(B, 2), b2.vector());
        assertEquals(Set.of("a1", "b2"), heads(history(b1, a1, b2)));
    }

    @Test
    void editingOnlyTheOtherArtifactKeepsTheOwnEarlierSibling() {
        // A edits B's conflict artifact only: its parent is b2, not a1.
        Version a2 = edit("a2", b2, A, 2, "A on top of B's take");
        assertEquals(vector(A, 2, B, 2), a2.vector());
        assertTrue(a1.vector().isBefore(a2.vector()), "a2 dominates a1 numerically");
        assertTrue(b2.vector().isBefore(a2.vector()), "a2 dominates b2 numerically");

        PathHistory history = history(b1, a1, b2, a2);
        assertEquals(Set.of("a1", "a2"), heads(history), "a1 is not an ancestor of a2 and must survive");
        assertTrue(history.isSuperseded(b2.id()));
        assertFalse(history.isSuperseded(a1.id()));
    }

    @Test
    void aLaterResolutionNamingTheSurvivorClosesTheConflict() {
        Version a2 = edit("a2", b2, A, 2, "A on top of B's take");
        Version a3 = resolve("a3", List.of(a1, a2), A, 3, "A reconciles both");

        PathHistory history = history(b1, a1, b2, a2, a3);
        assertEquals(Set.of("a3"), heads(history));
    }
}
