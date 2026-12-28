package io.fginc.syncr.model;

import static io.fginc.syncr.model.Fixtures.A;
import static io.fginc.syncr.model.Fixtures.B;
import static io.fginc.syncr.model.Fixtures.create;
import static io.fginc.syncr.model.Fixtures.delete;
import static io.fginc.syncr.model.Fixtures.edit;
import static io.fginc.syncr.model.Fixtures.heads;
import static io.fginc.syncr.model.Fixtures.history;
import static io.fginc.syncr.model.Fixtures.resolve;
import static io.fginc.syncr.model.Fixtures.vector;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** PROTOCOL.md section 4: edit/delete races, delete after edit, delete then recreate. */
class EditDeleteTest {

    private final Version v1 = create("v1", A, 1, "start");

    @Test
    void concurrentEditAndDeleteKeepBothAndShowTheContent() {
        Version a2 = edit("a2", v1, A, 2, "A keeps working");
        Version bDel = delete("b-del", v1, B, 1);

        PathHistory history = history(v1, a2, bDel);
        assertEquals(Set.of("a2", "b-del"), heads(history));

        Projection projection = Projection.of(history.heads());
        assertEquals(
                "a2",
                projection.normalPath().orElseThrow().representative().id().value(),
                "content beats the tombstone at the normal path");
        assertEquals(1, projection.conflicts().size());
        assertTrue(projection.conflicts().getFirst().isTombstone());
    }

    @Test
    void deleteAfterObservingTheEditSupersedesIt() {
        Version a2 = edit("a2", v1, A, 2, "A keeps working");
        Version bDel = delete("b-del", a2, B, 1);
        assertEquals(vector(A, 2, B, 1), bDel.vector());

        PathHistory history = history(v1, a2, bDel);
        assertEquals(Set.of("b-del"), heads(history));
        assertTrue(Projection.of(history.heads()).normalPath().isEmpty(), "nothing at the normal path");
        assertTrue(Projection.of(history.heads()).isSettled());
    }

    @Test
    void twoConcurrentDeletionsAreNotAConflictForTheUser() {
        Version aDel = delete("a-del", v1, A, 2);
        Version bDel = delete("b-del", v1, B, 1);

        PathHistory history = history(v1, aDel, bDel);
        assertEquals(Set.of("a-del", "b-del"), heads(history), "both remain logical heads");

        Projection projection = Projection.of(history.heads());
        assertTrue(projection.normalPath().isEmpty());
        assertEquals(1, projection.presented().size(), "identical tombstones present once");
        assertTrue(projection.isSettled());
    }

    @Test
    void recreationAfterTombstonesDescendsFromEveryPresentedMember() {
        Version aDel = delete("a-del", v1, A, 2);
        Version bDel = delete("b-del", v1, B, 1);
        PathHistory history = history(v1, aDel, bDel);
        Projection.PresentedHead gone =
                Projection.of(history.heads()).presented().getFirst();

        Version a3 = resolve("a3", gone.members(), A, 3, "recreated");
        assertEquals(vector(A, 3, B, 1), a3.vector());
        assertEquals(
                Set.of("a-del", "b-del"),
                a3.parents().stream().map(VersionId::value).collect(java.util.stream.Collectors.toSet()));

        history.add(a3);
        assertEquals(Set.of("a3"), heads(history));
    }

    @Test
    void directoryRecreationJoinsAllDeletionsButNeverReplacesALiveFile() {
        Version aDel = delete("a-del", v1, A, 2);
        Version bDel = delete("b-del", v1, B, 1);
        VersionId id = new VersionId("a3");
        Dot dot = new Dot(A, 3);
        Version dir = Operations.recreateDirectory(id, List.of(aDel, bDel), dot);
        assertEquals(Kind.DIRECTORY, dir.kind());
        assertEquals(vector(A, 3, B, 1), dir.vector());
        assertEquals(Set.of(aDel.id(), bDel.id()), dir.parents());
        assertEquals(Set.of("a3"), heads(history(v1, aDel, bDel, dir)));
        assertThrows(IllegalArgumentException.class, () -> Operations.recreateDirectory(id, List.of(v1), dot));
    }

    @Test
    void anOfflineEditOfTheDeletedVersionStillConflictsWithTheRecreation() {
        Version aDel = delete("a-del", v1, A, 2);
        Version a3 = resolve("a3", List.of(aDel), A, 3, "recreated");
        Version cOffline = edit("c1", v1, new ActorId("C"), 1, "C never saw the delete");

        assertEquals(Set.of("a3", "c1"), heads(history(v1, aDel, a3, cOffline)));
    }
}
