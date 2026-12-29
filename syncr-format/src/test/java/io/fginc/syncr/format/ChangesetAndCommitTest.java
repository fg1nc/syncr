package io.fginc.syncr.format;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.model.Version;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** FORMAT.md section 8: records, manifest continuation, changeset trees, commit roots, and the writer/reader facades. */
class ChangesetAndCommitTest {

    private static final int P = Fx.SIZE.payloadCapacity();

    private RepositoryWriter.PublishSet publish(Fx fx, List<RepositoryWriter.Entry> entries) throws IOException {
        RepositoryWriter.PublishSet set = new RepositoryWriter(fx.sealer, fx.key)
                .write(fx.repoId, 1, fx.actor, 1, Optional.empty(), entries, 1_700_000_000_000L);
        fx.storeAll(set.uploadOrder());
        return set;
    }

    @Test
    void aSmallCommitRoundTripsThroughTheFacades() throws IOException {
        Fx fx = new Fx(21);
        byte[] a = Fx.bytes(1, 500);
        byte[] b = Fx.bytes(2, P + 3);
        Version va = fx.fileVersion("docs/a.txt", a);
        Version vb = fx.fileVersion("img/b.bin", b);
        Version t = fx.tombstone("old.txt");
        RepositoryWriter.PublishSet set = publish(
                fx,
                List.of(
                        RepositoryWriter.Entry.file(va, ByteSource.of(a)),
                        RepositoryWriter.Entry.file(vb, ByteSource.of(b)),
                        RepositoryWriter.Entry.of(t)));

        assertEquals(ObjectKind.COMMIT, set.uploadOrder().getLast().kind(), "commit root uploads last");
        set.uploadOrder().forEach(o -> assertEquals(Fx.SIZE.b(), o.bytes().length));
        assertEquals("commits/" + fx.actor.encoded() + "/0", set.commit().namespace());
        assertEquals("00000000000000000001", set.commit().name());

        RepositoryReader reader = new RepositoryReader(fx.sealer);
        RepositoryReader.ReadCommit read = reader.readCommit(fx.fetcher, fx.actor, 1);
        assertEquals(set.record(), read.commit());
        assertTrue(reader.dependenciesComplete(fx.fetcher, read.commit()));
        assertEquals(2, read.commit().dependencies().size(), "b's full segment, plus one pack holding a and b's tail");

        List<ChangesetRecord> records = reader.readChangeset(fx.fetcher, read.commit());
        assertEquals(
                List.of(va, vb, t),
                records.stream().map(ChangesetRecord::version).toList());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        reader.restore(fx.fetcher, records.get(1).manifest().orElseThrow(), out);
        assertArrayEquals(b, out.toByteArray());
    }

    @Test
    void streamingWriteHandsOverDataThenPagesThenTheCommitAndBuffersNothing() throws IOException {
        Fx fx = new Fx(9);
        byte[] big = Fx.bytes(90, 3 * P + 5);
        byte[] small = Fx.bytes(91, 100);
        Version vb = fx.fileVersion("big.bin", big);
        Version vs = fx.fileVersion("small.txt", small);
        List<RepositoryWriter.Entry> entries = List.of(
                RepositoryWriter.Entry.file(vb, ByteSource.of(big)),
                RepositoryWriter.Entry.file(vs, ByteSource.of(small)),
                RepositoryWriter.Entry.of(fx.tombstone("gone")));
        List<SealedObject> streamed = new ArrayList<>();
        RepositoryWriter.Publication publication = new RepositoryWriter(fx.sealer, fx.key)
                .write(fx.repoId, 1, fx.actor, 1, Optional.empty(), entries, 1_700_000_000_000L, streamed::add);
        // 3 full segments, one pack for the two tails, one changeset leaf, the commit root
        assertEquals(6, streamed.size());
        assertEquals(6, publication.objects());
        for (int i = 0; i < 4; i++) {
            assertEquals(ObjectKind.DATA, streamed.get(i).kind(), "data objects first");
        }
        assertEquals(ObjectKind.CHANGESET, streamed.get(4).kind());
        assertEquals(ObjectKind.COMMIT, streamed.getLast().kind(), "commit root uploads last");
        assertEquals(3, publication.records().size());
        assertEquals(publication.record().name(), streamed.getLast().name());
        streamed.forEach(fx::store);
        RepositoryReader reader = new RepositoryReader(fx.sealer);
        RepositoryReader.ReadCommit read = reader.readCommit(fx.fetcher, fx.actor, 1);
        assertEquals(publication.record(), read.commit());
        List<ChangesetRecord> records = reader.readChangeset(fx.fetcher, read.commit());
        assertEquals(3, records.size());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        reader.restore(fx.fetcher, records.getFirst().manifest().orElseThrow(), out);
        assertArrayEquals(big, out.toByteArray());
    }

    @Test
    void manifestContinuationPagesAreWrittenReadAndVerified() throws IOException {
        Fx fx = new Fx(22);
        int segments = Limits.INLINE_MANIFEST_ENTRIES + 5;
        byte[] big = Fx.bytes(3, segments * P);
        Version v = fx.fileVersion("big.bin", big);
        RepositoryWriter.PublishSet set = publish(fx, List.of(RepositoryWriter.Entry.file(v, ByteSource.of(big))));
        long manifestPages = set.objects().stream()
                .filter(o -> o.kind() == ObjectKind.MANIFEST)
                .count();
        assertEquals(1, manifestPages, "five overflow entries fit one continuation page");
        assertEquals(segments + 1, set.record().dependencies().size(), "data objects plus the manifest page");

        RepositoryReader reader = new RepositoryReader(fx.sealer);
        List<ChangesetRecord> records = reader.readChangeset(fx.fetcher, set.record());
        assertEquals(
                segments, records.getFirst().manifest().orElseThrow().entries().size());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        reader.restore(fx.fetcher, records.getFirst().manifest().orElseThrow(), out);
        assertArrayEquals(big, out.toByteArray());

        SealedObject page = set.objects().stream()
                .filter(o -> o.kind() == ObjectKind.MANIFEST)
                .findFirst()
                .orElseThrow();
        byte[] damaged = page.bytes();
        damaged[100] ^= 1;
        fx.store.put(page.namespace() + "/" + page.name(), damaged);
        assertThrows(FormatException.class, () -> reader.readChangeset(fx.fetcher, set.record()));
        assertFalse(reader.dependenciesComplete(fx.fetcher, set.record()));
    }

    @Test
    void manyRecordsProduceATwoLevelChangeset() throws IOException {
        Fx fx = new Fx(23);
        List<RepositoryWriter.Entry> entries = new ArrayList<>();
        for (int i = 0; i < 4000; i++) {
            entries.add(RepositoryWriter.Entry.of(
                    fx.tombstone("dir/" + i + "/some/reasonably/long/path/to/a/file-" + i + ".txt")));
        }
        RepositoryWriter.PublishSet set = publish(fx, entries);
        long pages = set.objects().stream()
                .filter(o -> o.kind() == ObjectKind.CHANGESET)
                .count();
        assertTrue(pages >= 3, "several leaves plus an interior page: " + pages);
        List<ChangesetRecord> records = new RepositoryReader(fx.sealer).readChangeset(fx.fetcher, set.record());
        assertEquals(4000, records.size());
        assertEquals(entries.get(777).version(), records.get(777).version());
    }

    @Test
    void recordsCarryVectorsParentsAndAttributesExactly() {
        Fx fx = new Fx(24);
        Version v = fx.fileVersion("x.txt", new byte[3]);
        FileManifest m = new FileManifest(
                3,
                Sha256.of(new byte[3]),
                List.of(new ManifestEntry(
                        fx.sealer.seal(ObjectKind.DATA, new byte[3]).ref(), 0, 3)));
        byte[] encoded = RecordCodec.encode(v, Optional.of(m), m.entries(), Optional.empty());
        RecordCodec.Encoded decoded = RecordCodec.decode(java.nio.ByteBuffer.wrap(encoded));
        assertEquals(v, decoded.version());
        assertEquals(m.entries(), decoded.inline());
        assertEquals(1, decoded.segmentCount());
    }

    @Test
    void bytesThatChangedSinceCaptureAreRefused() {
        Fx fx = new Fx(25);
        Version v = fx.fileVersion("x.txt", Fx.bytes(9, 100));
        assertThrows(
                FormatException.class,
                () -> new RepositoryWriter(fx.sealer, fx.key)
                        .write(
                                fx.repoId,
                                1,
                                fx.actor,
                                1,
                                Optional.empty(),
                                List.of(RepositoryWriter.Entry.file(v, ByteSource.of(Fx.bytes(10, 100)))),
                                0L));
    }

    @Test
    void commitRootsAreBoundToTheirNameAndRefuseUnknownFlags() throws IOException {
        Fx fx = new Fx(26);
        RepositoryWriter.PublishSet set = publish(fx, List.of(RepositoryWriter.Entry.of(fx.tombstone("gone"))));
        RepositoryReader reader = new RepositoryReader(fx.sealer);
        assertThrows(FormatException.class, () -> reader.readCommit(fx.fetcher, fx.actor, 2), "no such commit");
        byte[] moved = set.commit().bytes();
        fx.store.put(set.commit().namespace() + "/" + ObjectSealer.commitName(2), moved);
        assertThrows(
                FormatException.class,
                () -> reader.readCommit(fx.fetcher, fx.actor, 2),
                "same bytes under another name fail");

        byte[] withFlag = set.record().encode();
        withFlag[16 + 2 + 3] |= 2;
        assertThrows(FormatException.class, () -> Commit.decode(withFlag));
        assertEquals(set.record(), Commit.decode(set.record().encode()));
    }
}
