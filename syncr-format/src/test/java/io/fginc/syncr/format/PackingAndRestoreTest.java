package io.fginc.syncr.format;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.FormatException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** FORMAT.md section 7: boundary sizes, packing, byte-exact restoration, every object exactly B. */
class PackingAndRestoreTest {

    private static final int P = Fx.SIZE.payloadCapacity();

    private record Packed(Fx fx, List<FileManifest> manifests, List<SealedObject> objects) {}

    private static Packed pack(long seed, int... sizes) throws IOException {
        Fx fx = new Fx(seed);
        List<SealedObject> objects = new ArrayList<>();
        DataPacker packer = new DataPacker(fx.sealer, objects::add);
        List<DataPacker.Handle> handles = new ArrayList<>();
        for (int i = 0; i < sizes.length; i++) {
            handles.add(packer.addFile(ByteSource.of(Fx.bytes(seed * 100 + i, sizes[i]))));
        }
        packer.finish();
        fx.storeAll(objects);
        List<FileManifest> manifests = new ArrayList<>();
        handles.forEach(h -> manifests.add(h.manifest()));
        return new Packed(fx, manifests, objects);
    }

    private static byte[] restore(Fx fx, FileManifest manifest) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new RepositoryReader(fx.sealer).restore(fx.fetcher, manifest, out);
        return out.toByteArray();
    }

    @Test
    void fullSegmentsReachTheSinkBeforeTheFileIsFinished() throws IOException {
        Fx fx = new Fx(41);
        List<SealedObject> seen = new ArrayList<>();
        DataPacker packer = new DataPacker(fx.sealer, seen::add);
        packer.addFile(ByteSource.of(Fx.bytes(4100, 2 * P + 1)));
        assertEquals(2, seen.size(), "both full segments were handed over while the file was read");
        packer.addFile(ByteSource.of(Fx.bytes(4101, P)));
        assertEquals(3, seen.size(), "a P-sized file is one object of its own");
        packer.finish();
        assertEquals(4, seen.size(), "finish seals the pack holding the first file's tail");
    }

    @Test
    void aSinkThatFailsStopsThePackerWithItsException() {
        Fx fx = new Fx(42);
        DataPacker packer = new DataPacker(fx.sealer, o -> {
            throw new IOException("disk full");
        });
        IOException e = assertThrows(IOException.class, () -> packer.addFile(ByteSource.of(Fx.bytes(4200, P))));
        assertEquals("disk full", e.getMessage());
    }

    @TestFactory
    Stream<DynamicTest> boundarySizesRestoreExactlyWithTheExpectedObjectCount() {
        record Case(String name, int size, int expectedObjects) {}
        List<Case> cases = List.of(
                new Case("empty-file", 0, 0),
                new Case("one-byte", 1, 1),
                new Case("p-minus-one", P - 1, 1),
                new Case("p-exact", P, 1),
                new Case("p-plus-one", P + 1, 2),
                new Case("three-p-plus-17", 3 * P + 17, 4));
        return cases.stream()
                .map(c -> DynamicTest.dynamicTest(c.name(), () -> {
                    Packed packed = pack(c.size() + 7, c.size());
                    assertEquals(c.expectedObjects(), packed.objects().size());
                    packed.objects()
                            .forEach(o -> assertEquals(Fx.SIZE.b(), o.bytes().length, "every object is B bytes"));
                    byte[] original = Fx.bytes((c.size() + 7) * 100, c.size());
                    assertArrayEquals(
                            original, restore(packed.fx(), packed.manifests().getFirst()));
                    assertEquals(c.size(), packed.manifests().getFirst().fileLength());
                }));
    }

    @Test
    void packedRestoreReusesOnlyMatchingReferencesAndStillVerifiesEachFile() throws IOException {
        Packed packed = pack(43, 7, 9);
        Fx fx = packed.fx();
        int[] reads = {0};
        var reader = new RepositoryReader(fx.sealer);
        try (var batch = reader.packedRestore((namespace, name) -> {
            reads[0]++;
            return fx.fetcher.fetch(namespace, name);
        })) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            batch.restore(packed.manifests().getFirst(), out);
            assertArrayEquals(Fx.bytes(4300, 7), out.toByteArray());
            out.reset();
            FileManifest second = packed.manifests().getLast();
            batch.restore(second, out);
            assertArrayEquals(Fx.bytes(4301, 9), out.toByteArray());
            assertEquals(1, reads[0]);

            out.reset();
            ManifestEntry part = second.entries().getFirst();
            ObjectRef bad = new ObjectRef(part.object().name(), new byte[32]);
            FileManifest wrongRef =
                    new FileManifest(9, second.digest(), List.of(new ManifestEntry(bad, part.offset(), 9)));
            assertThrows(FormatException.class, () -> batch.restore(wrongRef, out));
            assertEquals(2, reads[0]);
            FileManifest wrongDigest = new FileManifest(9, new byte[32], second.entries());
            assertThrows(FormatException.class, () -> batch.restore(wrongDigest, out));
            FileManifest outOfBounds = new FileManifest(
                    9, second.digest(), List.of(new ManifestEntry(part.object(), Integer.MAX_VALUE, 9)));
            assertThrows(FormatException.class, () -> batch.restore(outOfBounds, out));
            assertEquals(0, out.size());
        }
    }

    @Test
    void aHundredSmallFilesShareOneObject() throws IOException {
        int[] sizes = new int[100];
        java.util.Arrays.fill(sizes, 2048);
        Packed packed = pack(11, sizes);
        assertEquals(1, packed.objects().size(), "100 × 2 KiB fit one P-byte pack");
        for (int i = 0; i < 100; i++) {
            assertArrayEquals(
                    Fx.bytes(1100 + i, 2048),
                    restore(packed.fx(), packed.manifests().get(i)));
            assertEquals(1, packed.manifests().get(i).entries().size());
            assertEquals(
                    i * 2048, packed.manifests().get(i).entries().getFirst().offset());
        }
    }

    @Test
    void aReusedTailKeepsItsOffsetAndSharedObjectEvenAfterAMiddleEdit() throws IOException {
        Packed packed = pack(19, 123, P * 3 + 13);
        FileManifest parent = packed.manifests().get(1);
        byte[] bytes = Fx.bytes(1901, P * 3 + 13);
        bytes[P + 1] ^= 1;
        List<SealedObject> frozen = new ArrayList<>();
        DataPacker packer = new DataPacker(packed.fx().sealer, frozen::add);
        var previous = Optional.of(new DataPacker.Previous(parent, packed.fx().fetcher));
        var handle = packer.addFile(ByteSource.of(bytes), previous);
        packer.finish();
        assertEquals(123, handle.manifest().entries().getLast().offset());
        assertEquals(parent.entries().getLast(), handle.manifest().entries().getLast());
        assertEquals(3, packer.reused().size());
        assertEquals(4, frozen.size());
        packed.fx().store.clear();
        packed.fx().storeAll(frozen);
        assertArrayEquals(bytes, restore(packed.fx(), handle.manifest()));
    }

    @Test
    void aRunOfMissesBacksOffAndTheNextMatchRestoresDenseComparison() throws IOException {
        Packed packed = pack(33, 8 * P);
        FileManifest parent = packed.manifests().getFirst();
        byte[] bytes = Fx.bytes(3300, 8 * P);
        for (int i = 0; i < 4; i++) bytes[i * P] ^= 1;
        List<SealedObject> frozen = new ArrayList<>();
        DataPacker packer = new DataPacker(packed.fx().sealer, frozen::add);
        var previous = Optional.of(new DataPacker.Previous(parent, packed.fx().fetcher));
        var handle = packer.addFile(ByteSource.of(bytes), previous);
        packer.finish();
        assertEquals(3, packer.reused().size());
        assertEquals(parent.entries().subList(5, 8), handle.manifest().entries().subList(5, 8));
        packed.fx().storeAll(frozen);
        assertArrayEquals(bytes, restore(packed.fx(), handle.manifest()));
    }

    @Test
    void membersAreNeverSplitAcrossObjects() throws IOException {
        int big = P - 10;
        Packed packed = pack(12, big, 20, big, 5);
        assertEquals(3, packed.objects().size(), "second member does not fit the first pack, so it starts the next");
        for (FileManifest m : packed.manifests()) {
            assertEquals(1, m.entries().size());
        }
        assertArrayEquals(
                Fx.bytes(1201, 20), restore(packed.fx(), packed.manifests().get(1)));
        assertArrayEquals(
                Fx.bytes(1203, 5), restore(packed.fx(), packed.manifests().get(3)));
    }

    @Test
    void aTailAndFullSegmentsAreAddressedInOrder() throws IOException {
        Packed packed = pack(13, 2 * P + 100, 50);
        FileManifest big = packed.manifests().get(0);
        assertEquals(3, big.entries().size());
        assertEquals(P, big.entries().get(0).length());
        assertEquals(P, big.entries().get(1).length());
        assertEquals(100, big.entries().get(2).length());
        assertEquals(0, big.entries().get(2).offset());
        assertEquals(
                100,
                packed.manifests().get(1).entries().getFirst().offset(),
                "the small file follows the tail in the pack");
        assertEquals(3, packed.objects().size());
    }

    @Test
    void aSwappedOrDamagedObjectIsCaughtBeforeAnyByteIsWritten() throws IOException {
        Packed packed = pack(14, P + 40);
        FileManifest manifest = packed.manifests().getFirst();
        ManifestEntry tail = manifest.entries().get(1);
        String key = tail.object().namespace() + "/" + tail.object().name().encoded();
        byte[] damaged = packed.fx().store.get(key).clone();
        damaged[damaged.length - 20] ^= 1;
        packed.fx().store.put(key, damaged);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThrows(
                FormatException.class,
                () -> new RepositoryReader(packed.fx().sealer).restore(packed.fx().fetcher, manifest, out));
        assertEquals(0, out.size(), "nothing written on failure");
    }

    @Test
    void manifestsRejectEntriesThatDoNotCoverTheFile() {
        Fx fx = new Fx(15);
        SealedObject o = fx.sealer.seal(io.fginc.syncr.crypto.ObjectKind.DATA, new byte[10]);
        assertThrows(
                FormatException.class,
                () -> new FileManifest(11, new byte[32], List.of(new ManifestEntry(o.ref(), 0, 10))));
        assertTrue(new FileManifest(10, new byte[32], List.of(new ManifestEntry(o.ref(), 0, 10)))
                        .entries()
                        .size()
                == 1);
    }
}
