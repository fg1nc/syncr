package io.fginc.syncr.filesystem;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

/** Signals coalesce; a quiet period releases them; a bounded delay caps how long a busy path can wait. */
class DirtyPathsTest {

    @Test
    void repeatedSignalsCoalesceAndWaitForQuiet() {
        DirtyPaths dirty = new DirtyPaths();
        dirty.mark("a.txt", 1000);
        dirty.mark("a.txt", 1200);
        dirty.mark("b.txt", 1300);
        assertEquals(2, dirty.pending());
        assertTrue(dirty.drain(500, 5000, 1400).isEmpty(), "nothing has been quiet for 500 ms");
        DirtyPaths.Batch batch = dirty.drain(500, 5000, 1750);
        assertEquals(Set.of("a.txt"), batch.paths(), "a was last touched at 1200");
        assertEquals(Set.of("b.txt"), dirty.drain(500, 5000, 1800).paths());
        assertEquals(0, dirty.pending());
    }

    @Test
    void aPathThatNeverGoesQuietIsReleasedAfterTheMaximumDelay() {
        DirtyPaths dirty = new DirtyPaths();
        for (long t = 0; t <= 6000; t += 100) {
            dirty.mark("busy.log", t);
            DirtyPaths.Batch batch = dirty.drain(500, 5000, t + 50);
            if (t < 5000) {
                assertTrue(batch.isEmpty(), "still busy at " + t);
            } else {
                assertEquals(Set.of("busy.log"), batch.paths(), "released at " + t);
                return;
            }
        }
        throw new AssertionError("never released");
    }

    @Test
    void subtreesAndEverythingAreSeparateSignals() throws InterruptedException {
        DirtyPaths dirty = new DirtyPaths();
        assertFalse(dirty.awaitSignal(10));
        dirty.markSubtree("docs/new", 100);
        dirty.markSubtree("", 100);
        assertTrue(dirty.awaitSignal(10));
        DirtyPaths.Batch batch = dirty.drain(0, 0, 100);
        assertEquals(Set.of("docs/new"), batch.subtrees());
        assertTrue(batch.everything());
        assertTrue(dirty.drain(0, 0, 200).isEmpty());
    }
}
