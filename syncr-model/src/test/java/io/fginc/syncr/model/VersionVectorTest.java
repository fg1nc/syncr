package io.fginc.syncr.model;

import static io.fginc.syncr.model.Fixtures.A;
import static io.fginc.syncr.model.Fixtures.B;
import static io.fginc.syncr.model.Fixtures.C;
import static io.fginc.syncr.model.Fixtures.vector;
import static io.fginc.syncr.model.VersionVector.Order;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class VersionVectorTest {

    private static final List<VersionVector> SAMPLES = List.of(
            VersionVector.empty(),
            vector(A, 1),
            vector(B, 1),
            vector(A, 1, B, 1),
            vector(A, 2),
            vector(A, 2, B, 1),
            vector(A, 1, B, 2),
            vector(A, 2, B, 2, C, 1));

    @Test
    void absentComponentsAreZero() {
        assertEquals(0, vector(A, 1).get(B));
        assertEquals(vector(A, 1), vector(A, 1, B, 0));
        assertEquals(vector(A, 1).hashCode(), vector(A, 1, B, 0).hashCode());
        assertEquals(VersionVector.empty(), vector(A, 1).with(A, 0));
    }

    @Test
    void negativeCountersAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> VersionVector.of(Map.of(A, -1L)));
        assertThrows(IllegalArgumentException.class, () -> vector(A, 1).with(A, -1));
    }

    @Test
    void orderMatchesTheProtocolDefinition() {
        assertEquals(Order.BEFORE, vector(A, 1).compare(vector(A, 1, B, 1)));
        assertEquals(Order.AFTER, vector(A, 1, B, 1).compare(vector(A, 1)));
        assertEquals(Order.EQUAL, vector(A, 1, B, 1).compare(vector(B, 1, A, 1)));
        assertEquals(Order.CONCURRENT, vector(A, 1).compare(vector(B, 1)));
        assertEquals(Order.CONCURRENT, vector(A, 2, B, 1).compare(vector(A, 1, B, 2)));
        assertTrue(VersionVector.empty().isBefore(vector(A, 1)));
        assertFalse(vector(A, 1).isBefore(vector(A, 1)));
    }

    @Test
    void orderIsAPartialOrder() {
        for (VersionVector x : SAMPLES) {
            assertEquals(Order.EQUAL, x.compare(x), "reflexive " + x);
            for (VersionVector y : SAMPLES) {
                Order xy = x.compare(y);
                Order yx = y.compare(x);
                assertEquals(flip(xy), yx, "antisymmetric " + x + " " + y);
                for (VersionVector z : SAMPLES) {
                    if (xy == Order.BEFORE && y.compare(z) == Order.BEFORE) {
                        assertEquals(Order.BEFORE, x.compare(z), "transitive " + x + " " + y + " " + z);
                    }
                }
            }
        }
    }

    private static Order flip(Order order) {
        return switch (order) {
            case BEFORE -> Order.AFTER;
            case AFTER -> Order.BEFORE;
            default -> order;
        };
    }

    @Test
    void joinIsTheComponentwiseMaximum() {
        assertEquals(vector(A, 2, B, 2, C, 1), vector(A, 2, B, 1).join(vector(A, 1, B, 2, C, 1)));
        for (VersionVector x : SAMPLES) {
            for (VersionVector y : SAMPLES) {
                VersionVector joined = x.join(y);
                assertEquals(joined, y.join(x));
                assertEquals(x, x.join(x));
                assertTrue(x.compare(joined) != Order.AFTER && x.compare(joined) != Order.CONCURRENT);
                assertTrue(y.compare(joined) != Order.AFTER && y.compare(joined) != Order.CONCURRENT);
            }
        }
    }

    @Test
    void rendersDeterministically() {
        assertEquals("{A:2,B:1}", vector(B, 1, A, 2).toString());
        assertEquals("{}", VersionVector.empty().toString());
    }
}
