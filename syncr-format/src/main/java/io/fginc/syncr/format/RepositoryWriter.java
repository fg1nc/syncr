package io.fginc.syncr.format;

import io.fginc.syncr.crypto.ActorKey;
import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Turns one commit's worth of versions and file bytes into sealed objects in
 * upload order: DATA, MANIFEST pages, CHANGESET pages, and the COMMIT root
 * last (PROTOCOL.md section 6). The engine persists the result to its spool
 * before any network write. Every record it writes is signed with the key of
 * its actor, so a writer refuses a record that names another one.
 */
public final class RepositoryWriter {

    /** A version to publish; {@code source} is present exactly for FILE versions. */
    public record Entry(Version version, Optional<ByteSource> source) {
        public static Entry file(Version version, ByteSource source) {
            return new Entry(version, Optional.of(source));
        }

        public static Entry of(Version version) {
            return new Entry(version, Optional.empty());
        }
    }

    /** Everything one publication uploads. */
    public record PublishSet(
            List<SealedObject> objects, SealedObject commit, Commit record, List<ChangesetRecord> records) {
        /** Objects then commit: the order the protocol requires. */
        public List<SealedObject> uploadOrder() {
            List<SealedObject> all = new ArrayList<>(objects);
            all.add(commit);
            return all;
        }
    }

    /** What a streamed publication is, once every object has gone to the sink: the root last. */
    public record Publication(Commit record, List<ChangesetRecord> records, int objects, Set<ObjectRef> reused) {
        public Publication(Commit record, List<ChangesetRecord> records, int objects) {
            this(record, records, objects, Set.of());
        }
    }

    private final ObjectSealer sealer;
    private final ActorKey key;
    private final Map<VersionId, DataPacker.Previous> previous;

    public RepositoryWriter(ObjectSealer sealer, ActorKey key) {
        this(sealer, key, Map.of());
    }

    /** Manifests to reuse, each of an earlier version by the same author, keyed by the new version's id. */
    public RepositoryWriter(ObjectSealer sealer, ActorKey key, Map<VersionId, DataPacker.Previous> previous) {
        this.sealer = sealer.forAuthor(key.actor());
        this.key = key;
        this.previous = Map.copyOf(previous);
    }

    private SealedObject sealSigned(ObjectKind kind, String namespace, String name, Identifier actor, byte[] record) {
        requireOwn(actor);
        return sealer.sealAt(kind, namespace, name, SignedRecord.sign(key, kind, record));
    }

    private void requireOwn(Identifier actor) {
        if (!actor.equals(key.actor())) {
            throw new IllegalArgumentException("record names actor " + actor + " but the key is " + key.actor() + "'s");
        }
    }

    /** Every object kept in memory; only for publications known to be small. */
    public PublishSet write(
            Identifier repoId,
            int epoch,
            Identifier actor,
            long seq,
            Optional<byte[]> previousHash,
            List<Entry> entries,
            long displayTimestamp)
            throws IOException {
        List<SealedObject> objects = new ArrayList<>();
        Publication publication =
                write(repoId, epoch, actor, seq, previousHash, entries, displayTimestamp, objects::add);
        SealedObject commit = objects.removeLast();
        return new PublishSet(objects, commit, publication.record(), publication.records());
    }

    /**
     * Streams the publication to the sink in upload order: data objects as the
     * files are read, then the changeset pages, then the commit root. Memory
     * stays at one object however large the publication is.
     */
    public Publication write(
            Identifier repoId,
            int epoch,
            Identifier actor,
            long seq,
            Optional<byte[]> previousHash,
            List<Entry> entries,
            long displayTimestamp,
            ObjectSink sink)
            throws IOException {
        requireOwn(actor);
        int[] count = {0};
        ObjectSink counted = object -> {
            count[0]++;
            sink.accept(object);
        };
        List<DataPacker.Handle> handles = new ArrayList<>();
        Set<ObjectRef> reused;
        try (DataPacker packer = new DataPacker(sealer, counted)) {
            for (Entry entry : entries) {
                boolean file = entry.version().kind() == Kind.FILE;
                if (file != entry.source().isPresent()) {
                    throw new FormatException("a FILE version needs bytes and nothing else may carry them");
                }
                handles.add(
                        file
                                ? packer.addFile(
                                        entry.source().get(),
                                        Optional.ofNullable(
                                                previous.get(entry.version().id())))
                                : null);
            }
            packer.finish();
            reused = packer.reused();
        }
        List<ChangesetRecord> records = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            Version v = entries.get(i).version();
            DataPacker.Handle handle = handles.get(i);
            if (handle == null) {
                records.add(ChangesetRecord.of(v));
            } else {
                if (handle.fileLength() != v.content().length()
                        || !handle.digestHex().equals(v.content().digest())) {
                    throw new FormatException("bytes of " + v.path() + " no longer match the captured version");
                }
                records.add(ChangesetRecord.of(v, handle.manifest()));
            }
        }
        Changeset.Written changeset = Changeset.write(records, sealer, counted);
        Commit commit = new Commit(
                repoId, epoch, actor, seq, previousHash, changeset.root(), changeset.dependencies(), displayTimestamp);
        counted.accept(sealSigned(ObjectKind.COMMIT, commit.namespace(), commit.name(), actor, commit.encode()));
        return new Publication(commit, List.copyOf(records), count[0], reused);
    }

    /** Seals a membership record under the keys of the epoch it opens (the sealer's current hierarchy). */
    public SealedObject writeMembership(MembershipRecord record) {
        return sealSigned(
                ObjectKind.MEMBERSHIP, MembershipRecord.NAMESPACE, record.name(), record.actor(), record.encode());
    }

    public SealedObject writeRecreated(RecreatedRecord.Pointer pointer) {
        return sealSigned(
                ObjectKind.RECREATED,
                RecreatedRecord.NAMESPACE,
                RecreatedRecord.NAME,
                pointer.actor(),
                pointer.encode());
    }

    public SealedObject writeRecreatedAck(RecreatedRecord.Ack ack) {
        return sealSigned(ObjectKind.RECREATED, RecreatedRecord.ACKS, ack.name(), ack.actor(), ack.encode());
    }

    public SealedObject writeIntent(MaintenanceRecord.Intent intent) {
        return sealSigned(
                ObjectKind.MAINTENANCE, MaintenanceRecord.INTENTS, intent.name(), intent.actor(), intent.encode());
    }

    public SealedObject writeAck(MaintenanceRecord.Ack ack) {
        return sealSigned(ObjectKind.MAINTENANCE, ack.namespace(), ack.name(), ack.actor(), ack.encode());
    }

    /** A checkpoint and its pages, in upload order (pages first, root last). */
    public record CheckpointSet(List<SealedObject> pages, SealedObject root, Checkpoint checkpoint) {
        public List<SealedObject> uploadOrder() {
            List<SealedObject> all = new ArrayList<>(pages);
            all.add(root);
            return all;
        }
    }

    /**
     * Seals the writer's own history as a changeset tree and the checkpoint root above it. {@code records} are
     * all its versions up to commit {@code lastSeq}, whose wire hash is {@code lastHash}; {@code previousHash}
     * is that of checkpoint {@code number - 1}, empty for the first one.
     */
    public CheckpointSet writeCheckpoint(
            Identifier repoId,
            int epoch,
            long number,
            Optional<byte[]> previousHash,
            long lastSeq,
            byte[] lastHash,
            List<ChangesetRecord> records,
            long displayTimestamp) {
        Identifier actor = key.actor();
        Changeset.Written changeset = Changeset.write(records, sealer);
        Checkpoint checkpoint = new Checkpoint(
                repoId,
                epoch,
                actor,
                actor,
                number,
                lastSeq,
                lastHash,
                previousHash,
                ownObjectsFrom(actor, records),
                changeset.root(),
                records.size(),
                displayTimestamp);
        SealedObject root = sealSigned(
                ObjectKind.CHECKPOINT, checkpoint.namespace(), checkpoint.name(), actor, checkpoint.encode());
        return new CheckpointSet(changeset.pages(), root, checkpoint);
    }

    private long ownObjectsFrom(Identifier actor, List<ChangesetRecord> records) {
        long from = 1;
        for (ChangesetRecord record : records) {
            boolean own = record.manifest().stream()
                    .flatMap(manifest -> manifest.entries().stream())
                    .allMatch(entry -> sealer.uploadedBy(actor, entry.object().name()));
            if (!own) {
                from = Math.max(from, record.version().dot().sequence() + 1);
            }
        }
        return from;
    }
}
