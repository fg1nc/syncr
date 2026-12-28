package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import java.nio.ByteBuffer;
import java.util.Optional;
import java.util.function.Consumer;

/** Bounded page decoders for durable walkers: callbacks never retain a complete tree or file. */
public final class DependencyPages {
    private DependencyPages() {}

    public static void changeset(
            byte[] payload, int depth, Consumer<ObjectRef> child, Consumer<RecordCodec.Encoded> record) {
        FormatParsing.decode("changeset page", () -> {
            if (depth < 1 || depth > Limits.CHANGESET_DEPTH) {
                throw new FormatException("changeset depth out of bounds");
            }
            ByteBuffer in = ByteBuffer.wrap(payload);
            int kind = in.get() & 255;
            int count = in.getInt();
            if (count < 0 || count > in.remaining()) {
                throw new FormatException("changeset page count out of bounds");
            }
            if (kind == 2) {
                if (depth == Limits.CHANGESET_DEPTH || count == 0 || count > in.remaining() / ObjectRef.LENGTH) {
                    throw new FormatException("changeset interior out of bounds");
                }
                for (int i = 0; i < count; i++) child.accept(ObjectRef.read(in));
            } else if (kind == 1) {
                for (int i = 0; i < count; i++) record.accept(RecordCodec.decode(in));
            } else {
                throw new FormatException("unknown changeset page kind");
            }
            if (in.hasRemaining()) throw new FormatException("trailing changeset page bytes");
            return null;
        });
    }

    public record Manifest(int entries, Optional<ObjectRef> next) {}

    public static Manifest manifest(byte[] payload, int remaining, Consumer<ManifestEntry> entry) {
        return FormatParsing.decode("manifest page", () -> {
            ByteBuffer in = ByteBuffer.wrap(payload);
            int count = in.getInt();
            if (count <= 0 || count > remaining || count > (in.remaining() - 1) / ManifestEntry.LENGTH) {
                throw new FormatException("manifest page count out of bounds");
            }
            for (int i = 0; i < count; i++) entry.accept(ManifestEntry.read(in));
            int present = in.get() & 255;
            if (present > 1) throw new FormatException("bad manifest continuation flag");
            Optional<ObjectRef> next = present == 1 ? Optional.of(ObjectRef.read(in)) : Optional.empty();
            if (in.hasRemaining()) throw new FormatException("trailing manifest page bytes");
            if (next.isPresent() == (remaining == count)) {
                throw new FormatException("manifest continuation differs from declared entry count");
            }
            return new Manifest(count, next);
        });
    }
}
