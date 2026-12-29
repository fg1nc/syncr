package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.Attributes;
import io.fginc.syncr.model.Content;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.model.VersionVector;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * The version record of FORMAT.md section 8. Identifiers of versions and
 * actors are the 16-byte form; the model's string ids must parse as such.
 */
public final class RecordCodec {

    /** What follows the inline entries: nothing, a reference to a manifest page, or the word that no content is kept. */
    private static final int NO_CONTINUATION = 0;

    private static final int CONTINUATION = 1;
    private static final int CONTENT_NOT_KEPT = 2;

    /**
     * A record as it sits on the wire: inline entries plus an optional continuation reference. A FILE without
     * {@code contentKept} has no segments: its digest and length are known, its bytes are gone.
     */
    public record Encoded(
            Version version,
            long fileLength,
            byte[] digest,
            int segmentCount,
            List<ManifestEntry> inline,
            Optional<ObjectRef> continuation,
            boolean contentKept) {}

    private RecordCodec() {}

    /** A FILE without a manifest is written as a version whose content is not kept. */
    public static byte[] encode(
            Version v, Optional<FileManifest> manifest, List<ManifestEntry> inline, Optional<ObjectRef> continuation) {
        byte[] path = v.path().value().getBytes(StandardCharsets.UTF_8);
        if (path.length > Limits.PATH_BYTES) {
            throw new FormatException("path exceeds " + Limits.PATH_BYTES + " bytes");
        }
        Map<ActorId, Long> vector = v.vector().counters();
        if (vector.size() > Limits.VECTOR_ENTRIES) {
            throw new FormatException("vector exceeds " + Limits.VECTOR_ENTRIES + " entries");
        }
        if (v.parents().size() > Limits.PARENTS) {
            throw new FormatException("more than " + Limits.PARENTS + " parents");
        }
        Map<String, String> attributes = v.attributes().entries();
        if (attributes.size() > Limits.ATTRIBUTES) {
            throw new FormatException("more than " + Limits.ATTRIBUTES + " attributes");
        }
        List<byte[]> attrBytes = new ArrayList<>();
        int attrLength = 0;
        for (Map.Entry<String, String> e : attributes.entrySet()) {
            byte[] k = e.getKey().getBytes(StandardCharsets.UTF_8);
            byte[] val = e.getValue().getBytes(StandardCharsets.UTF_8);
            if (k.length > Limits.ATTRIBUTE_KEY_BYTES || val.length > Limits.ATTRIBUTE_VALUE_BYTES) {
                throw new FormatException("attribute too long");
            }
            attrBytes.add(k);
            attrBytes.add(val);
            attrLength += 1 + k.length + 2 + val.length;
        }
        int contentLength = 0;
        if (v.kind() == Kind.FILE) {
            contentLength = 8
                    + Sha256.LENGTH
                    + 4
                    + 4
                    + inline.size() * ManifestEntry.LENGTH
                    + 1
                    + (continuation.isPresent() ? ObjectRef.LENGTH : 0);
        }
        int length = Identifier.LENGTH
                + 2
                + path.length
                + 1
                + Identifier.LENGTH
                + 8
                + 2
                + vector.size() * 24
                + 1
                + v.parents().size() * Identifier.LENGTH
                + 1
                + attrLength
                + contentLength;
        ByteBuffer out = ByteBuffer.allocate(length);
        out.put(Identifier.parse(v.id().value()).bytes());
        out.putShort((short) path.length).put(path);
        out.put((byte) kindCode(v.kind()));
        out.put(Identifier.parse(v.dot().actor().value()).bytes());
        out.putLong(v.dot().sequence());
        out.putShort((short) vector.size());
        vector.forEach((actor, counter) ->
                out.put(Identifier.parse(actor.value()).bytes()).putLong(counter));
        out.put((byte) v.parents().size());
        v.parents().stream()
                .map(VersionId::value)
                .sorted()
                .forEach(p -> out.put(Identifier.parse(p).bytes()));
        out.put((byte) attributes.size());
        for (int i = 0; i < attrBytes.size(); i += 2) {
            out.put((byte) attrBytes.get(i).length).put(attrBytes.get(i));
            out.putShort((short) attrBytes.get(i + 1).length).put(attrBytes.get(i + 1));
        }
        if (v.kind() == Kind.FILE) {
            out.putLong(v.content().length())
                    .put(Sha256.fromHex(v.content().digest()))
                    .putInt(manifest.map(m -> m.entries().size()).orElse(0))
                    .putInt(inline.size());
            inline.forEach(e -> e.write(out));
            if (continuation.isPresent()) {
                out.put((byte) CONTINUATION);
                continuation.get().write(out);
            } else {
                out.put((byte) (manifest.isPresent() ? NO_CONTINUATION : CONTENT_NOT_KEPT));
            }
        }
        if (out.hasRemaining()) {
            throw new IllegalStateException("record length arithmetic is wrong");
        }
        return out.array();
    }

    /** Reads one record from the buffer's current position. */
    public static Encoded decode(ByteBuffer in) {
        return FormatParsing.decode("version record", () -> decodeRecord(in));
    }

    private static Encoded decodeRecord(ByteBuffer in) {
        VersionId id = new VersionId(readId(in).encoded());
        int pathLength = in.getShort() & 0xffff;
        if (pathLength > Limits.PATH_BYTES) {
            throw new FormatException("path length out of bounds");
        }
        byte[] path = new byte[pathLength];
        in.get(path);
        Kind kind = kindFromCode(in.get() & 0xff);
        Identifier actor = readId(in);
        long seq = in.getLong();
        int vectorCount = in.getShort() & 0xffff;
        if (vectorCount > Limits.VECTOR_ENTRIES || vectorCount > in.remaining() / 24) {
            throw new FormatException("vector count out of bounds");
        }
        Map<ActorId, Long> vector = new TreeMap<>();
        for (int i = 0; i < vectorCount; i++) {
            ActorId a = new ActorId(readId(in).encoded());
            long counter = in.getLong();
            if (vector.put(a, counter) != null) {
                throw new FormatException("duplicate vector entry");
            }
        }
        int parentCount = in.get() & 0xff;
        Set<VersionId> parents = new LinkedHashSet<>();
        for (int i = 0; i < parentCount; i++) {
            if (!parents.add(new VersionId(readId(in).encoded()))) {
                throw new FormatException("duplicate parent");
            }
        }
        int attrCount = in.get() & 0xff;
        if (attrCount > Limits.ATTRIBUTES) {
            throw new FormatException("attribute count out of bounds");
        }
        Map<String, String> attributes = new LinkedHashMap<>();
        for (int i = 0; i < attrCount; i++) {
            int kl = in.get() & 0xff;
            if (kl > Limits.ATTRIBUTE_KEY_BYTES) {
                throw new FormatException("attribute key too long");
            }
            byte[] k = new byte[kl];
            in.get(k);
            int vl = in.getShort() & 0xffff;
            if (vl > Limits.ATTRIBUTE_VALUE_BYTES) {
                throw new FormatException("attribute value out of bounds");
            }
            byte[] val = new byte[vl];
            in.get(val);
            if (attributes.put(FormatParsing.utf8(k), FormatParsing.utf8(val)) != null) {
                throw new FormatException("duplicate attribute");
            }
        }
        if (attributes.containsKey("mtime")) {
            try {
                Long.parseLong(attributes.get("mtime"));
            } catch (NumberFormatException e) {
                throw new FormatException("invalid modification-time attribute", e);
            }
        }
        if (attributes.containsKey("executable")
                && !attributes.get("executable").equals("true")
                && !attributes.get("executable").equals("false")) {
            throw new FormatException("invalid executable attribute");
        }
        Content content = null;
        long fileLength = 0;
        byte[] digest = new byte[0];
        int segmentCount = 0;
        List<ManifestEntry> inline = List.of();
        Optional<ObjectRef> continuation = Optional.empty();
        boolean contentKept = kind == Kind.FILE;
        if (kind == Kind.FILE) {
            fileLength = in.getLong();
            if (fileLength < 0) {
                throw new FormatException("negative file length");
            }
            digest = new byte[Sha256.LENGTH];
            in.get(digest);
            segmentCount = in.getInt();
            if (segmentCount < 0) {
                throw new FormatException("negative segment count");
            }
            int inlineCount = in.getInt();
            if (inlineCount < 0 || inlineCount > segmentCount || inlineCount > in.remaining() / ManifestEntry.LENGTH) {
                throw new FormatException("inline manifest count out of bounds");
            }
            List<ManifestEntry> entries = new ArrayList<>(inlineCount);
            for (int i = 0; i < inlineCount; i++) {
                entries.add(ManifestEntry.read(in));
            }
            inline = entries;
            int present = in.get() & 0xff;
            if (present == CONTINUATION) {
                continuation = Optional.of(ObjectRef.read(in));
            } else if (present == CONTENT_NOT_KEPT) {
                if (segmentCount != 0) {
                    throw new FormatException("a version without content names segments");
                }
                contentKept = false;
            } else if (present != NO_CONTINUATION) {
                throw new FormatException("bad continuation flag");
            }
            if (inlineCount < segmentCount && continuation.isEmpty()) {
                throw new FormatException("segments missing without a continuation page");
            }
            content = new Content(Sha256.hex(digest), fileLength);
        }
        Version version = new Version(
                id,
                new RepositoryPath(FormatParsing.utf8(path)),
                kind,
                new Dot(new ActorId(actor.encoded()), seq),
                VersionVector.of(vector),
                parents,
                content,
                Attributes.of(attributes));
        return new Encoded(version, fileLength, digest, segmentCount, inline, continuation, contentKept);
    }

    static int kindCode(Kind kind) {
        return switch (kind) {
            case FILE -> 1;
            case DIRECTORY -> 2;
            case TOMBSTONE -> 3;
        };
    }

    static Kind kindFromCode(int code) {
        return switch (code) {
            case 1 -> Kind.FILE;
            case 2 -> Kind.DIRECTORY;
            case 3 -> Kind.TOMBSTONE;
            default -> throw new FormatException("unknown version kind " + code);
        };
    }

    static Identifier readId(ByteBuffer in) {
        if (in.remaining() < Identifier.LENGTH) {
            throw new FormatException("truncated identifier");
        }
        byte[] id = new byte[Identifier.LENGTH];
        in.get(id);
        return new Identifier(id);
    }
}
