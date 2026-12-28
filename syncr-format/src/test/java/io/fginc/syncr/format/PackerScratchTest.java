package io.fginc.syncr.format;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.KeyHierarchy;
import io.fginc.syncr.crypto.SecretBytes;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.security.MessageDigest;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** The packer's plaintext buffers: how many there are, what they cost and when they are erased. */
class PackerScratchTest {

    private static final int P = Fx.SIZE.payloadCapacity();

    /** Hands out the packer's buffers and keeps them, so a test can look inside after any exit. */
    private static final class Buffers implements IntFunction<byte[]> {
        final List<byte[]> all = new ArrayList<>();

        @Override
        public byte[] apply(int length) {
            byte[] buffer = new byte[length];
            all.add(buffer);
            return buffer;
        }

        long dirty() {
            return all.stream().filter(PackerScratchTest::dirty).count();
        }
    }

    private static boolean dirty(byte[] buffer) {
        for (byte b : buffer) {
            if (b != 0) {
                return true;
            }
        }
        return false;
    }

    private static byte[] restore(Fx fx, FileManifest manifest) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new RepositoryReader(fx.sealer).restore(fx.fetcher, manifest, out);
        return out.toByteArray();
    }

    @Test
    void theSameInputAndRandomnessGiveTheSameWireBytesAndManifests() throws IOException {
        Fx fx = new Fx(302);
        MessageDigest all = Sha256.newDigest();
        int[] objects = {0};
        DataPacker packer = new DataPacker(fx.sealer, object -> {
            objects[0]++;
            all.update(object.bytes());
            fx.store(object);
        });
        int[] sizes = {0, 1, 512, P - 1, P, P + 1, 100, P - 101, 1, 3 * P + 17, 0, P - 18, 2 * P, 7};
        List<DataPacker.Handle> handles = new ArrayList<>();
        for (int i = 0; i < sizes.length; i++) {
            handles.add(packer.addFile(ByteSource.of(Fx.bytes(30_200 + i, sizes[i]))));
        }
        packer.finish();
        for (int i = 0; i < sizes.length; i++) {
            assertArrayEquals(
                    Fx.bytes(30_200 + i, sizes[i]), restore(fx, handles.get(i).manifest()));
        }
        StringBuilder layout = new StringBuilder();
        for (DataPacker.Handle handle : handles) {
            layout.append(handle.fileLength()).append(':');
            for (ManifestEntry e : handle.manifest().entries()) {
                all.update(e.object().hash());
                layout.append(e.offset()).append('+').append(e.length()).append(' ');
            }
            if (!handle.manifest().entries().isEmpty()) {
                layout.setLength(layout.length() - 1);
            }
            layout.append('\n');
        }
        assertEquals("""
                0:
                1:0+1
                512:1+512
                262095:0+262095
                262096:0+262096
                262097:0+262096 262095+1
                100:0+100
                261995:100+261995
                1:262095+1
                786305:0+262096 0+262096 0+262096 0+17
                0:
                262078:17+262078
                524192:0+262096 0+262096
                7:0+7
                """, layout.toString());
        assertEquals(12, objects[0]);
        assertEquals("393ae4829e1dc1014a8196233314aa566c30216720d49e09b1f690d68d3d7f27", Sha256.hex(all.digest()));
    }

    @Test
    void everyFileAndEveryPackSharesTwoBuffers() throws IOException {
        Buffers buffers = new Buffers();
        List<SealedObject> objects = new ArrayList<>();
        DataPacker packer = new DataPacker(new Fx(1).sealer, objects::add, buffers);
        int files = 1200;
        for (int i = 0; i < files; i++) {
            packer.addFile(ByteSource.of(Fx.bytes(i, 512)));
        }
        packer.finish();
        assertEquals(3, objects.size());
        List<Integer> lengths = buffers.all.stream().map(b -> b.length).toList();
        int fullPack = P / 512 * 512;
        assertEquals(
                List.of(P, P, fullPack, fullPack, files * 512 - 2 * fullPack),
                lengths,
                "one segment, one pack, and the exact payload of each sealed pack");
    }

    @Test
    void aTinyFileDoesNotAllocateASegment() throws IOException {
        assumeTrue(
                ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean bean
                        && bean.isThreadAllocatedMemorySupported()
                        && bean.isThreadAllocatedMemoryEnabled(),
                "this JVM does not count allocated bytes per thread");
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        Fx fx = new Fx(2);
        ByteSource tiny = ByteSource.of(Fx.bytes(2, 512));
        int files = 1000;
        long before = threads.getCurrentThreadAllocatedBytes();
        DataPacker packer = new DataPacker(fx.sealer, object -> {});
        for (int i = 0; i < files; i++) {
            packer.addFile(tiny);
        }
        packer.finish();
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;
        long oneSegmentEach = (long) files * P;
        assertTrue(
                allocated < oneSegmentEach / 5,
                allocated + " bytes allocated; a segment for each file is " + oneSegmentEach);
    }

    @Test
    void sealingAPackVisitsOnlyItsOwnMembers() throws IOException {
        int[] seals = {0};
        int[] visits = {0};
        DataPacker[] self = new DataPacker[1];
        DataPacker packer = new DataPacker(new Fx(3).sealer, object -> {
            seals[0]++;
            visits[0] += self[0].openPackMembers();
        });
        self[0] = packer;
        List<DataPacker.Handle> handles = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            handles.add(packer.addFile(ByteSource.of(Fx.bytes(i, P / 4))));
        }
        handles.getFirst().manifest();
        assertThrows(IllegalStateException.class, handles.getLast()::manifest, "its pack is still open");
        packer.finish();
        assertEquals(10, seals[0]);
        assertEquals(40, visits[0], "each member is visited once, when its own pack is sealed");
        assertEquals(0, packer.openPackMembers());
        handles.forEach(DataPacker.Handle::manifest);
    }

    @Test
    void everyObjectHasItsOwnNameAndNonceWhenTheContentRepeats() throws IOException {
        List<SealedObject> objects = new ArrayList<>();
        DataPacker packer = new DataPacker(new Fx(4).sealer, objects::add);
        ByteSource same = ByteSource.of(Fx.bytes(4, P + P / 2 + 1));
        for (int i = 0; i < 4; i++) {
            packer.addFile(same);
        }
        packer.finish();
        assertEquals(8, objects.size());
        Set<String> names = new HashSet<>();
        Set<String> nonces = new HashSet<>();
        for (SealedObject object : objects) {
            names.add(object.name());
            nonces.add(Sha256.hex(Arrays.copyOfRange(object.bytes(), 12, 24)));
        }
        assertEquals(8, names.size());
        assertEquals(8, nonces.size());
    }

    @Test
    void aLargeFileIsStreamedThroughOneSegment() throws IOException {
        int segments = 40;
        byte[] block = Fx.bytes(5, P);
        Fx fx = new Fx(5);
        int[] sealed = {0};
        long[] position = {0};
        InputStream large = new InputStream() {
            @Override
            public int read() {
                throw new AssertionError("read in bulk");
            }

            @Override
            public int read(byte[] into, int offset, int length) {
                assertEquals(position[0] / P, sealed[0], "every segment read so far has left before the next read");
                int left = (int) Math.min(length, (long) segments * P + 17 - position[0]);
                if (left == 0) {
                    return -1;
                }
                int at = (int) (position[0] % P);
                int count = Math.min(left, P - at);
                System.arraycopy(block, at, into, offset, count);
                position[0] += count;
                return count;
            }
        };
        Buffers buffers = new Buffers();
        DataPacker packer = new DataPacker(
                fx.sealer,
                object -> {
                    sealed[0]++;
                    fx.store(object);
                },
                buffers);
        DataPacker.Handle handle = packer.addFile(() -> large);
        packer.finish();
        assertEquals(List.of(P, P, 17), buffers.all.stream().map(b -> b.length).toList());
        assertEquals(segments + 1, handle.manifest().entries().size());
        byte[] back = restore(fx, handle.manifest());
        assertEquals(segments * P + 17, back.length);
        for (int i = 0; i <= segments; i++) {
            int length = i < segments ? P : 17;
            assertTrue(Arrays.equals(back, i * P, i * P + length, block, 0, length), "segment " + i);
        }
    }

    @Test
    void theSegmentIsErasedAfterEachFileAndEverythingAfterFinish() throws IOException {
        Buffers buffers = new Buffers();
        DataPacker packer = new DataPacker(new Fx(6).sealer, object -> {}, buffers);
        for (int size : new int[] {P + 9, 512, P, 3}) {
            packer.addFile(ByteSource.of(Fx.bytes(size, size)));
            assertFalse(dirty(buffers.all.getFirst()), "segment after a file of " + size);
        }
        assertTrue(dirty(buffers.all.get(1)), "the open pack holds the tails until it is sealed");
        packer.finish();
        assertEquals(0, buffers.dirty());
        packer.finish();
        packer.close();
        assertThrows(IllegalStateException.class, () -> packer.addFile(ByteSource.of(new byte[1])));
    }

    @Test
    void aSealedPackIsErasedBeforeTheNextOneFills() throws IOException {
        Buffers buffers = new Buffers();
        DataPacker packer = new DataPacker(new Fx(7).sealer, object -> {}, buffers);
        packer.addFile(ByteSource.of(Fx.bytes(7, P - 1)));
        packer.addFile(ByteSource.of(Fx.bytes(8, 5)));
        assertFalse(dirty(Arrays.copyOfRange(buffers.all.get(1), 5, P)), "only the new member is left");
        assertFalse(dirty(buffers.all.get(2)), "the sealed payload");
        packer.close();
    }

    /** Fails with a tail waiting in the open pack, and leaves nothing behind. */
    private static void assertErasedAfter(
            Class<? extends Exception> expected, Fx fx, ObjectSink sink, PackerCall failing) throws IOException {
        Buffers buffers = new Buffers();
        DataPacker packer = new DataPacker(fx.sealer, sink, buffers);
        DataPacker.Handle waiting = packer.addFile(ByteSource.of(Fx.bytes(9, 700)));
        assertTrue(dirty(buffers.all.get(1)), "the tail is in the pack before the failure");
        assertThrows(expected, () -> failing.run(packer));
        assertEquals(0, buffers.dirty(), "buffers still holding plaintext");
        Executable another = () -> packer.addFile(ByteSource.of(new byte[1]));
        assertThrows(IllegalStateException.class, another);
        assertThrows(IllegalStateException.class, packer::finish, "a failed packer never reports success");
        assertThrows(IllegalStateException.class, waiting::manifest);
    }

    private interface PackerCall {
        void run(DataPacker packer) throws IOException;
    }

    @Test
    void aSourceThatFailsLeavesNoPlaintext() throws IOException {
        ByteSource unopened = () -> {
            throw new IOException("gone");
        };
        assertErasedAfter(IOException.class, new Fx(10), o -> {}, p -> p.addFile(unopened));

        for (int failAt : new int[] {100, P, P + 100}) {
            ByteSource failsInTheMiddle = () -> new InputStream() {
                private int position;

                @Override
                public int read() {
                    throw new AssertionError("read in bulk");
                }

                @Override
                public int read(byte[] into, int offset, int length) throws IOException {
                    if (position == failAt) {
                        throw new IOException("unreadable");
                    }
                    int count = Math.min(length, failAt - position);
                    Arrays.fill(into, offset, offset + count, (byte) 1);
                    position += count;
                    return count;
                }
            };
            assertErasedAfter(IOException.class, new Fx(11), o -> {}, p -> p.addFile(failsInTheMiddle));
        }

        ByteSource failsToClose = () -> new ByteArrayInputStream(Fx.bytes(12, 300)) {
            @Override
            public void close() throws IOException {
                throw new IOException("close");
            }
        };
        assertErasedAfter(IOException.class, new Fx(12), o -> {}, p -> p.addFile(failsToClose));
    }

    @Test
    void aSinkThatFailsLeavesNoPlaintext() throws IOException {
        ObjectSink full = object -> {
            throw new IOException("disk full");
        };
        ByteSource segment = ByteSource.of(Fx.bytes(13, P));
        ByteSource doesNotFit = ByteSource.of(Fx.bytes(14, P - 1));
        assertErasedAfter(IOException.class, new Fx(13), full, p -> p.addFile(segment));
        assertErasedAfter(IOException.class, new Fx(14), full, p -> p.addFile(doesNotFit));
        assertErasedAfter(IOException.class, new Fx(15), full, DataPacker::finish);
    }

    @Test
    void aSealerThatFailsLeavesNoPlaintext() throws IOException {
        Fx fx = new Fx(16);
        Identifier repository = Identifier.random(fx.random);
        KeyHierarchy keys = KeyHierarchy.forEpoch(repository, SecretBytes.adopt(fx.random.bytes(32)));
        ObjectSealer broken = new ObjectSealer(keys, Fx.SIZE, into -> {
            throw new IllegalStateException("no entropy");
        });
        Buffers buffers = new Buffers();
        DataPacker packer = new DataPacker(broken, object -> {}, buffers);
        packer.addFile(ByteSource.of(Fx.bytes(16, 700)));
        assertThrows(IllegalStateException.class, packer::finish);
        assertEquals(3, buffers.all.size(), "the payload copy existed");
        assertEquals(0, buffers.dirty());
    }

    @Test
    void anOutageWhileReadingTheParentLeavesNoPlaintext() throws IOException {
        Fx fx = new Fx(17);
        byte[] bytes = Fx.bytes(17, P + 40);
        DataPacker first = new DataPacker(fx.sealer, fx::store);
        DataPacker.Handle handle = first.addFile(ByteSource.of(bytes));
        first.finish();
        FileManifest parent = handle.manifest();
        var previous = Optional.of(new DataPacker.Previous(parent, (namespace, name) -> {
            throw new IllegalStateException("offline");
        }));
        assertErasedAfter(IllegalStateException.class, fx, o -> {}, p -> p.addFile(ByteSource.of(bytes), previous));
    }

    @Test
    void anAbandonedPackerIsErasedByClose() throws IOException {
        List<SealedObject> objects = new ArrayList<>();
        Buffers buffers = new Buffers();
        DataPacker.Handle waiting;
        try (DataPacker packer = new DataPacker(new Fx(18).sealer, objects::add, buffers)) {
            waiting = packer.addFile(ByteSource.of(Fx.bytes(18, 700)));
        }
        assertEquals(2, buffers.all.size());
        assertEquals(0, buffers.dirty());
        assertEquals(0, objects.size(), "closing seals nothing");
        assertThrows(IllegalStateException.class, waiting::manifest);
    }

    /** The publication stops between two files: the writer itself has to close its packer. */
    @Test
    void aRefusedPublicationErasesThePackersBuffers() {
        Fx fx = new Fx(19);
        byte[] bytes = Fx.bytes(19, 700);
        byte[][] segment = new byte[1][];
        ByteSource source = () -> new ByteArrayInputStream(bytes) {
            @Override
            public int readNBytes(byte[] into, int offset, int length) {
                segment[0] = into;
                return super.readNBytes(into, offset, length);
            }
        };
        List<RepositoryWriter.Entry> entries = List.of(
                RepositoryWriter.Entry.file(fx.fileVersion("a", bytes), source),
                RepositoryWriter.Entry.file(fx.tombstone("b"), source));
        List<RepositoryWriter.Entry> marking = new AbstractList<>() {
            @Override
            public RepositoryWriter.Entry get(int index) {
                if (index == 1) {
                    segment[0][0] = 1;
                }
                return entries.get(index);
            }

            @Override
            public int size() {
                return entries.size();
            }
        };
        assertThrows(
                FormatException.class,
                () -> new RepositoryWriter(fx.sealer, fx.key)
                        .write(fx.repoId, 1, fx.actor, 1, Optional.empty(), marking, 0, object -> {}));
        assertEquals(P, segment[0].length);
        assertFalse(dirty(segment[0]));
    }
}
