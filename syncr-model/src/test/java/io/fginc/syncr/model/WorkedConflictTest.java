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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** PROTOCOL.md section 3, "Worked conflict", and INV-01. */
class WorkedConflictTest {

    private final Version a1 = create("a1", A, 1, "notes from A");
    private final Version b1 = create("b1", B, 1, "notes from B");

    @Test
    void concurrentCreatesAreBothRetained() {
        assertEquals(vector(A, 1), a1.vector());
        assertEquals(vector(B, 1), b1.vector());
        assertTrue(a1.vector().isConcurrentWith(b1.vector()));

        PathHistory history = history(a1, b1);
        assertEquals(java.util.Set.of("a1", "b1"), heads(history));
    }

    @Test
    void explicitResolutionNamingBothParentsSupersedesBoth() {
        Version a2 = resolve("a2", List.of(a1, b1), A, 2, "merged by A");
        assertEquals(vector(A, 2, B, 1), a2.vector());

        PathHistory history = history(a1, b1, a2);
        assertEquals(java.util.Set.of("a2"), heads(history));
        assertTrue(history.isSuperseded(a1.id()));
        assertTrue(history.isSuperseded(b1.id()));
    }

    @Test
    void editingOnlyTheOwnCopyDoesNotResolve() {
        Version a2 = edit("a2", a1, A, 2, "A again");
        assertEquals(vector(A, 2), a2.vector());

        PathHistory history = history(a1, b1, a2);
        assertEquals(java.util.Set.of("a2", "b1"), heads(history));
    }

    @Test
    void choosingACopyForDisplayIsNotAResolutionEvent() {
        PathHistory history = history(a1, b1);
        Projection projection = Projection.of(history.heads());

        assertEquals(
                "a1",
                projection.normalPath().orElseThrow().representative().id().value());
        assertEquals(1, projection.conflicts().size());
        assertEquals(java.util.Set.of("a1", "b1"), heads(history), "presentation must not touch history");
    }
}
