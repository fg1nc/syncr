package io.fginc.syncr.format;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.ActorKey;
import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.crypto.UnsupportedFormatException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Every member can seal any object, so what stops one from writing in another's
 * name is the signature alone. Each kind is checked through the reader the engine uses.
 */
class SignedRecordTest {

    /** One record of each kind: how it is encoded for an actor, where it goes, and how it is read. */
    private record Kind(
            ObjectKind kind, String namespace, String name, Function<Identifier, byte[]> encode, Runnable read) {}

    private static List<Kind> kinds(Fx fx) {
        ObjectRef ref =
                fx.sealer.seal(ObjectKind.CHANGESET, new byte[] {1, 0, 0, 0, 0}).ref();
        RepositoryReader reader = new RepositoryReader(fx.sealer);
        String actor = fx.actor.encoded();
        String one = ObjectSealer.commitName(1);
        return List.of(
                new Kind(
                        ObjectKind.COMMIT,
                        ObjectSealer.commitNamespace(fx.actor, 1),
                        one,
                        a -> new Commit(fx.repoId, 1, a, 1, Optional.empty(), ref, List.of(), 0).encode(),
                        () -> reader.readCommit(fx.fetcher, fx.actor, 1)),
                new Kind(
                        ObjectKind.CHECKPOINT,
                        Checkpoint.namespace(fx.actor),
                        one,
                        a -> new Checkpoint(fx.repoId, 1, a, a, 1, 1, new byte[32], Optional.empty(), 1, ref, 0, 0)
                                .encode(),
                        () -> reader.readCheckpoint(fx.fetcher, fx.actor, 1)),
                new Kind(
                        ObjectKind.MEMBERSHIP,
                        MembershipRecord.NAMESPACE,
                        MembershipRecord.name(2),
                        a -> new MembershipRecord(fx.repoId, 2, a, new byte[32], List.of(), List.of(), 0).encode(),
                        () -> reader.readMembership(fx.fetcher, 2)),
                new Kind(
                        ObjectKind.MAINTENANCE,
                        MaintenanceRecord.INTENTS,
                        MaintenanceRecord.name(1),
                        a -> new MaintenanceRecord.Intent(fx.repoId, 1, a, 1, 0, List.of()).encode(),
                        () -> reader.readIntent(fx.fetcher, 1)),
                new Kind(
                        ObjectKind.MAINTENANCE,
                        MaintenanceRecord.acksNamespace(1),
                        actor,
                        a -> new MaintenanceRecord.Ack(fx.repoId, 1, a, 1, 0, 0, 0).encode(),
                        () -> reader.readAck(fx.fetcher, 1, fx.actor)),
                new Kind(
                        ObjectKind.RECREATED,
                        RecreatedRecord.NAMESPACE,
                        RecreatedRecord.NAME,
                        a -> new RecreatedRecord.Pointer(
                                        fx.repoId, 1, a, 0, fx.repoId, Fx.SIZE.b(), "filesystem", Map.of())
                                .encode(),
                        () -> reader.readRecreated(fx.fetcher)),
                new Kind(
                        ObjectKind.RECREATED,
                        RecreatedRecord.ACKS,
                        actor,
                        a -> new RecreatedRecord.Ack(fx.repoId, 1, a, 0, fx.repoId).encode(),
                        () -> reader.readRecreatedAck(fx.fetcher, fx.actor)));
    }

    private static void store(Fx fx, Kind k, byte[] payload) {
        fx.store(fx.sealer.sealAt(k.kind(), k.namespace(), k.name(), payload));
    }

    @Test
    void aRecordSignedByItsActorIsRead() {
        Fx fx = new Fx(301);
        for (Kind k : kinds(fx)) {
            store(fx, k, SignedRecord.sign(fx.key, k.kind(), k.encode().apply(fx.actor)));
            k.read().run();
        }
    }

    @Test
    void aMemberCannotWriteInAnothersName() {
        Fx fx = new Fx(302);
        ActorKey intruder = ActorKey.generate(fx.random);
        for (Kind k : kinds(fx)) {
            store(fx, k, SignedRecord.sign(intruder, k.kind(), k.encode().apply(fx.actor)));
            FormatException e = assertThrows(FormatException.class, k.read()::run, k.toString());
            assertTrue(e.getMessage().contains("was signed by " + intruder.actor()), e.getMessage());
        }
    }

    @Test
    void anotherKeyBesideTheActorsSignatureIsRefused() {
        Fx fx = new Fx(303);
        ActorKey intruder = ActorKey.generate(fx.random);
        for (Kind k : kinds(fx)) {
            byte[] signed = SignedRecord.sign(intruder, k.kind(), k.encode().apply(fx.actor));
            System.arraycopy(
                    fx.key.publicKey(), 0, signed, signed.length - SignedRecord.OVERHEAD, ActorKey.PUBLIC_LENGTH);
            store(fx, k, signed);
            FormatException e = assertThrows(FormatException.class, k.read()::run, k.toString());
            assertTrue(e.getMessage().contains("does not verify"), e.getMessage());
        }
    }

    @Test
    void anUnsignedOrShortRecordIsRefused() {
        Fx fx = new Fx(304);
        for (Kind k : kinds(fx)) {
            store(fx, k, k.encode().apply(fx.actor));
            assertThrows(FormatException.class, k.read()::run, k.toString());
            store(fx, k, new byte[SignedRecord.OVERHEAD - 1]);
            assertThrows(FormatException.class, k.read()::run, k.toString());
        }
    }

    @Test
    void everyChangedByteOfASignedCommitIsRefused() {
        Fx fx = new Fx(305);
        Kind commit = kinds(fx).getFirst();
        byte[] signed = SignedRecord.sign(fx.key, commit.kind(), commit.encode().apply(fx.actor));
        for (int i = 0; i < signed.length; i++) {
            byte[] changed = signed.clone();
            changed[i] ^= 1;
            assertThrows(FormatException.class, () -> RepositoryReader.commit(changed), "byte " + i);
        }
        assertThrows(FormatException.class, () -> RepositoryReader.commit(Arrays.copyOf(signed, signed.length + 1)));
    }

    @Test
    void aSignatureForOneKindIsWorthNothingForAnother() {
        Fx fx = new Fx(306);
        byte[] signed = SignedRecord.sign(fx.key, ObjectKind.CHECKPOINT, new byte[] {1, 2, 3});
        assertEquals(fx.actor, SignedRecord.open(ObjectKind.CHECKPOINT, signed).signer());
        assertThrows(FormatException.class, () -> SignedRecord.open(ObjectKind.COMMIT, signed));
    }

    @Test
    void theWriterRefusesToSignForAnotherActor() {
        Fx fx = new Fx(307);
        RepositoryWriter writer = new RepositoryWriter(fx.sealer, ActorKey.generate(fx.random));
        assertThrows(
                IllegalArgumentException.class,
                () -> writer.write(fx.repoId, 1, fx.actor, 1, Optional.empty(), List.of(), 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> writer.writeAck(new MaintenanceRecord.Ack(fx.repoId, 1, fx.actor, 1, 0, 0, 0)));
    }

    @Test
    void theLargestIntentStillFitsItsObjectOnceSigned() {
        Fx fx = new Fx(308);
        int capacity = MaintenanceRecord.capacity(Fx.SIZE.payloadCapacity());
        List<Identifier> candidates = java.util.Collections.nCopies(capacity, fx.repoId);
        SealedObject sealed = new RepositoryWriter(fx.sealer, fx.key)
                .writeIntent(new MaintenanceRecord.Intent(fx.repoId, 1, fx.actor, 1, 0, candidates));
        fx.store(sealed);
        assertEquals(
                capacity,
                new RepositoryReader(fx.sealer)
                        .readIntent(fx.fetcher, 1)
                        .candidates()
                        .size());
    }

    @Test
    void aLaterFormatIsToldApartFromDamageAndFromAnEarlierOne() {
        Fx fx = new Fx(309);
        for (Kind k : kinds(fx)) {
            byte[] flagged = k.encode().apply(fx.actor);
            ByteBuffer.wrap(flagged).putInt(18, 4);
            store(fx, k, SignedRecord.sign(fx.key, k.kind(), flagged));
            assertTrue(
                    assertThrows(UnsupportedFormatException.class, k.read()::run)
                            .newer(),
                    k.toString());

            byte[] wire = fx.store.get(k.namespace() + "/" + k.name());
            ByteBuffer.wrap(wire).putShort(8, (short) 3);
            assertTrue(
                    assertThrows(UnsupportedFormatException.class, k.read()::run)
                            .newer(),
                    k.toString());
            ByteBuffer.wrap(wire).putShort(8, (short) 1);
            assertFalse(
                    assertThrows(UnsupportedFormatException.class, k.read()::run)
                            .newer(),
                    k.toString());
        }
    }
}
