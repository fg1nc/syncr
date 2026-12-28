package io.fginc.syncr.state.h2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.Attributes;
import io.fginc.syncr.model.Content;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.InconsistentHistoryException;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.Operations;
import io.fginc.syncr.model.PathHistory;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Versions, outbox, inbox, journal and materialization over a real store. */
class RepositoriesTest {

    private static final ActorId A = new ActorId("A");
    private static final ActorId B = new ActorId("B");
    private static final RepositoryPath NOTES = new RepositoryPath("docs/notes.txt");

    @TempDir
    Path dir;

    private StateStore store;

    @BeforeEach
    void open() {
        store = StateStore.open(dir.resolve("root"));
    }

    @AfterEach
    void close() {
        store.close();
    }

    private static Content bytes(String text) {
        return new Content("sha256:" + text, text.length());
    }

    @Test
    void directoryLoadsOnlyDirectChildrenAndTheirCompleteHistories() {
        var prefix = "dir%_/";
        var target = new RepositoryPath(prefix + "file");
        store.transaction(tx -> {
            for (String name : List.of("dir%_", "dirAA/file", "dir%_x/file", prefix + "sub/nested", target.value())) {
                Version first = Operations.create(
                        new VersionId(name),
                        new RepositoryPath(name),
                        new Dot(A, 1),
                        bytes("first"),
                        Attributes.none());
                tx.versions().save(first);
                tx.materialization().recordApplied(first.path(), first.id(), "first");
                if (name.equals(target.value())) {
                    tx.versions()
                            .save(Operations.edit(
                                    new VersionId("a2"), first, new Dot(A, 2), bytes("a"), Attributes.none()));
                    tx.versions()
                            .save(Operations.edit(
                                    new VersionId("b1"), first, new Dot(B, 1), bytes("b"), Attributes.none()));
                }
            }
            return null;
        });
        var result = store.reader().directory(prefix);
        assertEquals(Set.of(target), result.histories().keySet());
        assertEquals(Set.of(target), result.materialized().keySet());
        assertEquals(3, result.histories().get(target).versions().size());
        assertEquals(2, result.histories().get(target).heads().size());
        assertEquals(
                Set.of(new RepositoryPath("dir%_")),
                store.reader().directory("").histories().keySet());
    }

    @Test
    void versionsRoundTripAndTheModelRecomputesHeads() {
        Version b1 = Operations.create(
                new VersionId("b1"),
                NOTES,
                new Dot(B, 1),
                bytes("draft"),
                Attributes.of(Map.of("mode", "0644", "mtime", "1700000000")));
        Version a1 = Operations.edit(new VersionId("a1"), b1, new Dot(A, 1), bytes("A's take"), Attributes.none());
        Version b2 = Operations.edit(new VersionId("b2"), b1, new Dot(B, 2), bytes("B's take"), Attributes.none());
        Version a2 = Operations.edit(new VersionId("a2"), b2, new Dot(A, 2), bytes("A on B"), Attributes.none());
        Version tomb = Operations.delete(new VersionId("t"), a2, new Dot(B, 3));

        store.transaction(tx -> {
            for (Version v : List.of(a2, tomb, b1, b2, a1)) {
                assertTrue(tx.versions().save(v));
            }
            assertFalse(tx.versions().save(a1), "identical record again is a no-op");
            return null;
        });

        PathHistory history = store.transaction(tx -> tx.versions().history(NOTES));
        Set<String> heads = history.heads().stream().map(v -> v.id().value()).collect(Collectors.toSet());
        assertEquals(Set.of("a1", "t"), heads, "branch-switch sibling survives, tombstone supersedes a2");
        assertEquals(
                b1,
                store.transaction(tx -> tx.versions().load(b1.id())).orElseThrow(),
                "attributes and vector round-trip");
        assertEquals(List.of(NOTES), store.transaction(tx -> tx.versions().paths()));

        Version clash = new Version(
                new VersionId("b1"),
                NOTES,
                Kind.FILE,
                new Dot(B, 1),
                b1.vector(),
                Set.of(),
                bytes("other"),
                Attributes.none());
        assertThrows(
                InconsistentHistoryException.class,
                () -> store.transaction(tx -> tx.versions().save(clash)));
    }

    @Test
    void groupedReadsRespectTheAppliedPredecessorAndPreserveClocksAndParents() {
        Version first = Operations.create(new VersionId("a1"), NOTES, new Dot(A, 1), bytes("a"), Attributes.none());
        Version other = Operations.create(new VersionId("b1"), NOTES, new Dot(B, 1), bytes("b"), Attributes.none());
        Version merged = Operations.resolve(
                new VersionId("a2"), List.of(first, other), new Dot(A, 2), bytes("merged"), Attributes.none());
        Version newest = Operations.delete(new VersionId("a3"), merged, new Dot(A, 3));
        var entries = List.of(
                new ManifestRepository.Entry("z", 1, 2, "hash1"), new ManifestRepository.Entry("a", 0, 4, "hash2"));
        store.transaction(tx -> {
            for (Version v : List.of(newest, merged, first, other))
                tx.versions().save(v);
            tx.manifests().save(merged.id(), entries);
            tx.materialization()
                    .recordApplied(NOTES, merged.id(), merged.content().digest());
            tx.materialization().recordObserved(new RepositoryPath("observed-only"), "digest", 1, 3);
            return null;
        });
        var reader = store.reader();
        var index = reader.snapshot();
        assertEquals(Map.of(NOTES, merged), reader.appliedVersions());
        assertEquals(2, reader.materialized().size());
        assertEquals(Set.of(newest), index.histories().get(NOTES).heads());
        assertEquals(
                Set.of(first, other, merged, newest),
                Set.copyOf(index.histories().get(NOTES).versions()));
        assertEquals(Map.of(merged.id(), entries), index.manifests());
        assertEquals(entries, reader.manifest(merged.id()));
        assertEquals(List.of(), reader.manifest(first.id()));
    }

    @Test
    void nestedReaderCannotRollBackAReservationAndFailedReadsReleaseTheConnection() {
        store.transaction(tx -> {
            tx.reserve();
            assertThrows(StateException.class, () -> store.reader().projection());
            return null;
        });
        assertEquals(1, store.lastReserved());
        assertThrows(
                StateException.class,
                () -> store.query(tx -> {
                    throw new java.sql.SQLException("injected read failure");
                }));
        assertEquals(2, (long) store.transaction(tx -> tx.reserve().sequence()));
    }

    @Test
    void anIntentAndItsSequenceCommitTogetherOrNotAtAll() {
        assertThrows(
                IllegalStateException.class,
                () -> store.transaction(tx -> {
                    tx.outbox().createIntent("will fail");
                    throw new IllegalStateException("crash after reservation, before commit");
                }));
        assertEquals(0, store.lastReserved());
        assertTrue(store.transaction(tx -> tx.outbox().unfinished()).isEmpty());

        Outbox.Job job = store.transaction(tx -> tx.outbox().createIntent("notes.txt edit"));
        assertEquals(1, job.dot().sequence());
        assertEquals(store.actor(), job.dot().actor());
        assertEquals(1, store.lastReserved());
        assertEquals(List.of(job), store.transaction(tx -> tx.outbox().unfinished()));
    }

    @Test
    void outboxFollowsThePublicationStateMachine() {
        Outbox.Job job = store.transaction(tx -> tx.outbox().createIntent("x"));
        long id = job.id();
        store.transaction(tx -> tx.outbox().advance(id, Outbox.State.READY, "spooled"));
        store.transaction(tx -> tx.outbox().advance(id, Outbox.State.UPLOADING, "3/7"));
        store.transaction(tx -> tx.outbox().advance(id, Outbox.State.UPLOADING, "7/7"));
        assertThrows(
                StateException.class,
                () -> store.transaction(tx -> tx.outbox().advance(id, Outbox.State.PUBLISHED, "skip")));
        store.transaction(tx -> tx.outbox().advance(id, Outbox.State.VERIFIED, null));
        store.transaction(tx -> tx.outbox().advance(id, Outbox.State.PUBLISHING, "root put"));
        store.transaction(tx -> tx.outbox().advance(id, Outbox.State.PUBLISHED, null));
        assertTrue(store.transaction(tx -> tx.outbox().unfinished()).isEmpty());
        assertThrows(
                StateException.class,
                () -> store.transaction(tx -> tx.outbox().advance(id, Outbox.State.ABANDONED, null)));
    }

    @Test
    void discoveryAndCursorAdvanceTogether() {
        assertThrows(
                IllegalStateException.class,
                () -> store.transaction(tx -> {
                    tx.inbox().discover(List.of("c1", "c2"), "commits", "page-2");
                    throw new IllegalStateException("crash before commit");
                }));
        assertTrue(store.transaction(tx -> tx.inbox().cursor("commits")).isEmpty());
        assertTrue(store.transaction(tx -> tx.inbox().pending()).isEmpty());

        assertEquals(2, (int) store.transaction(tx -> tx.inbox().discover(List.of("c1", "c2"), "commits", "page-2")));
        assertEquals(
                1,
                (int) store.transaction(tx -> tx.inbox().discover(List.of("c2", "c3"), "commits", "page-3")),
                "known ids are not reset");
        assertEquals(
                "page-3", store.transaction(tx -> tx.inbox().cursor("commits")).orElseThrow());
        assertEquals(
                List.of("c1", "c2", "c3"),
                store.transaction(tx -> tx.inbox().pending()).stream()
                        .map(Inbox.Entry::commitId)
                        .toList());

        store.transaction(tx -> tx.inbox().advance("c1", Inbox.State.FETCHED, null));
        store.transaction(tx -> tx.inbox().advance("c1", Inbox.State.PENDING_DEPENDENCIES, "needs c0"));
        store.transaction(tx -> tx.inbox().advance("c1", Inbox.State.FETCHED, null));
        store.transaction(tx -> tx.inbox().advance("c1", Inbox.State.INDEXED, null));
        assertThrows(
                StateException.class,
                () -> store.transaction(tx -> tx.inbox().advance("c2", Inbox.State.INDEXED, null)));
        assertEquals(
                List.of("c2", "c3"),
                store.transaction(tx -> tx.inbox().pending()).stream()
                        .map(Inbox.Entry::commitId)
                        .toList());
    }

    @Test
    void journalRecordsEveryStepBeforeItsSideEffect() {
        ApplyJournal.Entry planned =
                store.transaction(tx -> tx.journal().plan(NOTES, new VersionId("a2"), "sha256:old"));
        long id = planned.id();
        store.transaction(tx -> tx.journal().advance(id, ApplyJournal.State.STAGED, ".syncr/stage/1"));
        store.transaction(tx -> tx.journal().advance(id, ApplyJournal.State.LOCAL_CHANGED, ".syncr/stage/1"));
        assertThrows(
                StateException.class,
                () -> store.transaction(tx -> tx.journal().advance(id, ApplyJournal.State.REPLACING, null)));
        store.transaction(tx -> tx.journal().advance(id, ApplyJournal.State.PLANNED, null));
        store.transaction(tx -> tx.journal().advance(id, ApplyJournal.State.STAGED, ".syncr/stage/2"));
        store.transaction(tx -> tx.journal().advance(id, ApplyJournal.State.CHECKED, ".syncr/stage/2"));
        store.transaction(tx -> tx.journal().advance(id, ApplyJournal.State.REPLACING, ".syncr/stage/2"));
        assertEquals(1, store.transaction(tx -> tx.journal().unfinished()).size(), "a restart must inspect REPLACING");
        store.transaction(tx -> tx.journal().advance(id, ApplyJournal.State.MATERIALIZED, null));
        assertTrue(store.transaction(tx -> tx.journal().unfinished()).isEmpty());
    }

    @Test
    void observedAndAppliedStayDistinct() {
        store.transaction(tx -> {
            tx.materialization().recordApplied(NOTES, new VersionId("a1"), "sha256:one");
            tx.materialization().recordObserved(NOTES, "sha256:one", 3, 1000);
            return null;
        });
        assertTrue(store.transaction(tx -> tx.materialization().dirty()).isEmpty());

        store.transaction(tx -> {
            tx.materialization().recordObserved(NOTES, "sha256:two", 3, 2000);
            return null;
        });
        List<Materialization.Row> dirty =
                store.transaction(tx -> tx.materialization().dirty());
        assertEquals(1, dirty.size());
        assertEquals(
                new VersionId("a1"),
                dirty.getFirst().appliedVersion(),
                "the edit's parent is still the applied version");
        assertTrue(dirty.getFirst().isDirty());

        RepositoryPath fresh = new RepositoryPath("new.txt");
        store.transaction(tx -> {
            tx.materialization().recordObserved(fresh, "sha256:n", 1, 1);
            return null;
        });
        assertEquals(2, store.transaction(tx -> tx.materialization().dirty()).size(), "never applied counts as dirty");
    }
}
