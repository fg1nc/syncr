package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.model.Kind;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * CHANGESET pages (FORMAT.md section 8): leaves hold version records, interior
 * pages hold child references, depth at most three. The writer also writes
 * the MANIFEST continuation pages the records need and collects every DATA
 * and MANIFEST reference as the commit's dependency list.
 */
public final class Changeset {

    private static final int LEAF = 1;
    private static final int INTERIOR = 2;

    /** Output of a write: the root, every page in upload order, and the dependency list for the commit root. */
    public record Written(ObjectRef root, List<SealedObject> pages, List<ObjectRef> dependencies) {}

    private Changeset() {}

    public static int fanout(int payloadCapacity) {
        return (payloadCapacity - 5) / ObjectRef.LENGTH;
    }

    /** Every page kept in memory; for a publication of unbounded size use the sink form. */
    public static Written write(List<ChangesetRecord> records, ObjectSealer sealer) {
        List<SealedObject> pages = new ArrayList<>();
        try {
            Written written = write(records, sealer, pages::add);
            return new Written(written.root(), List.copyOf(pages), written.dependencies());
        } catch (IOException e) {
            throw new IllegalStateException("a list does not fail", e);
        }
    }

    /** Pages go to the sink as they are sealed, bottom-up; {@link Written#pages()} is empty. */
    public static Written write(List<ChangesetRecord> records, ObjectSealer sealer, ObjectSink sink)
            throws IOException {
        int capacity = sealer.size().payloadCapacity();
        Set<ObjectRef> dependencies = new LinkedHashSet<>();
        List<byte[]> encoded = new ArrayList<>();
        for (ChangesetRecord record : records) {
            List<ManifestEntry> inline = List.of();
            Optional<ObjectRef> continuation = Optional.empty();
            if (record.manifest().isPresent()) {
                ManifestPages.Split split =
                        ManifestPages.write(record.manifest().get(), sealer);
                inline = split.inline();
                continuation = split.continuation();
                for (SealedObject page : split.pages()) {
                    sink.accept(page);
                }
                record.manifest().get().entries().forEach(e -> dependencies.add(e.object()));
                split.pages().forEach(p -> dependencies.add(p.ref()));
            }
            byte[] bytes = RecordCodec.encode(record.version(), record.manifest(), inline, continuation);
            if (bytes.length > capacity - 5) {
                throw new FormatException("record for " + record.version().path() + " exceeds a page");
            }
            encoded.add(bytes);
        }
        List<ObjectRef> level = new ArrayList<>();
        ByteBuffer leaf = ByteBuffer.allocate(capacity);
        int count = 0;
        leaf.position(5);
        for (byte[] bytes : encoded) {
            if (leaf.remaining() < bytes.length) {
                level.add(sealLeaf(leaf, count, sealer, sink));
                leaf = ByteBuffer.allocate(capacity);
                leaf.position(5);
                count = 0;
            }
            leaf.put(bytes);
            count++;
        }
        level.add(sealLeaf(leaf, count, sealer, sink));
        int depth = 1;
        int fanout = fanout(capacity);
        while (level.size() > 1) {
            if (++depth > Limits.CHANGESET_DEPTH) {
                throw new FormatException("changeset exceeds depth " + Limits.CHANGESET_DEPTH);
            }
            List<ObjectRef> parents = new ArrayList<>();
            for (int i = 0; i < level.size(); i += fanout) {
                List<ObjectRef> children = level.subList(i, Math.min(level.size(), i + fanout));
                ByteBuffer out = ByteBuffer.allocate(5 + children.size() * ObjectRef.LENGTH);
                out.put((byte) INTERIOR).putInt(children.size());
                children.forEach(c -> c.write(out));
                SealedObject page = sealer.seal(ObjectKind.CHANGESET, out.array());
                sink.accept(page);
                parents.add(page.ref());
            }
            level = parents;
        }
        if (dependencies.size() > Limits.DEPENDENCIES) {
            throw new FormatException("too many dependencies");
        }
        return new Written(level.getFirst(), List.of(), List.copyOf(dependencies));
    }

    private static ObjectRef sealLeaf(ByteBuffer leaf, int count, ObjectSealer sealer, ObjectSink sink)
            throws IOException {
        int end = leaf.position();
        leaf.position(0);
        leaf.put((byte) LEAF).putInt(count);
        byte[] payload = new byte[end];
        leaf.position(0);
        leaf.get(payload);
        SealedObject page = sealer.seal(ObjectKind.CHANGESET, payload);
        sink.accept(page);
        return page.ref();
    }

    /** Every object reachable from a changeset root: its pages, the manifest pages and the data objects. */
    public static Set<ObjectRef> references(ObjectRef root, ObjectFetcher fetcher, ObjectSealer sealer) {
        Set<ObjectRef> out = new LinkedHashSet<>();
        FormatParsing.decode("changeset", () -> {
            referencesOf(root, 1, fetcher, sealer, out, new LinkedHashSet<>());
            return out;
        });
        return out;
    }

    private static void referencesOf(
            ObjectRef ref,
            int depth,
            ObjectFetcher fetcher,
            ObjectSealer sealer,
            Set<ObjectRef> out,
            Set<ObjectRef> visited) {
        if (depth > Limits.CHANGESET_DEPTH) {
            throw new FormatException("changeset deeper than " + Limits.CHANGESET_DEPTH);
        }
        if (!visited.add(ref)) {
            throw new FormatException("changeset is not a tree: repeated page");
        }
        out.add(ref);
        byte[] payload =
                sealer.open(ObjectKind.CHANGESET, ref.namespace(), ref.name().encoded(), fetcher.fetchVerified(ref));
        ByteBuffer in = ByteBuffer.wrap(payload);
        int pageKind = in.get() & 0xff;
        int count = in.getInt();
        if (count < 0) {
            throw new FormatException("negative page count");
        }
        if (pageKind == INTERIOR) {
            if (count == 0 || count > in.remaining() / ObjectRef.LENGTH) {
                throw new FormatException("interior page count out of bounds");
            }
            for (int i = 0; i < count; i++) {
                referencesOf(ObjectRef.read(in), depth + 1, fetcher, sealer, out, visited);
            }
        } else if (pageKind == LEAF) {
            for (int i = 0; i < count; i++) {
                RecordCodec.Encoded encoded = RecordCodec.decode(in);
                if (encoded.version().kind() == Kind.FILE) {
                    ManifestPages.references(encoded, fetcher, sealer, out);
                }
            }
        } else {
            throw new FormatException("unknown changeset page kind " + pageKind);
        }
        if (in.hasRemaining()) {
            throw new FormatException("trailing bytes in changeset page");
        }
    }

    /** Reads the whole tree from its root, verifying every page and resolving every manifest chain. */
    public static List<ChangesetRecord> read(ObjectRef root, ObjectFetcher fetcher, ObjectSealer sealer) {
        List<ChangesetRecord> out = new ArrayList<>();
        FormatParsing.decode("changeset", () -> {
            readPage(root, 1, fetcher, sealer, out, new LinkedHashSet<>());
            return out;
        });
        return out;
    }

    private static void readPage(
            ObjectRef ref,
            int depth,
            ObjectFetcher fetcher,
            ObjectSealer sealer,
            List<ChangesetRecord> out,
            Set<ObjectRef> visited) {
        if (depth > Limits.CHANGESET_DEPTH) {
            throw new FormatException("changeset deeper than " + Limits.CHANGESET_DEPTH);
        }
        if (!visited.add(ref)) {
            throw new FormatException("changeset is not a tree: repeated page");
        }
        byte[] payload =
                sealer.open(ObjectKind.CHANGESET, ref.namespace(), ref.name().encoded(), fetcher.fetchVerified(ref));
        ByteBuffer in = ByteBuffer.wrap(payload);
        int pageKind = in.get() & 0xff;
        int count = in.getInt();
        if (count < 0) {
            throw new FormatException("negative page count");
        }
        if (pageKind == INTERIOR) {
            if (count == 0 || count > in.remaining() / ObjectRef.LENGTH) {
                throw new FormatException("interior page count out of bounds");
            }
            for (int i = 0; i < count; i++) {
                readPage(ObjectRef.read(in), depth + 1, fetcher, sealer, out, visited);
            }
        } else if (pageKind == LEAF) {
            for (int i = 0; i < count; i++) {
                RecordCodec.Encoded encoded = RecordCodec.decode(in);
                if (encoded.version().kind() == Kind.FILE && !encoded.contentKept()) {
                    out.add(ChangesetRecord.withoutContent(encoded.version()));
                } else if (encoded.version().kind() == Kind.FILE) {
                    List<ManifestEntry> entries = ManifestPages.read(encoded, fetcher, sealer);
                    out.add(ChangesetRecord.of(
                            encoded.version(), new FileManifest(encoded.fileLength(), encoded.digest(), entries)));
                } else {
                    out.add(ChangesetRecord.of(encoded.version()));
                }
            }
            if (in.hasRemaining()) {
                throw new FormatException("trailing bytes in changeset leaf");
            }
        } else {
            throw new FormatException("unknown changeset page kind " + pageKind);
        }
        if (in.hasRemaining()) {
            throw new FormatException("trailing bytes in changeset page");
        }
    }
}
