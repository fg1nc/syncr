package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.ObjectKind;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * MANIFEST continuation pages (FORMAT.md section 8): the entries of a file
 * that did not fit inline, chained page to page. Pages are written last
 * first so each can name the next by hash.
 */
public final class ManifestPages {

    /** The split of a manifest into what stays in the record and what went to pages. */
    public record Split(List<ManifestEntry> inline, Optional<ObjectRef> continuation, List<SealedObject> pages) {}

    private ManifestPages() {}

    public static int entriesPerPage(int payloadCapacity) {
        return (payloadCapacity - 4 - 1 - ObjectRef.LENGTH) / ManifestEntry.LENGTH;
    }

    public static Split write(FileManifest manifest, ObjectSealer sealer) {
        List<ManifestEntry> entries = manifest.entries();
        if (entries.size() <= Limits.INLINE_MANIFEST_ENTRIES) {
            return new Split(entries, Optional.empty(), List.of());
        }
        List<ManifestEntry> inline = entries.subList(0, Limits.INLINE_MANIFEST_ENTRIES);
        List<ManifestEntry> rest = entries.subList(Limits.INLINE_MANIFEST_ENTRIES, entries.size());
        int perPage = entriesPerPage(sealer.size().payloadCapacity());
        List<List<ManifestEntry>> chunks = new ArrayList<>();
        for (int i = 0; i < rest.size(); i += perPage) {
            chunks.add(rest.subList(i, Math.min(rest.size(), i + perPage)));
        }
        List<SealedObject> pages = new ArrayList<>();
        Optional<ObjectRef> next = Optional.empty();
        for (int i = chunks.size() - 1; i >= 0; i--) {
            List<ManifestEntry> chunk = chunks.get(i);
            ByteBuffer out = ByteBuffer.allocate(
                    4 + chunk.size() * ManifestEntry.LENGTH + 1 + (next.isPresent() ? ObjectRef.LENGTH : 0));
            out.putInt(chunk.size());
            chunk.forEach(e -> e.write(out));
            if (next.isPresent()) {
                out.put((byte) 1);
                next.get().write(out);
            } else {
                out.put((byte) 0);
            }
            SealedObject page = sealer.seal(ObjectKind.MANIFEST, out.array());
            pages.add(page);
            next = Optional.of(page.ref());
        }
        List<SealedObject> uploadOrder = new ArrayList<>(pages);
        java.util.Collections.reverse(uploadOrder);
        return new Split(inline, next, uploadOrder);
    }

    /** Every object reachable from a record, with the same validation as materialization. */
    public static void references(
            RecordCodec.Encoded record, ObjectFetcher fetcher, ObjectSealer sealer, java.util.Set<ObjectRef> out) {
        walk(record, fetcher, sealer, entry -> out.add(entry.object()), out::add);
    }

    /** Follows the chain, checking each page against the remaining declared entry budget. */
    public static List<ManifestEntry> read(RecordCodec.Encoded record, ObjectFetcher fetcher, ObjectSealer sealer) {
        List<ManifestEntry> entries = new ArrayList<>();
        walk(record, fetcher, sealer, entries::add, ref -> {});
        return entries;
    }

    private static void walk(
            RecordCodec.Encoded record,
            ObjectFetcher fetcher,
            ObjectSealer sealer,
            java.util.function.Consumer<ManifestEntry> entryConsumer,
            java.util.function.Consumer<ObjectRef> pageConsumer) {
        FormatParsing.decode("manifest", () -> {
            int remaining = record.segmentCount() - record.inline().size();
            if (record.segmentCount() < 0 || remaining < 0) {
                throw new FormatException("manifest entry count out of bounds");
            }
            record.inline().forEach(entryConsumer);
            Optional<ObjectRef> next = record.continuation();
            java.util.Set<ObjectRef> visited = new java.util.HashSet<>();
            while (next.isPresent()) {
                if (remaining == 0) {
                    throw new FormatException("manifest continues beyond its declared entry count");
                }
                ObjectRef ref = next.get();
                if (!visited.add(ref)) {
                    throw new FormatException("repeated manifest page");
                }
                pageConsumer.accept(ref);
                byte[] payload = sealer.open(
                        ObjectKind.MANIFEST, ref.namespace(), ref.name().encoded(), fetcher.fetchVerified(ref));
                ByteBuffer in = ByteBuffer.wrap(payload);
                int count = in.getInt();
                if (count <= 0 || count > remaining || count > (in.remaining() - 1) / ManifestEntry.LENGTH) {
                    throw new FormatException("manifest page count out of bounds");
                }
                for (int i = 0; i < count; i++) {
                    entryConsumer.accept(ManifestEntry.read(in));
                }
                remaining -= count;
                int present = in.get() & 0xff;
                if (present > 1) {
                    throw new FormatException("bad manifest page continuation flag");
                }
                next = present == 1 ? Optional.of(ObjectRef.read(in)) : Optional.empty();
                if (in.hasRemaining()) {
                    throw new FormatException("trailing bytes in manifest page");
                }
            }
            if (remaining != 0) {
                throw new FormatException("manifest has fewer entries than declared");
            }
            return null;
        });
    }
}
