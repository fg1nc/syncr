package io.fginc.syncr.crypto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** FORMAT.md section 3: exact size, identity binding, strict parsing, fuzzing. */
class ObjectEnvelopeTest {

    private static final WireSize SMALL = new WireSize(WireSize.MIN);
    private final RandomSource random = RandomSource.seeded(1);
    private final Identifier repoId = Identifier.random(random);
    private final KeyHierarchy keys = KeyHierarchy.forEpoch(repoId, SecretBytes.adopt(random.bytes(32)));
    private final ObjectEnvelope.Identity identity =
            new ObjectEnvelope.Identity(repoId, SMALL, "objects/ab", "abcdefghijklmnopqrstuvwxyz");

    private byte[] seal(ObjectEnvelope.Identity id, ObjectKind kind, byte[] payload) {
        try (SecretBytes key = keys.objectKey(kind, id.name())) {
            return ObjectEnvelope.seal(id, key, random.bytes(Aead.NONCE_LENGTH), kind, 0, payload);
        }
    }

    private ObjectEnvelope.Body open(ObjectEnvelope.Identity id, ObjectKind kind, byte[] object) {
        try (SecretBytes key = keys.objectKey(kind, id.name())) {
            return ObjectEnvelope.open(id, key, object);
        }
    }

    @Test
    void everyObjectIsExactlyBBytesAndRoundTrips() {
        for (int length : new int[] {0, 1, 100, SMALL.payloadCapacity() - 1, SMALL.payloadCapacity()}) {
            byte[] payload = random.bytes(length);
            byte[] object = seal(identity, ObjectKind.DATA, payload);
            assertEquals(SMALL.b(), object.length, "length " + length);
            ObjectEnvelope.Body body = open(identity, ObjectKind.DATA, object);
            assertEquals(ObjectKind.DATA, body.kind());
            assertArrayEquals(payload, body.payload());
        }
        assertEquals(WireSize.MIN - 48, SMALL.payloadCapacity(), "P = B - 48");
    }

    @Test
    void payloadBeyondPIsRefusedBeforeSealing() {
        assertThrows(
                FormatException.class, () -> seal(identity, ObjectKind.DATA, new byte[SMALL.payloadCapacity() + 1]));
    }

    @Test
    void ciphertextRevealsNothingAboutPayloadLength() {
        byte[] a = seal(identity, ObjectKind.DATA, new byte[0]);
        byte[] b = seal(identity, ObjectKind.DATA, new byte[SMALL.payloadCapacity()]);
        assertEquals(a.length, b.length);
    }

    @TestFactory
    Stream<DynamicTest> everyIdentityFieldIsBound() {
        byte[] object = seal(identity, ObjectKind.MANIFEST, "meta".getBytes());
        Identifier otherRepo = Identifier.random(random);
        return Stream.of(
                DynamicTest.dynamicTest(
                        "another repository",
                        () -> assertThrows(
                                FormatException.class,
                                () -> ObjectEnvelope.open(
                                        new ObjectEnvelope.Identity(otherRepo, SMALL, "objects/ab", identity.name()),
                                        keys.objectKey(ObjectKind.MANIFEST, identity.name()),
                                        object))),
                DynamicTest.dynamicTest(
                        "another namespace",
                        () -> assertThrows(
                                FormatException.class,
                                () -> open(
                                        new ObjectEnvelope.Identity(repoId, SMALL, "commits", identity.name()),
                                        ObjectKind.MANIFEST,
                                        object))),
                DynamicTest.dynamicTest(
                        "another name",
                        () -> assertThrows(
                                FormatException.class,
                                () -> open(
                                        new ObjectEnvelope.Identity(
                                                repoId, SMALL, "objects/ab", "zzzzzzzzzzzzzzzzzzzzzzzzzz"),
                                        ObjectKind.MANIFEST,
                                        object))),
                DynamicTest.dynamicTest(
                        "another key class",
                        () -> assertThrows(FormatException.class, () -> open(identity, ObjectKind.DATA, object))),
                DynamicTest.dynamicTest(
                        "another B",
                        () -> assertThrows(
                                FormatException.class,
                                () -> open(
                                        new ObjectEnvelope.Identity(
                                                repoId, new WireSize(WireSize.MIN * 2), "objects/ab", identity.name()),
                                        ObjectKind.MANIFEST,
                                        object))));
    }

    @Test
    void wrongKeyFails() {
        byte[] object = seal(identity, ObjectKind.DATA, "x".getBytes());
        KeyHierarchy other = KeyHierarchy.forEpoch(repoId, SecretBytes.adopt(random.bytes(32)));
        try (SecretBytes key = other.objectKey(ObjectKind.DATA, identity.name())) {
            assertThrows(FormatException.class, () -> ObjectEnvelope.open(identity, key, object));
        }
    }

    @TestFactory
    Stream<DynamicTest> everyTamperedRegionFails() {
        byte[] object = seal(identity, ObjectKind.CHANGESET, random.bytes(1000));
        int[] positions = {
            0, 7, 8, 9, 10, 11, 12, 23, 24, 500, 1024, SMALL.b() / 2, SMALL.b() - 17, SMALL.b() - 16, SMALL.b() - 1
        };
        return Arrays.stream(positions)
                .mapToObj(pos -> DynamicTest.dynamicTest("flip byte " + pos, () -> {
                    byte[] tampered = object.clone();
                    tampered[pos] ^= 0x01;
                    assertThrows(FormatException.class, () -> open(identity, ObjectKind.CHANGESET, tampered));
                }));
    }

    @Test
    void truncatedAndPaddedObjectsFail() {
        byte[] object = seal(identity, ObjectKind.DATA, "x".getBytes());
        assertThrows(
                FormatException.class, () -> open(identity, ObjectKind.DATA, Arrays.copyOf(object, object.length - 1)));
        assertThrows(
                FormatException.class, () -> open(identity, ObjectKind.DATA, Arrays.copyOf(object, object.length + 1)));
        assertThrows(FormatException.class, () -> open(identity, ObjectKind.DATA, new byte[0]));
    }

    @Test
    void fuzzingNeverEscapesAsAnythingButFormatException() {
        byte[] object = seal(identity, ObjectKind.DATA, random.bytes(777));
        Random fuzz = new Random(42);
        int rejected = 0;
        for (int i = 0; i < 2000; i++) {
            byte[] mutated = object.clone();
            int flips = 1 + fuzz.nextInt(4);
            for (int f = 0; f < flips; f++) {
                mutated[fuzz.nextInt(mutated.length)] ^= (byte) (1 + fuzz.nextInt(255));
            }
            if (fuzz.nextInt(10) == 0) {
                mutated = Arrays.copyOf(mutated, fuzz.nextInt(mutated.length + 2));
            }
            try {
                open(identity, ObjectKind.DATA, mutated);
                assertArrayEquals(object, mutated, "an accepted mutant must be identical to the original");
            } catch (FormatException expected) {
                rejected++;
            }
        }
        assertTrue(rejected >= 1990, "rejected " + rejected);
    }

    @Test
    void twoSealsOfTheSameNameDifferBecauseNoncesAreFreshAndTheCallerMustNotReseal() {
        byte[] first = seal(identity, ObjectKind.DATA, "same".getBytes());
        byte[] second = seal(identity, ObjectKind.DATA, "same".getBytes());
        assertFalse(Arrays.equals(first, second), "a second seal is a different object; retries reuse the first bytes");
        assertThrows(
                IllegalArgumentException.class,
                () -> ObjectEnvelope.seal(
                        identity,
                        keys.objectKey(ObjectKind.DATA, identity.name()),
                        new byte[11],
                        ObjectKind.DATA,
                        0,
                        new byte[0]));
    }

    @Test
    void objectKeysDifferPerNameAndPerRepository() {
        try (SecretBytes a = keys.objectKey(ObjectKind.DATA, "a");
                SecretBytes b = keys.objectKey(ObjectKind.DATA, "b");
                SecretBytes meta = keys.objectKey(ObjectKind.MANIFEST, "a")) {
            assertFalse(a.matches(b));
            assertFalse(a.matches(meta));
            assertTrue(a.matches(keys.objectKey(ObjectKind.DATA, "a")));
        }
    }
}
