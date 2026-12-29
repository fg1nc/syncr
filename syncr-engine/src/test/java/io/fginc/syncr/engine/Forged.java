package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.format.Checkpoint;
import io.fginc.syncr.format.Commit;
import io.fginc.syncr.format.RepositoryWriter;
import io.fginc.syncr.format.SealedObject;
import io.fginc.syncr.format.SignedRecord;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.testkit.MemoryStores;

/** What a member of the folder can write on the storage with the keys it holds, honest or not. */
final class Forged {

    private Forged() {}

    /** The commit as given, signed by the device of {@code ws} whatever actor it names. */
    static SealedObject commit(Workspace ws, Commit commit) {
        return ws.sealer()
                .sealAt(
                        ObjectKind.COMMIT,
                        commit.namespace(),
                        commit.name(),
                        SignedRecord.sign(ws.state().actorKey(), ObjectKind.COMMIT, commit.encode()));
    }

    /** The checkpoint as given, signed by the device of {@code ws} whatever writer it names. */
    static SealedObject checkpoint(Workspace ws, Checkpoint checkpoint) {
        return ws.sealer()
                .sealAt(
                        ObjectKind.CHECKPOINT,
                        checkpoint.namespace(),
                        checkpoint.name(),
                        SignedRecord.sign(ws.state().actorKey(), ObjectKind.CHECKPOINT, checkpoint.encode()));
    }

    /** Removes an object from the storage, as anyone with access to it can. */
    static void drop(Workspace ws, ObjectKey key) {
        if (ws.config().providerId().equals("memory")) {
            MemoryStores.drop(ws.config().providerConfig().get("store"), key);
        } else {
            ws.provider().delete(key);
        }
    }

    static ObjectKey put(Workspace ws, SealedObject object) {
        ObjectKey key = new ObjectKey(object.namespace(), object.name());
        ws.provider().put(key, object.bytes());
        return key;
    }

    static void put(Workspace ws, RepositoryWriter.CheckpointSet set) {
        set.uploadOrder().forEach(object -> put(ws, object));
    }

    static void put(Workspace ws, RepositoryWriter.PublishSet set) {
        set.uploadOrder().forEach(object -> put(ws, object));
    }
}
