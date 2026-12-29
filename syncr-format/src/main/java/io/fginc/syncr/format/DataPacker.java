package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.ObjectKind;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * FORMAT.md section 7. Cuts files at fixed P-byte offsets: every full
 * segment becomes its own DATA object immediately; the tail, and any file
 * shorter than P, becomes a member of the current pack, which is sealed when
 * the next member does not fit or when {@link #finish()} is called. A member
 * is never split across objects.
 *
 * <p>Memory stays at one object: every sealed object goes to the sink at
 * once, full segments as they are read and a pack when it closes.
 *
 * <p>One thread packs one file at a time: all files of a packer share one
 * segment buffer and one pack buffer. The plaintext in them is erased after
 * each file and each pack, and both are erased and released by
 * {@link #finish()}, by {@link #close()} and by any failure of a source, a
 * sink or a previous version's fetcher. A packer that failed or was closed
 * takes no more files; close one that is abandoned before {@code finish()}.
 */
public final class DataPacker implements AutoCloseable {

    // A shifted file can miss at every offset. After four consecutive misses, double the
    // distance between comparisons up to sixteen segments. A hit restores dense probing.
    private static final int MISSES_BEFORE_BACKOFF = 4;
    private static final int MAX_STRIDE = 16;

    /** A file's manifest, complete once {@link #finish()} has sealed the pack its tail lives in. */
    public static final class Handle {
        private final long fileLength;
        private final byte[] digest;
        private final List<ManifestEntry> sealed = new ArrayList<>();
        private int pendingOffset;
        private int pendingLength; // zero unless the tail waits in the open pack

        private Handle(long fileLength, byte[] digest) {
            this.fileLength = fileLength;
            this.digest = digest;
        }

        public FileManifest manifest() {
            if (pendingLength > 0) {
                throw new IllegalStateException("finish() has not sealed this file's pack yet");
            }
            return new FileManifest(fileLength, digest, sealed);
        }

        public String digestHex() {
            return Sha256.hex(digest);
        }

        public long fileLength() {
            return fileLength;
        }
    }

    /** The author's own earlier version of the same path and an uncached read of its objects on the destination. */
    public record Previous(FileManifest manifest, ObjectFetcher fetcher) {}

    private final Set<ObjectRef> reused = new HashSet<>();
    private final ObjectSealer sealer;
    private final ObjectSink sink;
    private final int capacity;
    private final IntFunction<byte[]> buffers;
    /** Handles whose tail is in the open pack, and no others. */
    private final List<Handle> packMembers = new ArrayList<>();

    private byte[] segment;
    private byte[] pack;
    private int packFill;
    private boolean finished;
    private boolean closed;

    public DataPacker(ObjectSealer sealer, ObjectSink sink) {
        this(sealer, sink, byte[]::new);
    }

    /** {@code buffers} creates every array this packer itself fills with plaintext, given its length. */
    DataPacker(ObjectSealer sealer, ObjectSink sink, IntFunction<byte[]> buffers) {
        this.sealer = sealer;
        this.sink = sink;
        this.buffers = buffers;
        this.capacity = sealer.size().payloadCapacity();
    }

    /** Reads the whole source, sealing full segments as they pass; returns the handle for its manifest. */
    public Handle addFile(ByteSource source) throws IOException {
        return addFile(source, Optional.empty());
    }

    Set<ObjectRef> reused() {
        return Set.copyOf(reused);
    }

    /** How many handles sealing the open pack will complete. */
    int openPackMembers() {
        return packMembers.size();
    }

    Handle addFile(ByteSource source, Optional<Previous> previous) throws IOException {
        requireOpen();
        boolean added = false;
        try {
            Handle handle = add(source, previous);
            added = true;
            return handle;
        } finally {
            if (!added) {
                close();
            }
        }
    }

    private Handle add(ByteSource source, Optional<Previous> previous) throws IOException {
        if (segment == null) {
            segment = buffers.apply(capacity);
        }
        MessageDigest digest = Sha256.newDigest();
        int longestRead = 0;
        long total = 0;
        List<ManifestEntry> segments = new ArrayList<>();
        int tailLength = 0;
        int matches = 0;
        int misses = 0;
        int stride = 1;
        int nextProbe = 0;
        try (InputStream in = source.open()) {
            while (true) {
                int read = in.readNBytes(segment, 0, capacity);
                if (read == 0) {
                    break;
                }
                longestRead = Math.max(longestRead, read);
                digest.update(segment, 0, read);
                total += read;
                if (previous.isPresent() && segments.size() >= nextProbe) {
                    if (matches >= 2) {
                        Previous parent = previous.get();
                        parent.fetcher().prefetch(parent.manifest().entries(), segments.size());
                    }
                    if (reuse(previous.get(), segments, read)) {
                        matches++;
                        misses = 0;
                        stride = 1;
                        continue;
                    }
                    matches = 0;
                    if (++misses >= MISSES_BEFORE_BACKOFF) stride = Math.min(MAX_STRIDE, stride * 2);
                    nextProbe = segments.size() + stride;
                }
                if (read == capacity) {
                    SealedObject object = sealer.seal(ObjectKind.DATA, segment);
                    sink.accept(object);
                    segments.add(new ManifestEntry(object.ref(), 0, capacity));
                } else {
                    tailLength = read;
                    break;
                }
            }
        }
        Handle handle = new Handle(total, digest.digest());
        handle.sealed.addAll(segments);
        if (tailLength > 0) {
            if (packFill + tailLength > capacity) {
                sealPack();
            }
            if (pack == null) {
                pack = buffers.apply(capacity);
            }
            System.arraycopy(segment, 0, pack, packFill, tailLength);
            handle.pendingOffset = packFill;
            handle.pendingLength = tailLength;
            packMembers.add(handle);
            packFill += tailLength;
        }
        // Only what this file wrote: clearing the whole buffer would cost every tiny file a segment.
        Arrays.fill(segment, 0, longestRead, (byte) 0);
        return handle;
    }

    /**
     * An address alone says nothing about equality. Check the exact wire hash, authenticate the
     * DATA and compare just the addressed member, including a tail at a nonzero offset. The
     * original wire bytes also go to the sink so a restart never needs the old file or a new ID.
     */
    private boolean reuse(Previous previous, List<ManifestEntry> segments, int length) throws IOException {
        List<ManifestEntry> entries = previous.manifest().entries();
        if (segments.size() >= entries.size()) return false;
        ManifestEntry candidate = entries.get(segments.size());
        if (candidate.length() != length) return false;
        ObjectRef ref = candidate.object();
        String name = ref.name().encoded();
        byte[] wire;
        byte[] payload;
        try {
            wire = previous.fetcher().fetchVerified(ref);
            payload = sealer.open(ObjectKind.DATA, ref.namespace(), name, wire);
        } catch (FormatException unavailable) {
            // An absent, damaged or old-epoch object is never a dependency of the new version.
            return false;
        }
        try {
            int offset = candidate.offset();
            if (offset > payload.length - length
                    || !Arrays.equals(segment, 0, length, payload, offset, offset + length)) return false;
            if (reused.add(ref)) {
                sink.accept(new SealedObject(ObjectKind.DATA, ref.namespace(), name, wire, ref.hash()));
            }
            segments.add(candidate);
            return true;
        } finally {
            Arrays.fill(payload, (byte) 0);
        }
    }

    private void sealPack() throws IOException {
        if (packFill == 0) {
            return;
        }
        SealedObject object;
        byte[] payload = buffers.apply(packFill);
        try {
            System.arraycopy(pack, 0, payload, 0, packFill);
            object = sealer.seal(ObjectKind.DATA, payload);
        } finally {
            Arrays.fill(payload, (byte) 0);
        }
        sink.accept(object);
        ObjectRef ref = object.ref();
        for (Handle h : packMembers) {
            h.sealed.add(new ManifestEntry(ref, h.pendingOffset, h.pendingLength));
            h.pendingLength = 0;
        }
        packMembers.clear();
        Arrays.fill(pack, 0, packFill, (byte) 0);
        packFill = 0;
    }

    /** Seals the open pack; every handle's manifest is complete afterwards. Repeating it does nothing. */
    public void finish() throws IOException {
        if (finished) {
            return;
        }
        requireOpen();
        try {
            sealPack();
            finished = true;
        } finally {
            close();
        }
    }

    private void requireOpen() {
        if (finished) {
            throw new IllegalStateException("packer is finished");
        }
        if (closed) {
            throw new IllegalStateException("packer is closed: it failed or was abandoned");
        }
    }

    /**
     * Erases and releases the buffers without sealing the open pack: files whose tail was in it
     * never get a manifest. Does nothing after {@link #finish()}.
     */
    @Override
    public void close() {
        closed = true;
        erase(segment);
        erase(pack);
        segment = null;
        pack = null;
        packFill = 0;
        packMembers.clear();
    }

    private static void erase(byte[] buffer) {
        if (buffer != null) {
            Arrays.fill(buffer, (byte) 0);
        }
    }
}
