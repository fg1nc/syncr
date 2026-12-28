package io.fginc.syncr.format;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectKind;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Authenticated malicious payloads must remain bounded integrity failures, including during GC traversal. */
class AdversarialParsingTest {

    @Test
    void invalidAppliedAttributesAreRejectedBeforeTheyReachFilesystemIo() {
        Fx fx = new Fx(120);
        var original = fx.tombstone("safe");
        for (Map<String, String> values : List.of(Map.of("mtime", "not-a-number"), Map.of("executable", "maybe"))) {
            var version = new io.fginc.syncr.model.Version(
                    original.id(),
                    original.path(),
                    original.kind(),
                    original.dot(),
                    original.vector(),
                    original.parents(),
                    original.content(),
                    io.fginc.syncr.model.Attributes.of(values));
            byte[] bytes = RecordCodec.encode(version, Optional.empty(), List.of(), Optional.empty());
            assertThrows(FormatException.class, () -> RecordCodec.decode(ByteBuffer.wrap(bytes)));
        }
    }

    private record Payload(byte[] bytes, Consumer<byte[]> decode) {}

    private static List<Payload> payloads(Fx fx) {
        ObjectRef ref =
                fx.sealer.seal(ObjectKind.CHANGESET, new byte[] {1, 0, 0, 0, 0}).ref();
        return List.of(
                new Payload(
                        new Commit(fx.repoId, 1, fx.actor, 1, Optional.empty(), ref, List.of(ref), 0).encode(),
                        Commit::decode),
                new Payload(
                        new Checkpoint(
                                        fx.repoId,
                                        1,
                                        fx.actor,
                                        1,
                                        List.of(new Checkpoint.Frontier(fx.actor, 1, new byte[32])),
                                        ref,
                                        1,
                                        0)
                                .encode(),
                        Checkpoint::decode),
                new Payload(
                        new MembershipRecord(
                                        fx.repoId,
                                        2,
                                        fx.actor,
                                        new byte[32],
                                        List.of(fx.actor),
                                        List.of(new MembershipRecord.Retired(
                                                Identifier.random(fx.random), 2, 1, new byte[32])),
                                        0)
                                .encode(),
                        MembershipRecord::decode),
                new Payload(
                        new MaintenanceRecord.Intent(fx.repoId, 1, fx.actor, 1, 0, List.of(fx.actor)).encode(),
                        MaintenanceRecord.Intent::decode),
                new Payload(
                        new MaintenanceRecord.Ack(fx.repoId, 1, fx.actor, 1, 0, 1, 0).encode(),
                        MaintenanceRecord.Ack::decode),
                new Payload(
                        new RecreatedRecord.Pointer(
                                        fx.repoId,
                                        1,
                                        fx.actor,
                                        0,
                                        Identifier.random(fx.random),
                                        Fx.SIZE.b(),
                                        "local",
                                        Map.of("root", "/test"))
                                .encode(),
                        RecreatedRecord.Pointer::decode),
                new Payload(
                        new RecreatedRecord.Ack(fx.repoId, 1, fx.actor, 0, Identifier.random(fx.random)).encode(),
                        RecreatedRecord.Ack::decode),
                new Payload(
                        RecordCodec.encode(fx.tombstone("safe"), Optional.empty(), List.of(), Optional.empty()),
                        bytes -> RecordCodec.decode(ByteBuffer.wrap(bytes))));
    }

    @Test
    void everyTruncationOfEachRecordKindIsAnIntegrityFailure() {
        for (Payload payload : payloads(new Fx(101))) {
            assertDoesNotThrow(() -> payload.decode().accept(payload.bytes()));
            for (int length = 0; length < payload.bytes().length; length++) {
                byte[] truncated = Arrays.copyOf(payload.bytes(), length);
                assertThrows(FormatException.class, () -> payload.decode().accept(truncated), "prefix " + length);
            }
        }
    }

    @Test
    void deterministicMutationCorpusNeverEscapesTheParserFailureBoundary() {
        Random random = new Random(102);
        for (Payload payload : payloads(new Fx(103))) {
            for (int i = 0; i < 500; i++) {
                byte[] mutated = payload.bytes().clone();
                for (int j = 0; j < 1 + random.nextInt(4); j++) {
                    mutated[random.nextInt(mutated.length)] ^= (byte) (1 + random.nextInt(255));
                }
                assertDoesNotThrow(() -> {
                    try {
                        payload.decode().accept(mutated);
                    } catch (FormatException expected) {
                        // Mutations may still be valid records; malformed ones must be quarantinable.
                    }
                });
            }
        }
    }

    private static SealedObject interior(Fx fx, ObjectRef child, int copies) {
        ByteBuffer payload = ByteBuffer.allocate(5 + copies * ObjectRef.LENGTH);
        payload.put((byte) 2).putInt(copies);
        for (int i = 0; i < copies; i++) {
            child.write(payload);
        }
        SealedObject page = fx.sealer.seal(ObjectKind.CHANGESET, payload.array());
        fx.store(page);
        return page;
    }

    @Test
    void repeatedSubtreesCannotAmplifyThreeObjectsIntoMillionsOfReads() {
        Fx fx = new Fx(104);
        SealedObject leaf = fx.sealer.seal(ObjectKind.CHANGESET, new byte[] {1, 0, 0, 0, 0});
        fx.store(leaf);
        SealedObject middle = interior(fx, leaf.ref(), 1000);
        SealedObject root = interior(fx, middle.ref(), 1000);
        AtomicInteger gets = new AtomicInteger();
        ObjectFetcher counted = (namespace, name) -> {
            gets.incrementAndGet();
            return fx.fetcher.fetch(namespace, name);
        };
        assertThrows(FormatException.class, () -> Changeset.read(root.ref(), counted, fx.sealer));
        assertEquals(3, gets.get(), "each stored object is fetched once before the duplicate is refused");
        gets.set(0);
        assertThrows(FormatException.class, () -> Changeset.references(root.ref(), counted, fx.sealer));
        assertEquals(3, gets.get(), "GC must have the same bounded traversal");
    }

    @Test
    void bothChangesetTraversalsRefuseIncompleteHeadersAndTrailingData() {
        Fx fx = new Fx(105);
        for (byte[] bytes : List.of(
                new byte[0], new byte[] {1}, new byte[] {1, 0, 0, 0}, new byte[] {1, 0, 0, 0, 0, 99}, new byte[] {
                    2, 0, 0, 0, 0
                })) {
            SealedObject page = fx.sealer.seal(ObjectKind.CHANGESET, bytes);
            fx.store(page);
            assertThrows(FormatException.class, () -> Changeset.read(page.ref(), fx.fetcher, fx.sealer));
            assertThrows(FormatException.class, () -> Changeset.references(page.ref(), fx.fetcher, fx.sealer));
        }
        SealedObject leaf = fx.sealer.seal(ObjectKind.CHANGESET, new byte[] {1, 0, 0, 0, 0});
        fx.store(leaf);
        ByteBuffer trailing =
                ByteBuffer.allocate(6 + ObjectRef.LENGTH).put((byte) 2).putInt(1);
        leaf.ref().write(trailing);
        trailing.put((byte) 99);
        SealedObject root = fx.sealer.seal(ObjectKind.CHANGESET, trailing.array());
        fx.store(root);
        assertThrows(FormatException.class, () -> Changeset.read(root.ref(), fx.fetcher, fx.sealer));
        assertThrows(FormatException.class, () -> Changeset.references(root.ref(), fx.fetcher, fx.sealer));
    }

    private static RecordCodec.Encoded continuation(Fx fx, ObjectRef page, int declared) {
        return new RecordCodec.Encoded(
                fx.fileVersion("file", new byte[declared]),
                declared,
                new byte[32],
                declared,
                List.of(),
                Optional.of(page));
    }

    private static byte[] manifest(Fx fx, int entries, int flag, int trailing) {
        ByteBuffer payload = ByteBuffer.allocate(5 + entries * ManifestEntry.LENGTH + trailing);
        payload.putInt(entries);
        ObjectRef data = new ObjectRef(Identifier.random(fx.random), new byte[32]);
        for (int i = 0; i < entries; i++) {
            new ManifestEntry(data, 0, 1).write(payload);
        }
        payload.put((byte) flag);
        return payload.array();
    }

    @Test
    void manifestCountsFlagsAndTrailingBytesAreCheckedBeforeFurtherReads() {
        Fx fx = new Fx(106);
        for (byte[] bytes : List.of(
                new byte[0],
                manifest(fx, 0, 0, 0),
                manifest(fx, 2, 0, 0),
                manifest(fx, 1, 2, 0),
                manifest(fx, 1, 0, 1))) {
            SealedObject page = fx.sealer.seal(ObjectKind.MANIFEST, bytes);
            fx.store(page);
            RecordCodec.Encoded record = continuation(fx, page.ref(), 1);
            assertThrows(FormatException.class, () -> ManifestPages.read(record, fx.fetcher, fx.sealer));
            assertThrows(
                    FormatException.class,
                    () -> ManifestPages.references(record, fx.fetcher, fx.sealer, new LinkedHashSet<>()));
        }
        SealedObject valid = fx.sealer.seal(ObjectKind.MANIFEST, manifest(fx, 1, 0, 0));
        fx.store(valid);
        assertEquals(
                1,
                ManifestPages.read(continuation(fx, valid.ref(), 1), fx.fetcher, fx.sealer)
                        .size());
        AtomicInteger gets = new AtomicInteger();
        ObjectFetcher never = (ns, name) -> {
            gets.incrementAndGet();
            return fx.fetcher.fetch(ns, name);
        };
        assertThrows(
                FormatException.class, () -> ManifestPages.read(continuation(fx, valid.ref(), 0), never, fx.sealer));
        assertEquals(0, gets.get(), "an exhausted declared count must not fetch a continuation");
    }

    private static byte[] rawTombstone(Fx fx, byte[] path, List<String> keys) {
        ByteBuffer bytes = ByteBuffer.allocate(4096);
        bytes.put(Identifier.random(fx.random).bytes())
                .putShort((short) path.length)
                .put(path)
                .put((byte) 3)
                .put(fx.actor.bytes())
                .putLong(1)
                .putShort((short) 1)
                .put(fx.actor.bytes())
                .putLong(1)
                .put((byte) 0)
                .put((byte) keys.size());
        for (String key : keys) {
            byte[] encoded = key.getBytes(StandardCharsets.UTF_8);
            bytes.put((byte) encoded.length).put(encoded).putShort((short) 1).put((byte) 'v');
        }
        return Arrays.copyOf(bytes.array(), bytes.position());
    }

    @Test
    void versionRecordsRejectInvalidUtf8DuplicateAttributesAndOversizedKeys() {
        Fx fx = new Fx(107);
        for (byte[] payload : List.of(
                rawTombstone(fx, new byte[] {(byte) 0xff}, List.of()),
                rawTombstone(fx, new byte[] {'x'}, List.of("mtime", "mtime")),
                rawTombstone(fx, new byte[] {'x'}, List.of("x".repeat(65))))) {
            assertThrows(FormatException.class, () -> RecordCodec.decode(ByteBuffer.wrap(payload)));
        }
        byte[] valid = rawTombstone(fx, new byte[] {'x'}, List.of("x".repeat(64)));
        assertDoesNotThrow(() -> RecordCodec.decode(ByteBuffer.wrap(valid)));
        byte[] badDot = valid.clone();
        ByteBuffer.wrap(badDot).putLong(36, 0); // versionId + path length + path + kind + actor
        assertThrows(FormatException.class, () -> RecordCodec.decode(ByteBuffer.wrap(badDot)));
    }

    @Test
    void checkpointsRefuseDuplicateActorsAndImpossibleMetadata() {
        Fx fx = new Fx(108);
        ObjectRef ref =
                fx.sealer.seal(ObjectKind.CHANGESET, new byte[] {1, 0, 0, 0, 0}).ref();
        Checkpoint.Frontier frontier = new Checkpoint.Frontier(fx.actor, 1, new byte[32]);
        Checkpoint valid = new Checkpoint(fx.repoId, 1, fx.actor, 1, List.of(frontier), ref, 1, 0);
        byte[] negativeEpoch = valid.encode();
        ByteBuffer.wrap(negativeEpoch).putInt(22, -1);
        assertThrows(FormatException.class, () -> Checkpoint.decode(negativeEpoch));
        byte[] negativeVersions = valid.encode();
        ByteBuffer.wrap(negativeVersions).putLong(negativeVersions.length - 16, -1);
        assertThrows(FormatException.class, () -> Checkpoint.decode(negativeVersions));
        assertThrows(
                FormatException.class,
                () -> new Checkpoint(fx.repoId, 1, fx.actor, 1, List.of(frontier, frontier), ref, 1, 0));
        Checkpoint.Frontier second = new Checkpoint.Frontier(Identifier.random(fx.random), 1, new byte[32]);
        byte[] duplicate = new Checkpoint(fx.repoId, 1, fx.actor, 1, List.of(frontier, second), ref, 1, 0).encode();
        // The first frontier begins at byte 54; each entry is 56 bytes.
        System.arraycopy(duplicate, 54, duplicate, 110, Identifier.LENGTH);
        assertThrows(FormatException.class, () -> Checkpoint.decode(duplicate));
    }
}
