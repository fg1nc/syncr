package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.Version;
import java.io.IOException;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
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

    /**
     * A checkpoint root and the hash of its wire object. {@code checkpoint} is empty for one written by
     * syncr 0.4, which covers several authors: only its objects matter, through {@code changesetRoot}.
     */
    public record ReadCheckpoint(Optional<Checkpoint> checkpoint, ObjectRef changesetRoot, byte[] wireHash) {}

    /** Fetches and authenticates a checkpoint root by its name; only its subject may have written it. */
    public ReadCheckpoint readCheckpoint(ObjectFetcher fetcher, Identifier subject, long number) {
        String namespace = Checkpoint.namespace(subject);
        String name = Checkpoint.name(number);
        byte[] bytes = fetcher.fetch(namespace, name);
        Checkpoint.Decoded decoded = signed(
                ObjectKind.CHECKPOINT,
                sealer.open(ObjectKind.CHECKPOINT, namespace, name, bytes),
                Checkpoint::decode,
                Checkpoint.Decoded::writer);
        if (!decoded.writer().equals(subject)) {
            throw new FormatException("checkpoint " + namespace + "/" + name + " was written by another device");
        }
        decoded.checkpoint().ifPresent(checkpoint -> {
            if (!checkpoint.subject().equals(subject) || checkpoint.number() != number) {
                throw new FormatException("checkpoint " + namespace + "/" + name + " claims another author or number");
            }
        });
        return new ReadCheckpoint(decoded.checkpoint(), decoded.changesetRoot(), Sha256.of(bytes));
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

    /**
     * Every version the checkpoint covers. Refuses records of another author, records beyond its last commit,
     * a count that differs from the root, and objects that the subject did not upload where it says it did.
     */
    public List<ChangesetRecord> readCheckpointRecords(ObjectFetcher fetcher, Checkpoint checkpoint) {
        Identifier subject = checkpoint.subject();
        List<ChangesetRecord> records =
                Changeset.read(checkpoint.changesetRoot(), ownOnly(fetcher, subject, "the checkpoint"), sealer);
        if (records.size() != checkpoint.versionCount()) {
            throw new FormatException(
                    "the checkpoint holds " + records.size() + " versions instead of " + checkpoint.versionCount());
        }
        Set<Object> operations = new HashSet<>();
        for (ChangesetRecord record : records) {
            Version version = record.version();
            if (!version.dot().actor().value().equals(subject.encoded())
                    || version.dot().sequence() < 1
                    || version.dot().sequence() > checkpoint.lastSeq()) {
                throw new FormatException("the checkpoint holds a version outside the history it covers");
            }
            if (!operations.add(version.id()) || !operations.add(List.of(version.path(), version.dot()))) {
                throw new FormatException("the checkpoint repeats a version");
            }
            if (version.dot().sequence() >= checkpoint.ownObjectsFrom()) {
                requireOwn(subject, record, "the checkpoint");
            }
        }
        return records;
    }

    private void requireOwn(Identifier author, ChangesetRecord record, String what) {
        record.manifest()
                .ifPresent(manifest -> manifest.entries()
                        .forEach(entry -> requireOwn(author, entry.object().name(), what)));
    }

    /** Refuses an object that {@code author} did not upload; {@code what} names the record in the message. */
    public void requireOwn(Identifier author, Identifier object, String what) {
        if (!sealer.uploadedBy(author, object)) {
            throw new FormatException(what + " uses data that another device uploaded");
        }
    }

    /** Checks the name of every page before it is fetched. */
    private ObjectFetcher ownOnly(ObjectFetcher fetcher, Identifier author, String what) {
        return (namespace, name) -> {
            requireOwn(author, Identifier.parse(name), what);
            return fetcher.fetch(namespace, name);
        };
    }

    /** The wire hash of a stored commit, or empty when it cannot be fetched: how a checkpoint's frontier is validated. */
    public Optional<byte[]> commitHash(ObjectFetcher fetcher, Identifier actor, long seq) {
        try {
            return Optional.of(
                    Sha256.of(fetcher.fetch(ObjectSealer.commitNamespace(actor, seq), ObjectSealer.commitName(seq))));
        } catch (FormatException e) {
            return Optional.empty();
        }
    }

    /** The versions of a commit, each with its content. A commit that states it owns its objects is held to it. */
    public List<ChangesetRecord> readChangeset(ObjectFetcher fetcher, Commit commit) {
        ObjectFetcher pages = commit.ownObjects() ? ownOnly(fetcher, commit.actor(), "the commit") : fetcher;
        if (commit.ownObjects()) {
            commit.dependencies().forEach(ref -> requireOwn(commit.actor(), ref.name(), "the commit"));
        }
        List<ChangesetRecord> records = Changeset.read(commit.changesetRoot(), pages, sealer);
        for (ChangesetRecord record : records) {
            if (record.version().kind() == Kind.FILE && !record.contentKept()) {
                throw new FormatException("a commit names a file without its content");
            }
            if (commit.ownObjects()) {
                requireOwn(commit.actor(), record, "the commit");
            }
        }
        return records;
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
