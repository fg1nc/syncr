package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectKind;
import java.io.IOException;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

/** Reads records, changesets and file bytes back, verifying every signature, hash and digest on the way. */
public final class RepositoryReader {

    private final ObjectSealer sealer;

    public RepositoryReader(ObjectSealer sealer) {
        this.sealer = sealer;
    }

    /** Parses the decrypted payload of a COMMIT object, refusing one that its actor did not sign. */
    public static Commit commit(byte[] payload) {
        return signed(ObjectKind.COMMIT, payload, Commit::decode, Commit::actor);
    }

    private static <T> T signed(
            ObjectKind kind, byte[] payload, Function<byte[], T> decode, Function<T, Identifier> actor) {
        SignedRecord.Opened opened = SignedRecord.open(kind, payload);
        T record = decode.apply(opened.record());
        if (!opened.signer().equals(actor.apply(record))) {
            throw new FormatException(
                    kind + " record names actor " + actor.apply(record) + " but was signed by " + opened.signer());
        }
        return record;
    }

    /** Fetches and authenticates a commit root by its deterministic name; returns the hash of the wire object too. */
    public record ReadCommit(Commit commit, byte[] wireHash) {}

    public ReadCommit readCommit(ObjectFetcher fetcher, Identifier actor, long seq) {
        String namespace = ObjectSealer.commitNamespace(actor, seq);
        String name = ObjectSealer.commitName(seq);
        byte[] bytes = fetcher.fetch(namespace, name);
        Commit commit = commit(sealer.open(ObjectKind.COMMIT, namespace, name, bytes));
        if (!commit.actor().equals(actor) || commit.seq() != seq) {
            throw new FormatException("commit " + namespace + "/" + name + " claims another actor or sequence");
        }
        return new ReadCommit(commit, Sha256.of(bytes));
    }

    public Checkpoint readCheckpoint(ObjectFetcher fetcher, Identifier actor, long seq) {
        String namespace = Checkpoint.namespace(actor);
        String name = ObjectSealer.commitName(seq);
        byte[] bytes = fetcher.fetch(namespace, name);
        Checkpoint checkpoint = signed(
                ObjectKind.CHECKPOINT,
                sealer.open(ObjectKind.CHECKPOINT, namespace, name, bytes),
                Checkpoint::decode,
                Checkpoint::actor);
        if (!checkpoint.actor().equals(actor) || checkpoint.seq() != seq) {
            throw new FormatException("checkpoint " + namespace + "/" + name + " claims another actor or sequence");
        }
        return checkpoint;
    }

    /** Fetches and authenticates the membership record opening {@code epoch}; the sealer must hold that epoch's keys. */
    public MembershipRecord readMembership(ObjectFetcher fetcher, int epoch) {
        String name = MembershipRecord.name(epoch);
        byte[] bytes = fetcher.fetch(MembershipRecord.NAMESPACE, name);
        MembershipRecord record = signed(
                ObjectKind.MEMBERSHIP,
                sealer.open(ObjectKind.MEMBERSHIP, MembershipRecord.NAMESPACE, name, bytes),
                MembershipRecord::decode,
                MembershipRecord::actor);
        if (record.epoch() != epoch) {
            throw new FormatException("membership record " + name + " claims epoch " + record.epoch());
        }
        return record;
    }

    public MaintenanceRecord.Intent readIntent(ObjectFetcher fetcher, long seq) {
        String name = MaintenanceRecord.name(seq);
        byte[] bytes = fetcher.fetch(MaintenanceRecord.INTENTS, name);
        MaintenanceRecord.Intent intent = signed(
                ObjectKind.MAINTENANCE,
                sealer.open(ObjectKind.MAINTENANCE, MaintenanceRecord.INTENTS, name, bytes),
                MaintenanceRecord.Intent::decode,
                MaintenanceRecord.Intent::actor);
        if (intent.seq() != seq) {
            throw new FormatException("maintenance intent " + name + " claims sequence " + intent.seq());
        }
        return intent;
    }

    public MaintenanceRecord.Ack readAck(ObjectFetcher fetcher, long seq, Identifier actor) {
        String namespace = MaintenanceRecord.acksNamespace(seq);
        byte[] bytes = fetcher.fetch(namespace, actor.encoded());
        MaintenanceRecord.Ack ack = signed(
                ObjectKind.MAINTENANCE,
                sealer.open(ObjectKind.MAINTENANCE, namespace, actor.encoded(), bytes),
                MaintenanceRecord.Ack::decode,
                MaintenanceRecord.Ack::actor);
        if (ack.seq() != seq || !ack.actor().equals(actor)) {
            throw new FormatException("maintenance ack " + namespace + "/" + actor + " claims another intent or actor");
        }
        return ack;
    }

    public RecreatedRecord.Pointer readRecreated(ObjectFetcher fetcher) {
        byte[] bytes = fetcher.fetch(RecreatedRecord.NAMESPACE, RecreatedRecord.NAME);
        return signed(
                ObjectKind.RECREATED,
                sealer.open(ObjectKind.RECREATED, RecreatedRecord.NAMESPACE, RecreatedRecord.NAME, bytes),
                RecreatedRecord.Pointer::decode,
                RecreatedRecord.Pointer::actor);
    }

    public RecreatedRecord.Ack readRecreatedAck(ObjectFetcher fetcher, Identifier actor) {
        byte[] bytes = fetcher.fetch(RecreatedRecord.ACKS, actor.encoded());
        RecreatedRecord.Ack ack = signed(
                ObjectKind.RECREATED,
                sealer.open(ObjectKind.RECREATED, RecreatedRecord.ACKS, actor.encoded(), bytes),
                RecreatedRecord.Ack::decode,
                RecreatedRecord.Ack::actor);
        if (!ack.actor().equals(actor)) {
            throw new FormatException("recreated ack " + actor + " claims another actor");
        }
        return ack;
    }

    public List<ChangesetRecord> readCheckpointRecords(ObjectFetcher fetcher, Checkpoint checkpoint) {
        return Changeset.read(checkpoint.changesetRoot(), fetcher, sealer);
    }

    /** The wire hash of a stored commit, or empty when it cannot be fetched: how a checkpoint's frontier is validated. */
    public java.util.Optional<byte[]> commitHash(ObjectFetcher fetcher, Identifier actor, long seq) {
        try {
            return java.util.Optional.of(
                    Sha256.of(fetcher.fetch(ObjectSealer.commitNamespace(actor, seq), ObjectSealer.commitName(seq))));
        } catch (FormatException e) {
            return java.util.Optional.empty();
        }
    }

    public List<ChangesetRecord> readChangeset(ObjectFetcher fetcher, Commit commit) {
        return Changeset.read(commit.changesetRoot(), fetcher, sealer);
    }

    /** True when every dependency the root lists can be fetched and matches its hash; the pending-dependencies check. */
    public boolean dependenciesComplete(ObjectFetcher fetcher, Commit commit) {
        try {
            for (ObjectRef ref : commit.dependencies()) {
                fetcher.fetchVerified(ref);
            }
            return true;
        } catch (FormatException e) {
            return false;
        }
    }

    private byte[] openData(ObjectFetcher fetcher, ObjectRef ref) {
        return sealer.open(ObjectKind.DATA, ref.namespace(), ref.name().encoded(), fetcher.fetchVerified(ref));
    }

    /** Local staging only. Scope this to a single batch, never to verification or a workspace. */
    public PackedRestore packedRestore(ObjectFetcher fetcher) {
        return new PackedRestore(fetcher);
    }

    /** Reuses at most one authenticated DATA payload between single-entry files in the same pack. */
    public final class PackedRestore implements AutoCloseable {
        private final ObjectFetcher fetcher;
        private ObjectRef cached;
        private byte[] payload;

        private PackedRestore(ObjectFetcher fetcher) {
            this.fetcher = fetcher;
        }

        public void restore(FileManifest manifest, OutputStream destination) throws IOException {
            if (sealer.size().b() > (4 << 20) || manifest.entries().size() != 1) {
                clear();
                RepositoryReader.this.restore(fetcher, manifest, destination);
                return;
            }
            ManifestEntry entry = manifest.entries().getFirst();
            // The full reference includes the expected wire hash, even for an already seen name.
            if (!entry.object().equals(cached)) {
                clear();
                payload = openData(fetcher, entry.object());
                cached = entry.object();
            }
            if (entry.offset() + (long) entry.length() > payload.length) {
                throw new FormatException("manifest entry points outside its object or file");
            }
            // FileManifest already checks the total length. Only expose this file to the stream.
            byte[] file = Arrays.copyOfRange(payload, entry.offset(), entry.offset() + entry.length());
            if (!Arrays.equals(Sha256.of(file), manifest.digest())) {
                throw new FormatException("reconstructed bytes do not match the manifest digest");
            }
            destination.write(file);
        }

        private void clear() {
            if (payload != null) Arrays.fill(payload, (byte) 0);
            cached = null;
            payload = null;
        }

        @Override
        public void close() {
            clear();
        }
    }

    /** Rebuilds a file, verifying each object's hash and the whole file's digest; nothing is written on failure. */
    public void restore(ObjectFetcher fetcher, FileManifest manifest, OutputStream destination) throws IOException {
        // Validate first so a malformed manifest cannot write to the caller. A second
        // pass writes using one cached object, rather than keeping an entire file in RAM.
        MessageDigest digest = Sha256.newDigest();
        long written = 0;
        ObjectRef cached = null;
        byte[] payload = null;
        for (ManifestEntry entry : manifest.entries()) {
            if (!entry.object().equals(cached)) {
                payload = openData(fetcher, entry.object());
                cached = entry.object();
            }
            if (entry.offset() + (long) entry.length() > payload.length
                    || written > manifest.fileLength() - entry.length()) {
                throw new FormatException("manifest entry points outside its object or file");
            }
            digest.update(payload, entry.offset(), entry.length());
            written += entry.length();
        }
        if (written != manifest.fileLength() || !Arrays.equals(digest.digest(), manifest.digest())) {
            throw new FormatException("reconstructed bytes do not match the manifest digest");
        }
        cached = null;
        for (ManifestEntry entry : manifest.entries()) {
            if (!entry.object().equals(cached)) {
                payload = openData(fetcher, entry.object());
                cached = entry.object();
            }
            destination.write(payload, entry.offset(), entry.length());
        }
    }
}
