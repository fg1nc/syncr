package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectEnvelope;
import io.fginc.syncr.crypto.UnsupportedFormatException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * A CHECKPOINT root (FORMAT.md section 9): an anchor a fresh client can
 * start from instead of replaying every commit. It names, per actor, the
 * last commit whose whole chain the writer had indexed (sequence and wire
 * hash: the chain of predecessor hashes below it is thereby fixed), and
 * points at a CHANGESET tree holding every retained version and manifest.
 * A checkpoint never prunes: a reader adopts its versions and then indexes
 * the commits above the frontier as usual. Written under
 * {@code checkpoints/<actor>/<seq>} where {@code seq} is the writer's own
 * commit sequence at the time, so names never collide.
 */
public record Checkpoint(
        Identifier repoId,
        int epoch,
        Identifier actor,
        long seq,
        List<Frontier> frontier,
        ObjectRef changesetRoot,
        long versionCount,
        long displayTimestamp) {

    public static final String NAMESPACE = "checkpoints";
    public static final int MAX_FRONTIER = 100_000;

    /** The last commit of one actor the checkpoint covers, and its wire hash. */
    public record Frontier(Identifier actor, long seq, byte[] wireHash) {
        public Frontier {
            if (wireHash.length != Sha256.LENGTH) {
                throw new FormatException("frontier hash must be 32 bytes");
            }
            if (seq < 1) {
                throw new FormatException("frontier sequence must be positive");
            }
        }
    }

    public Checkpoint {
        if (epoch < 1 || versionCount < 0) {
            throw new FormatException("checkpoint epoch or version count out of bounds");
        }
        java.util.Set<Identifier> actors = new java.util.HashSet<>();
        for (Frontier entry : frontier) {
            if (!actors.add(entry.actor())) {
                throw new FormatException("duplicate checkpoint frontier actor");
            }
        }
        if (seq < 0) {
            throw new FormatException("checkpoint sequence must not be negative");
        }
        if (frontier.size() > MAX_FRONTIER) {
            throw new FormatException("too many frontier entries");
        }
        frontier = List.copyOf(frontier);
    }

    public static String namespace(Identifier actor) {
        return NAMESPACE + "/" + actor.encoded();
    }

    public String namespace() {
        return namespace(actor);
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
                + 4
                + frontier.size() * (Identifier.LENGTH + 8 + Sha256.LENGTH)
                + ObjectRef.LENGTH
                + 8
                + 8);
        out.put(repoId.bytes());
        out.putShort((short) ObjectEnvelope.FORMAT_MAJOR);
        out.putInt(0); // mandatory feature flags
        out.putInt(epoch);
        out.put(actor.bytes());
        out.putLong(seq);
        out.putInt(frontier.size());
        for (Frontier f : frontier) {
            out.put(f.actor().bytes());
            out.putLong(f.seq());
            out.put(f.wireHash());
        }
        changesetRoot.write(out);
        out.putLong(versionCount);
        out.putLong(displayTimestamp);
        return out.array();
    }

    public static Checkpoint decode(byte[] payload) {
        return FormatParsing.decode("Checkpoint", () -> decodePayload(payload));
    }

    private static Checkpoint decodePayload(byte[] payload) {
        ByteBuffer in = ByteBuffer.wrap(payload);
        Identifier repoId = RecordCodec.readId(in);
        int major = in.getShort() & 0xffff;
        UnsupportedFormatException.requireMajor("the checkpoint", major);
        int flags = in.getInt();
        UnsupportedFormatException.requireNoFlags("the checkpoint", flags);
        int epoch = in.getInt();
        Identifier actor = RecordCodec.readId(in);
        long seq = in.getLong();
        int count = in.getInt();
        if (count < 0 || count > MAX_FRONTIER || count > in.remaining() / (Identifier.LENGTH + 8 + Sha256.LENGTH)) {
            throw new FormatException("frontier count out of bounds");
        }
        List<Frontier> frontier = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            Identifier a = RecordCodec.readId(in);
            long s = in.getLong();
            byte[] hash = new byte[Sha256.LENGTH];
            in.get(hash);
            frontier.add(new Frontier(a, s, hash));
        }
        ObjectRef root = ObjectRef.read(in);
        long versions = in.getLong();
        long timestamp = in.getLong();
        if (in.hasRemaining()) {
            throw new FormatException("trailing bytes in checkpoint");
        }
        return new Checkpoint(repoId, epoch, actor, seq, frontier, root, versions, timestamp);
    }
}
