package io.fginc.syncr.format;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.ActorKey;
import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.KeyHierarchy;
import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.crypto.SecretBytes;
import io.fginc.syncr.crypto.UnsupportedFormatException;
import io.fginc.syncr.model.Version;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** A checkpoint covers one author, is numbered, and may hold versions without their content. */
class CheckpointTest {

    private static final byte[] LAST = Sha256.of(new byte[] {1});
    private static final byte[] BEFORE = Sha256.of(new byte[] {2});

    /** Seals {@code records} under a checkpoint root whose fields the test chooses. */
    private static Checkpoint seal(
            Fx fx, long lastSeq, long ownObjectsFrom, long count, List<ChangesetRecord> records) {
        Changeset.Written pages = Changeset.write(records, fx.sealer.forAuthor(fx.actor));
        fx.storeAll(pages.pages());
        return new Checkpoint(
                fx.repoId,
                1,
                fx.actor,
                fx.actor,
                1,
                lastSeq,
                LAST,
                Optional.empty(),
                ownObjectsFrom,
                pages.root(),
                count,
                0);
    }

    private static List<ChangesetRecord> published(Fx fx, String path, int length) throws IOException {
        byte[] bytes = Fx.bytes(length, length);
        Version version = fx.fileVersion(path, bytes);
        RepositoryWriter.PublishSet set = new RepositoryWriter(fx.sealer, fx.key)
                .write(
                        fx.repoId,
                        1,
                        fx.actor,
                        version.dot().sequence(),
                        Optional.empty(),
                        List.of(RepositoryWriter.Entry.file(version, ByteSource.of(bytes))),
                        0);
        fx.storeAll(set.uploadOrder());
        return set.records();
    }

    private static void refused(Fx fx, Checkpoint checkpoint, String why) {
        FormatException e = assertThrows(
                FormatException.class,
                () -> new RepositoryReader(fx.sealer).readCheckpointRecords(fx.fetcher, checkpoint));
        assertTrue(e.getMessage().contains(why), e.getMessage());
    }

    @Test
    void aWrittenCheckpointReadsBackWithEveryVersion() throws IOException {
        Fx fx = new Fx(401);
        List<ChangesetRecord> records = new ArrayList<>(published(fx, "kept.txt", 70 * Fx.SIZE.payloadCapacity()));
        records.add(ChangesetRecord.withoutContent(fx.fileVersion("given-up.txt", new byte[] {1, 2, 3})));
        records.add(ChangesetRecord.of(fx.tombstone("gone.txt")));
        RepositoryWriter.CheckpointSet set = new RepositoryWriter(fx.sealer, fx.key)
                .writeCheckpoint(fx.repoId, 1, 4, Optional.of(BEFORE), 9, LAST, records, 1234L);
        fx.storeAll(set.uploadOrder());

        RepositoryReader reader = new RepositoryReader(fx.sealer);
        RepositoryReader.ReadCheckpoint read = reader.readCheckpoint(fx.fetcher, fx.actor, 4);
        Checkpoint back = read.checkpoint().orElseThrow();
        assertEquals(fx.actor, back.subject());
        assertEquals(fx.actor, back.writer());
        assertEquals(4, back.number());
        assertEquals(9, back.lastSeq());
        assertArrayEquals(LAST, back.lastHash());
        assertArrayEquals(BEFORE, back.previousHash().orElseThrow());
        assertEquals(1, back.ownObjectsFrom());
        assertEquals("checkpoints/" + fx.actor.encoded(), back.namespace());
        assertEquals("00000000000000000004", back.name());
        assertArrayEquals(set.root().hash(), read.wireHash());
        List<ChangesetRecord> versions = reader.readCheckpointRecords(fx.fetcher, back);
        assertEquals(
                records.stream().map(ChangesetRecord::version).toList(),
                versions.stream().map(ChangesetRecord::version).toList());
        assertEquals(
                records.getFirst().manifest().orElseThrow().entries(),
                versions.getFirst().manifest().orElseThrow().entries());
        assertTrue(versions.get(0).contentKept());
        assertFalse(versions.get(1).contentKept());
        assertEquals(3, versions.get(1).version().content().length());
        assertTrue(Changeset.references(back.changesetRoot(), fx.fetcher, fx.sealer)
                .contains(records.get(0)
                        .manifest()
                        .orElseThrow()
                        .entries()
                        .getFirst()
                        .object()));
    }

    @Test
    void impossibleFieldsAndTrailingBytesAreRefused() {
        Fx fx = new Fx(402);
        ObjectRef root = new ObjectRef(Identifier.random(fx.random), BEFORE);
        for (long[] bad :
                new long[][] {{0, 1, 1}, {1, 0, 1}, {1, 5, 7}, {1, 5, 0}, {1, Long.MAX_VALUE, Long.MIN_VALUE}}) {
            assertThrows(
                    FormatException.class,
                    () -> new Checkpoint(
                            fx.repoId,
                            1,
                            fx.actor,
                            fx.actor,
                            bad[0],
                            bad[1],
                            LAST,
                            Optional.empty(),
                            bad[2],
                            root,
                            0,
                            0),
                    Arrays.toString(bad));
        }
        byte[] bytes =
                new Checkpoint(fx.repoId, 1, fx.actor, fx.actor, 1, 5, LAST, Optional.empty(), 6, root, 0, 0).encode();
        assertEquals(5, Checkpoint.decode(bytes).checkpoint().orElseThrow().lastSeq());
        assertThrows(FormatException.class, () -> Checkpoint.decode(Arrays.copyOf(bytes, bytes.length + 1)));
        assertThrows(FormatException.class, () -> Checkpoint.decode(Arrays.copyOf(bytes, bytes.length - 1)));
        byte[] newer = bytes.clone();
        ByteBuffer.wrap(newer).putInt(Identifier.LENGTH + 2, 3);
        assertTrue(assertThrows(UnsupportedFormatException.class, () -> Checkpoint.decode(newer))
                .newer());
    }

    @Test
    void theLayoutOfSyncr04OnlyGivesItsObjects() {
        Fx fx = new Fx(403);
        ObjectRef root = new ObjectRef(Identifier.random(fx.random), BEFORE);
        ByteBuffer old = ByteBuffer.allocate(54 + 2 * 56 + ObjectRef.LENGTH + 16);
        old.put(fx.repoId.bytes()).putShort((short) 2).putInt(0).putInt(1).put(fx.actor.bytes());
        old.putLong(7).putInt(2);
        for (int i = 0; i < 2; i++)
            old.put(Identifier.random(fx.random).bytes()).putLong(3).put(LAST);
        root.write(old);
        old.putLong(42).putLong(1234);
        Checkpoint.Decoded decoded = Checkpoint.decode(old.array());
        assertTrue(decoded.checkpoint().isEmpty(), "it covers several authors, so its commits are read instead");
        assertEquals(root, decoded.changesetRoot());
        assertEquals(fx.actor, decoded.writer());
        old.putInt(50, Integer.MAX_VALUE);
        assertThrows(FormatException.class, () -> Checkpoint.decode(old.array()));
    }

    @Test
    void aCheckpointWrittenByAnotherDeviceIsRefused() {
        Fx fx = new Fx(404);
        ActorKey other = ActorKey.generate(fx.random);
        ObjectRef root = new ObjectRef(Identifier.random(fx.random), BEFORE);
        for (Identifier writer : List.of(fx.actor, other.actor())) {
            Checkpoint forged =
                    new Checkpoint(fx.repoId, 1, writer, fx.actor, 1, 5, LAST, Optional.empty(), 1, root, 0, 0);
            fx.store(fx.sealer.sealAt(
                    ObjectKind.CHECKPOINT,
                    forged.namespace(),
                    forged.name(),
                    SignedRecord.sign(other, ObjectKind.CHECKPOINT, forged.encode())));
            assertThrows(
                    FormatException.class,
                    () -> new RepositoryReader(fx.sealer).readCheckpoint(fx.fetcher, fx.actor, 1),
                    "written by " + writer);
        }
    }

    @Test
    void aCheckpointStoredUnderAnotherNumberIsRefused() {
        Fx fx = new Fx(405);
        ObjectRef root = new ObjectRef(Identifier.random(fx.random), BEFORE);
        Checkpoint first =
                new Checkpoint(fx.repoId, 1, fx.actor, fx.actor, 1, 5, LAST, Optional.empty(), 1, root, 0, 0);
        fx.store(fx.sealer.sealAt(
                ObjectKind.CHECKPOINT,
                first.namespace(),
                Checkpoint.name(2),
                SignedRecord.sign(fx.key, ObjectKind.CHECKPOINT, first.encode())));
        assertThrows(
                FormatException.class, () -> new RepositoryReader(fx.sealer).readCheckpoint(fx.fetcher, fx.actor, 2));
    }

    @Test
    void versionsOutsideTheCoveredHistoryAreRefused() throws IOException {
        Fx fx = new Fx(406);
        List<ChangesetRecord> records = new ArrayList<>(published(fx, "a.txt", 10));
        records.addAll(published(fx, "b.txt", 20));
        assertEquals(
                2,
                new RepositoryReader(fx.sealer)
                        .readCheckpointRecords(fx.fetcher, seal(fx, 2, 1, 2, records))
                        .size());
        refused(fx, seal(fx, 1, 1, 2, records), "outside the history");
        refused(fx, seal(fx, 2, 1, 3, records), "instead of");
        refused(fx, seal(fx, 2, 1, 2, List.of(records.get(0), records.get(0))), "repeats");
        List<ChangesetRecord> foreign = published(new Fx(407), "c.txt", 10);
        refused(fx, seal(fx, 2, 1, 1, foreign), "outside the history");
    }

    @Test
    void anObjectOfAnotherDeviceIsRefusedWhereTheAuthorSaysItUsesNone() throws IOException {
        Fx fx = new Fx(408);
        byte[] bytes = {1, 2, 3};
        Version version = fx.fileVersion("borrowed.txt", bytes);
        SealedObject foreign = fx.sealer.forAuthor(Identifier.random(fx.random)).seal(ObjectKind.DATA, bytes);
        ChangesetRecord borrowed = ChangesetRecord.of(
                version, new FileManifest(3, Sha256.of(bytes), List.of(new ManifestEntry(foreign.ref(), 0, 3))));
        refused(fx, seal(fx, 1, 1, 1, List.of(borrowed)), "another device");
        assertEquals(
                1,
                new RepositoryReader(fx.sealer)
                        .readCheckpointRecords(fx.fetcher, seal(fx, 1, 2, 1, List.of(borrowed)))
                        .size(),
                "a history begun with syncr 0.4 may share data up to the commit it names");
        assertEquals(
                2,
                new RepositoryWriter(fx.sealer, fx.key)
                        .writeCheckpoint(fx.repoId, 1, 1, Optional.empty(), 1, LAST, List.of(borrowed), 0)
                        .checkpoint()
                        .ownObjectsFrom(),
                "and the writer says so");

        Changeset.Written pages = Changeset.write(List.of(borrowed), fx.sealer.forAuthor(fx.actor));
        fx.storeAll(pages.pages());
        Commit commit = new Commit(fx.repoId, 1, fx.actor, 1, Optional.empty(), pages.root(), pages.dependencies(), 0);
        assertThrows(
                FormatException.class,
                () -> new RepositoryReader(fx.sealer).readChangeset(fx.fetcher, commit),
                "a commit too");
        Commit undeclared = new Commit(fx.repoId, 1, fx.actor, 1, Optional.empty(), pages.root(), List.of(), 0);
        assertThrows(
                FormatException.class,
                () -> new RepositoryReader(fx.sealer).readChangeset(fx.fetcher, undeclared),
                "also when its dependency list leaves the object out");
        Commit old =
                new Commit(fx.repoId, 1, fx.actor, 1, Optional.empty(), pages.root(), pages.dependencies(), 0, false);
        Commit back = Commit.decode(old.encode());
        assertFalse(back.ownObjects());
        assertEquals(
                1,
                new RepositoryReader(fx.sealer).readChangeset(fx.fetcher, back).size());
    }

    @Test
    void onlyACheckpointMayLeaveContentOut() {
        Fx fx = new Fx(409);
        ChangesetRecord empty = ChangesetRecord.withoutContent(fx.fileVersion("a.txt", new byte[] {1}));
        Changeset.Written pages = Changeset.write(List.of(empty), fx.sealer.forAuthor(fx.actor));
        fx.storeAll(pages.pages());
        Commit commit = new Commit(fx.repoId, 1, fx.actor, 1, Optional.empty(), pages.root(), List.of(), 0);
        assertThrows(FormatException.class, () -> new RepositoryReader(fx.sealer).readChangeset(fx.fetcher, commit));
    }

    @Test
    void aNameSaysWhoUploadedTheObjectInEveryEpochOfTheRing() {
        Fx fx = new Fx(410);
        Identifier other = Identifier.random(fx.random);
        Identifier name = fx.sealer
                .forAuthor(fx.actor)
                .seal(ObjectKind.DATA, new byte[1])
                .ref()
                .name();
        assertTrue(fx.sealer.uploadedBy(fx.actor, name));
        assertFalse(fx.sealer.uploadedBy(other, name));
        Identifier plain = fx.sealer.seal(ObjectKind.DATA, new byte[1]).ref().name();
        assertFalse(fx.sealer.uploadedBy(fx.actor, plain));
        KeyHierarchy older = KeyHierarchy.forEpoch(fx.repoId, SecretBytes.adopt(fx.random.bytes(32)));
        KeyHierarchy newer = KeyHierarchy.forEpoch(fx.repoId, SecretBytes.adopt(fx.random.bytes(32)));
        Identifier before = new ObjectSealer(older, Fx.SIZE, fx.random)
                .forAuthor(fx.actor)
                .seal(ObjectKind.DATA, new byte[1])
                .ref()
                .name();
        assertTrue(new ObjectSealer(List.of(newer, older), Fx.SIZE, fx.random).uploadedBy(fx.actor, before));
        assertFalse(new ObjectSealer(newer, Fx.SIZE, fx.random).uploadedBy(fx.actor, before));
    }
}
