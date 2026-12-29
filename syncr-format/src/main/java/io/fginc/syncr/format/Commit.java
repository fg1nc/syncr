package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectEnvelope;
import io.fginc.syncr.crypto.UnsupportedFormatException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * The COMMIT root of FORMAT.md section 8. Its name is deterministic, so a
 * retry after an ambiguous upload reads the exact name back; two different
 * objects under one name are a fork of the author chain. With
 * {@code ownObjects} the commit states that every object it reaches was
 * uploaded by its actor, which readers check on the names; a commit without
 * it comes from syncr 0.4 and may reuse the objects of another device.
 */
public record Commit(
        Identifier repoId,
        int epoch,
        Identifier actor,
        long seq,
        Optional<byte[]> previousHash,
        ObjectRef changesetRoot,
        List<ObjectRef> dependencies,
        long displayTimestamp,
        boolean ownObjects) {

    /** Mandatory flag: every object the commit reaches was uploaded by its actor. */
    static final int OWN_OBJECTS = 1;

    public Commit(
            Identifier repoId,
            int epoch,
            Identifier actor,
            long seq,
            Optional<byte[]> previousHash,
            ObjectRef changesetRoot,
            List<ObjectRef> dependencies,
            long displayTimestamp) {
        this(repoId, epoch, actor, seq, previousHash, changesetRoot, dependencies, displayTimestamp, true);
    }

    public Commit {
        if (seq < 1) {
            throw new FormatException("commit sequence must be positive");
        }
        if (previousHash.isPresent() && previousHash.get().length != Sha256.LENGTH) {
            throw new FormatException("previous hash must be 32 bytes");
        }
        if (dependencies.size() > Limits.DEPENDENCIES) {
            throw new FormatException("too many dependencies");
        }
        dependencies = List.copyOf(dependencies);
    }

    public String namespace() {
        return ObjectSealer.commitNamespace(actor, seq);
    }

    public String name() {
        return ObjectSealer.commitName(seq);
    }

    public byte[] encode() {
        ByteBuffer out = ByteBuffer.allocate(Identifier.LENGTH
                + 2
                + 4
                + 4
                + Identifier.LENGTH
                + 8
                + Identifier.LENGTH
                + Sha256.LENGTH
                + ObjectRef.LENGTH
                + 4
                + dependencies.size() * ObjectRef.LENGTH
                + 8);
        out.put(repoId.bytes())
                .putShort((short) ObjectEnvelope.FORMAT_MAJOR)
                .putInt(ownObjects ? OWN_OBJECTS : 0)
                .putInt(epoch);
        out.put(actor.bytes()).putLong(seq);
        // previousCommitName is implied by (actor, seq - 1) in this layout; the slot stays for section 8's shape.
        out.put(new byte[Identifier.LENGTH]);
        out.put(previousHash.orElse(new byte[Sha256.LENGTH]));
        changesetRoot.write(out);
        out.putInt(dependencies.size());
        dependencies.forEach(d -> d.write(out));
        out.putLong(displayTimestamp);
        if (out.hasRemaining()) {
            throw new IllegalStateException("commit length arithmetic is wrong");
        }
        return out.array();
    }

    public static Commit decode(byte[] payload) {
        return FormatParsing.decode("Commit", () -> decodePayload(payload));
    }

    private static Commit decodePayload(byte[] payload) {
        ByteBuffer in = ByteBuffer.wrap(payload);
        Identifier repoId = RecordCodec.readId(in);
        int major = in.getShort() & 0xffff;
        UnsupportedFormatException.requireMajor("the commit", major);
        int flags = in.getInt();
        UnsupportedFormatException.requireFlags("the commit", flags, OWN_OBJECTS);
        int epoch = in.getInt();
        Identifier actor = RecordCodec.readId(in);
        long seq = in.getLong();
        RecordCodec.readId(in);
        byte[] previous = new byte[Sha256.LENGTH];
        in.get(previous);
        Optional<byte[]> previousHash =
                Arrays.equals(previous, new byte[Sha256.LENGTH]) ? Optional.empty() : Optional.of(previous);
        ObjectRef root = ObjectRef.read(in);
        int count = in.getInt();
        if (count < 0 || count > in.remaining() / ObjectRef.LENGTH) {
            throw new FormatException("dependency count out of bounds");
        }
        List<ObjectRef> dependencies = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            dependencies.add(ObjectRef.read(in));
        }
        long timestamp = in.getLong();
        if (in.hasRemaining()) {
            throw new FormatException("trailing bytes in commit");
        }
        return new Commit(
                repoId, epoch, actor, seq, previousHash, root, dependencies, timestamp, (flags & OWN_OBJECTS) != 0);
    }
}
