package io.fginc.syncr.model;

import static io.fginc.syncr.model.Fixtures.A;
import static io.fginc.syncr.model.Fixtures.B;
import static io.fginc.syncr.model.Fixtures.create;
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
 * ADR-005: concurrent versions with identical presented state — same bytes and
 * executable bit, whatever their timestamps — present as one head and need no
 * publication; the next edit names every member as a parent.
 */
class EqualContentTest {

    private final Version a1 = create("a1", A, 1, "the same bytes");
    private final Version b1 = create("b1", B, 1, "the same bytes");

    @Test
    void identicalConcurrentCreatesPresentAsOneHead() {
        PathHistory history = history(a1, b1);
        assertEquals(Set.of("a1", "b1"), heads(history), "still two logical versions");

        Projection projection = Projection.of(history.heads());
        assertEquals(1, projection.presented().size());
        assertTrue(projection.conflicts().isEmpty());
        assertTrue(projection.isSettled());
        assertEquals(Set.of(a1, b1), projection.normalPath().orElseThrow().members());
    }

    @Test
    void theNextEditNamesEveryMemberAndSupersedesThemAll() {
        PathHistory history = history(a1, b1);
        Projection.PresentedHead presented =
                Projection.of(history.heads()).normalPath().orElseThrow();

        Version a2 = resolve("a2", presented.members(), A, 2, "edited");
        assertEquals(vector(A, 2, B, 1), a2.vector());

        history.add(a2);
        assertEquals(Set.of("a2"), heads(history));
    }

    @Test
    void aDifferentExecutableBitOnTheSameBytesIsStillAConflict() {
        Projection projection = Projection.of(
                history(a1, sameBytes("b1x", B, Attributes.EXECUTABLE, "true")).heads());
        assertEquals(2, projection.presented().size());
        assertEquals(1, projection.conflicts().size());
    }

    /**
     * Two devices saving the same bytes a second apart: the case ADR-005 exists
     * to collapse, and the one that matters, since a conflict here would offer a
     * {@code .syncr-conflict-…} copy identical to the file beside it.
     */
    @Test
    void differentTimestampsOnTheSameBytesAreOneHead() {
        Version early = sameBytes("a1t", A, Attributes.MTIME, "1000");
        Version late = sameBytes("b1t", B, Attributes.MTIME, "2000");

        Projection projection = Projection.of(history(early, late).heads());
        assertEquals(1, projection.presented().size());
        assertTrue(projection.conflicts().isEmpty());
        assertTrue(projection.isSettled());
        assertEquals(Set.of(early, late), projection.normalPath().orElseThrow().members());
    }

    /**
     * The lowest version id supplies the shown timestamp, so every client picks
     * the same one without consulting a clock — and the group says it happened,
     * which is what the CLI turns into a line.
     */
    @Test
    void theLowestVersionIdSuppliesTheShownTimestampAndSaysSo() {
        Version early = sameBytes("a1t", A, Attributes.MTIME, "1000");
        Version late = sameBytes("b1t", B, Attributes.MTIME, "2000");

        for (PathHistory order : List.of(history(early, late), history(late, early))) {
            Projection.PresentedHead head =
                    Projection.of(order.heads()).normalPath().orElseThrow();
            assertEquals("a1t", head.representative().id().value(), "lowest id, whatever the arrival order");
            assertEquals(
                    "1000",
                    head.representative().attributes().entries().get(Attributes.MTIME),
                    "its mtime is the one presented");
            assertTrue(head.collapsedDifferingTimestamps(), "and the change is reportable");
        }
    }

    @Test
    void oneTimestampAcrossTheGroupIsNothingToReport() {
        Version early = sameBytes("a1t", A, Attributes.MTIME, "1000");
        Version same = sameBytes("b1t", B, Attributes.MTIME, "1000");

        assertFalse(Projection.of(history(early, same).heads())
                .normalPath()
                .orElseThrow()
                .collapsedDifferingTimestamps());
    }

    private static Version sameBytes(String id, ActorId actor, String key, String value) {
        return Operations.create(
                new VersionId(id),
                Fixtures.NOTES,
                new Dot(actor, 1),
                Fixtures.bytes("the same bytes"),
                Attributes.of(java.util.Map.of(key, value)));
    }
}
