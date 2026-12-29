package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectEnvelope;
import io.fginc.syncr.crypto.UnsupportedFormatException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Optional;

/**
 * A CHECKPOINT root (FORMAT.md section 8): the history of one author, the
 * {@code subject}, up to and including commit {@code lastSeq}, whose wire
 * hash it states. Its CHANGESET tree holds the record of every version the
 * subject published until then, so a reader can index those commits without
 * fetching them. A version whose content was given up keeps its record and
 * has no manifest.
 *
 * <p>Checkpoints of a subject are numbered and each names the hash of the
 * one before, so a missing or replaced checkpoint shows. The first one has
 * no {@code previousHash}. Versions published at or after
 * {@code ownObjectsFrom} use only objects that the subject uploaded; the
 * earlier ones come from syncr 0.4 and may share the objects of another
 * device.
 */
public record Checkpoint(
        Identifier repoId,
        int epoch,
        Identifier writer,
        Identifier subject,
        long number,
        long lastSeq,
        byte[] lastHash,
        Optional<byte[]> previousHash,
        long ownObjectsFrom,
        ObjectRef changesetRoot,
        long versionCount,
        long displayTimestamp) {

    public static final String NAMESPACE = "checkpoints";

    /** Mandatory flag: the checkpoint covers one author. One without it comes from syncr 0.4 and covers several. */
    static final int ONE_AUTHOR = 1;

    private static final int LENGTH = Identifier.LENGTH
            + 2
            + 4
            + 4
            + 2 * Identifier.LENGTH
            + 8
            + 8
            + 2 * Sha256.LENGTH
            + 8
            + ObjectRef.LENGTH
            + 8
            + 8;

    public Checkpoint {
        if (epoch < 1 || versionCount < 0) {
            throw new FormatException("checkpoint epoch or version count out of bounds");
        }
        if (number < 1 || lastSeq < 1) {
            throw new FormatException("checkpoint number and last commit must be positive");
        }
        if (ownObjectsFrom < 1 || ownObjectsFrom - 1 > lastSeq) {
            throw new FormatException("checkpoint names a commit beyond its last one");
        }
        if (lastHash.length != Sha256.LENGTH
                || previousHash.isPresent() && previousHash.get().length != Sha256.LENGTH) {
            throw new FormatException("checkpoint hashes must be 32 bytes");
        }
    }

    public static String namespace(Identifier subject) {
        return NAMESPACE + "/" + subject.encoded();
    }

    public static String name(long number) {
        return ObjectSealer.commitName(number);
    }

    public String namespace() {
        return namespace(subject);
    }

    public String name() {
        return name(number);
    }

    public byte[] encode() {
        ByteBuffer out = ByteBuffer.allocate(LENGTH);
        out.put(repoId.bytes());
        out.putShort((short) ObjectEnvelope.FORMAT_MAJOR);
        out.putInt(ONE_AUTHOR);
        out.putInt(epoch);
        out.put(writer.bytes());
        out.put(subject.bytes());
        out.putLong(number);
        out.putLong(lastSeq);
        out.put(lastHash);
        out.put(previousHash.orElse(new byte[Sha256.LENGTH]));
        out.putLong(ownObjectsFrom);
        changesetRoot.write(out);
        out.putLong(versionCount);
        out.putLong(displayTimestamp);
        return out.array();
    }

    /**
     * What a stored checkpoint says. {@code checkpoint} is empty for one written by syncr 0.4: its objects
     * stay reachable through {@code changesetRoot}, and the commits it covers are read instead.
     */
    record Decoded(Identifier writer, Optional<Checkpoint> checkpoint, ObjectRef changesetRoot) {}

    static Decoded decode(byte[] payload) {
        return FormatParsing.decode("Checkpoint", () -> decodePayload(payload));
    }

    private static Decoded decodePayload(byte[] payload) {
        ByteBuffer in = ByteBuffer.wrap(payload);
        Identifier repoId = RecordCodec.readId(in);
        int major = in.getShort() & 0xffff;
        UnsupportedFormatException.requireMajor("the checkpoint", major);
        int flags = in.getInt();
        UnsupportedFormatException.requireFlags("the checkpoint", flags, ONE_AUTHOR);
        int epoch = in.getInt();
        Identifier writer = RecordCodec.readId(in);
        if ((flags & ONE_AUTHOR) == 0) {
            return new Decoded(writer, Optional.empty(), severalAuthorsRoot(in));
        }
        Identifier subject = RecordCodec.readId(in);
        long number = in.getLong();
        long lastSeq = in.getLong();
        byte[] lastHash = hash(in);
        byte[] previous = hash(in);
        long ownObjectsFrom = in.getLong();
        ObjectRef root = ObjectRef.read(in);
        long versions = in.getLong();
        long timestamp = in.getLong();
        if (in.hasRemaining()) {
            throw new FormatException("trailing bytes in checkpoint");
        }
        Checkpoint checkpoint = new Checkpoint(
                repoId,
                epoch,
                writer,
                subject,
                number,
                lastSeq,
                lastHash,
                Arrays.equals(previous, new byte[Sha256.LENGTH]) ? Optional.empty() : Optional.of(previous),
                ownObjectsFrom,
                root,
                versions,
                timestamp);
        return new Decoded(writer, Optional.of(checkpoint), root);
    }

    /** The changeset root of the layout without {@link #ONE_AUTHOR}: a sequence and a list of authors come first. */
    private static ObjectRef severalAuthorsRoot(ByteBuffer in) {
        in.getLong();
        int authors = in.getInt();
        int entry = Identifier.LENGTH + 8 + Sha256.LENGTH;
        if (authors < 0 || authors > in.remaining() / entry) {
            throw new FormatException("checkpoint author count out of bounds");
        }
        in.position(in.position() + authors * entry);
        ObjectRef root = ObjectRef.read(in);
        in.getLong();
        in.getLong();
        if (in.hasRemaining()) {
            throw new FormatException("trailing bytes in checkpoint");
        }
        return root;
    }

    private static byte[] hash(ByteBuffer in) {
        byte[] hash = new byte[Sha256.LENGTH];
        in.get(hash);
        return hash;
    }
}
