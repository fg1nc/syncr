package io.fginc.syncr.model;

import static io.fginc.syncr.model.Fixtures.A;
import static io.fginc.syncr.model.Fixtures.create;
import static io.fginc.syncr.model.Fixtures.edit;
import static io.fginc.syncr.model.Fixtures.heads;
import static io.fginc.syncr.model.Fixtures.history;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

/** INV-01: missing ancestry proof cannot prune a head; it arrives, then prunes. */
class MissingParentTest {

    private final Version v1 = create("v1", A, 1, "one");
    private final Version v2 = edit("v2", v1, A, 2, "two");
    private final Version v3 = edit("v3", v2, A, 3, "three");

    @Test
    void aDominatingVersionWithAnUnknownParentLeavesTheOldHeadStanding() {
        PathHistory history = history(v1, v3);

        assertTrue(v1.vector().isBefore(v3.vector()));
        assertEquals(Set.of("v1", "v3"), heads(history));
        assertEquals(Set.of(v2.id()), history.missingParents());
        assertFalse(history.isComplete(v3.id()));
        assertTrue(history.isComplete(v1.id()));
    }

    @Test
    void theLateParentCompletesTheProofAndPrunes() {
        PathHistory history = history(v1, v3);
        history.add(v2);

        assertEquals(Set.of("v3"), heads(history));
        assertTrue(history.missingParents().isEmpty());
        assertTrue(history.isComplete(v3.id()));
    }
}
