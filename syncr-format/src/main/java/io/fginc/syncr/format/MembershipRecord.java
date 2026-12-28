package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectEnvelope;
import io.fginc.syncr.crypto.UnsupportedFormatException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A MEMBERSHIP record (FORMAT.md section 8, kind 6): the transition into
 * epoch {@code epoch}. It is sealed under the keys of the epoch it opens, so
 * only a client holding the new epoch root can read it, and it carries the
 * previous epoch's root so that client can still read everything published
 * before. The retired list is cumulative: the newest record alone says which
 * actors are fenced and where each one's accepted history ends. Written to
 * {@code membership/<epoch>} with the epoch zero-padded to ten digits.
 */
public record MembershipRecord(
        Identifier repoId,
        int epoch,
        Identifier actor,
        byte[] previousEpochRoot,
        List<Identifier> retained,
        List<Retired> retired,
        long displayTimestamp) {

    public static final String NAMESPACE = "membership";
    public static final int MAX_MEMBERS = 100_000;
    public static final int ROOT_LENGTH = 32;

    /**
     * An actor excluded in {@code epoch}. Commits it published up to
     * {@code lastSeq} (whose wire hash is {@code lastHash}) stay accepted;
     * anything above is rejected. {@code lastSeq} 0 means it never published.
     */
    public record Retired(Identifier actor, int epoch, long lastSeq, byte[] lastHash) {
        public Retired {
            if (lastHash.length != Sha256.LENGTH) {
                throw new FormatException("fence hash must be 32 bytes");
            }
            if (lastSeq < 0) {
                throw new FormatException("fence sequence must not be negative");
            }
            if (epoch < 2) {
                throw new FormatException("an actor can only be retired from epoch 2 on");
            }
        }

        /** True when a commit with this sequence and hash is beyond the accepted history. */
        public boolean fences(long seq, byte[] wireHash) {
            return seq > lastSeq || (seq == lastSeq && !Arrays.equals(wireHash, lastHash));
        }
    }

    public MembershipRecord {
        if (epoch < 2) {
            throw new FormatException("membership records start at epoch 2");
        }
        if (previousEpochRoot.length != ROOT_LENGTH) {
            throw new FormatException("previous epoch root must be 32 bytes");
        }
        if (retained.size() > MAX_MEMBERS || retired.size() > MAX_MEMBERS) {
            throw new FormatException("too many members");
        }
        retained = List.copyOf(retained);
        retired = List.copyOf(retired);
    }

    public static String name(int epoch) {
        return String.format("%010d", epoch);
    }

    /** The epoch a membership object name denotes, or -1 when the name is not one. */
    public static int epochOf(String name) {
        if (name.length() != 10 || !name.chars().allMatch(Character::isDigit)) {
            return -1;
        }
        try {
            return Integer.parseInt(name);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public String name() {
        return name(epoch);
    }

    public byte[] encode() {
        ByteBuffer out = ByteBuffer.allocate(Identifier.LENGTH
                + 2
                + 4
                + 4
                + Identifier.LENGTH
                + ROOT_LENGTH
                + 4
                + retained.size() * Identifier.LENGTH
                + 4
                + retired.size() * (Identifier.LENGTH + 4 + 8 + Sha256.LENGTH)
                + 8);
        out.put(repoId.bytes());
        out.putShort((short) ObjectEnvelope.FORMAT_MAJOR);
        out.putInt(0); // mandatory feature flags
        out.putInt(epoch);
        out.put(actor.bytes());
        out.put(previousEpochRoot);
        out.putInt(retained.size());
        for (Identifier id : retained) {
            out.put(id.bytes());
        }
        out.putInt(retired.size());
        for (Retired r : retired) {
            out.put(r.actor().bytes());
            out.putInt(r.epoch());
            out.putLong(r.lastSeq());
            out.put(r.lastHash());
        }
        out.putLong(displayTimestamp);
        return out.array();
    }

    public static MembershipRecord decode(byte[] payload) {
        return FormatParsing.decode("MembershipRecord", () -> decodePayload(payload));
    }

    private static MembershipRecord decodePayload(byte[] payload) {
        ByteBuffer in = ByteBuffer.wrap(payload);
        Identifier repoId = RecordCodec.readId(in);
        int major = in.getShort() & 0xffff;
        UnsupportedFormatException.requireMajor("the membership record", major);
        int flags = in.getInt();
        UnsupportedFormatException.requireNoFlags("the membership record", flags);
        int epoch = in.getInt();
        Identifier actor = RecordCodec.readId(in);
        byte[] root = new byte[ROOT_LENGTH];
        in.get(root);
        int retainedCount = in.getInt();
        if (retainedCount < 0 || retainedCount > MAX_MEMBERS || retainedCount > in.remaining() / Identifier.LENGTH) {
            throw new FormatException("retained count out of bounds");
        }
        List<Identifier> retained = new ArrayList<>(retainedCount);
        for (int i = 0; i < retainedCount; i++) {
            retained.add(RecordCodec.readId(in));
        }
        int retiredCount = in.getInt();
        int retiredLength = Identifier.LENGTH + 4 + 8 + Sha256.LENGTH;
        if (retiredCount < 0 || retiredCount > MAX_MEMBERS || retiredCount > in.remaining() / retiredLength) {
            throw new FormatException("retired count out of bounds");
        }
        List<Retired> retired = new ArrayList<>(retiredCount);
        for (int i = 0; i < retiredCount; i++) {
            Identifier a = RecordCodec.readId(in);
            int e = in.getInt();
            long seq = in.getLong();
            byte[] hash = new byte[Sha256.LENGTH];
            in.get(hash);
            retired.add(new Retired(a, e, seq, hash));
        }
        if (in.remaining() != 8) {
            throw new FormatException("membership record length is wrong");
        }
        long timestamp = in.getLong();
        return new MembershipRecord(repoId, epoch, actor, root, retained, retired, timestamp);
    }
}
