package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.format.Changeset;
import io.fginc.syncr.format.ChangesetRecord;
import io.fginc.syncr.format.Checkpoint;
import io.fginc.syncr.format.Commit;
import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.format.ManifestEntry;
import io.fginc.syncr.format.ObjectRef;
import io.fginc.syncr.format.SealedObject;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.format.SignedRecord;
import io.fginc.syncr.state.h2.CommitLog;
import io.fginc.syncr.storage.spi.ObjectKey;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Gives a test the history that syncr 0.4 leaves on a storage and in the state of the device that wrote it. */
final class Syncr04 {

    private Syncr04() {}

    /**
     * Rewrites the last commit of {@code ws} the way syncr 0.4 publishes: object names that do not say who
     * uploaded them, and no statement about whose data it uses. Call it before anyone reads the commit.
     */
    static void wrote(Workspace ws, long seq) {
        Commit commit = ws.reader().readCommit(ws.fetcher(), ws.actor(), seq).commit();
        List<ChangesetRecord> records = new ArrayList<>();
        Map<ObjectRef, ObjectRef> renamed = new HashMap<>();
        for (ChangesetRecord record : ws.reader().readChangeset(ws.fetcher(), commit)) {
            if (record.manifest().isEmpty()) {
                records.add(record);
                continue;
            }
            FileManifest manifest = record.manifest().get();
            List<ManifestEntry> entries = manifest.entries().stream()
                    .map(entry -> new ManifestEntry(
                            renamed.computeIfAbsent(entry.object(), ref -> untagged(ws, ref)),
                            entry.offset(),
                            entry.length()))
                    .toList();
            records.add(ChangesetRecord.of(
                    record.version(), new FileManifest(manifest.fileLength(), manifest.digest(), entries)));
        }
        Changeset.Written changeset = Changeset.write(records, ws.sealer());
        changeset.pages().forEach(page -> Forged.put(ws, page));
        SealedObject root = Forged.commit(
                ws,
                new Commit(
                        commit.repoId(),
                        commit.epoch(),
                        commit.actor(),
                        seq,
                        commit.previousHash(),
                        changeset.root(),
                        changeset.dependencies(),
                        commit.displayTimestamp(),
                        false));
        Forged.drop(ws, new ObjectKey(root.namespace(), root.name()));
        Forged.put(ws, root);
        ws.state().transaction(tx -> {
            CommitLog.Entry known = tx.commitLog().get(ws.actorId(), seq).orElseThrow();
            tx.commitLog()
                    .record(
                            ws.actorId(),
                            seq,
                            java.util.Optional.of(Sha256.hex(root.hash())),
                            known.state(),
                            known.detail());
            try (var forget = tx.connection().prepareStatement("DELETE FROM author_history WHERE actor_id=?")) {
                forget.setString(1, ws.actorId().value());
                forget.executeUpdate();
            }
            for (ChangesetRecord record : records) {
                if (record.manifest().isEmpty()) continue;
                try (var drop = tx.connection().prepareStatement("DELETE FROM version_object WHERE version_id=?")) {
                    drop.setString(1, record.version().id().value());
                    drop.executeUpdate();
                }
                tx.manifests()
                        .save(
                                record.version().id(),
                                Indexer.toRows(record.manifest().get()));
            }
            return null;
        });
    }

    private static ObjectRef untagged(Workspace ws, ObjectRef ref) {
        ObjectKey key = new ObjectKey(ref.namespace(), ref.name().encoded());
        byte[] payload = ws.sealer()
                .open(
                        ObjectKind.DATA,
                        key.namespace(),
                        key.name(),
                        ws.provider().getBytes(key, ws.config().size().b()));
        SealedObject again = ws.sealer().seal(ObjectKind.DATA, payload);
        Forged.put(ws, again);
        return again.ref();
    }

    /** A checkpoint of syncr 0.4, named after the last commit of its writer, covering {@code authors}. */
    static ObjectKey checkpoint(Workspace ws, long seq, Map<Identifier, Long> authors, List<ChangesetRecord> records) {
        Changeset.Written changeset = Changeset.write(records, ws.sealer());
        changeset.pages().forEach(page -> Forged.put(ws, page));
        ByteBuffer out = ByteBuffer.allocate(54 + authors.size() * 56 + ObjectRef.LENGTH + 16);
        out.put(ws.config().repoId().bytes()).putShort((short) 2).putInt(0).putInt(ws.epoch());
        out.put(ws.actor().bytes()).putLong(seq).putInt(authors.size());
        authors.forEach((author, last) -> out.put(author.bytes())
                .putLong(last)
                .put(ws.reader().commitHash(ws.fetcher(), author, last).orElseThrow()));
        out.put(changeset.root().name().bytes()).put(changeset.root().hash());
        out.putLong(records.size()).putLong(0);
        SealedObject root = ws.sealer()
                .sealAt(
                        ObjectKind.CHECKPOINT,
                        Checkpoint.namespace(ws.actor()),
                        Checkpoint.name(seq),
                        SignedRecord.sign(ws.state().actorKey(), ObjectKind.CHECKPOINT, out.array()));
        return Forged.put(ws, root);
    }
}
