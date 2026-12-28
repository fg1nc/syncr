package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.format.SealedObject;
import io.fginc.syncr.format.Sha256;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A spool is written one object at a time and is complete only once its index exists. */
class SpoolTest {

    @TempDir
    Path dir;

    private static SealedObject object(ObjectKind kind, String name, int fill) {
        byte[] bytes = new byte[64];
        java.util.Arrays.fill(bytes, (byte) fill);
        return new SealedObject(kind, "objects", name, bytes, Sha256.of(bytes));
    }

    @Test
    void objectsStreamedOneByOneReadBackInOrderOnceCompleted() throws IOException {
        Spool spool = new Spool(dir, 7);
        SealedObject a = object(ObjectKind.DATA, "aaaaaaaaaaaaaaaaaaaaaaaaaa", 1);
        SealedObject b = object(ObjectKind.CHANGESET, "bbbbbbbbbbbbbbbbbbbbbbbbbb", 2);
        SealedObject root = object(ObjectKind.COMMIT, "00000000000000000007", 3);
        try (Spool.Writer writer = spool.open()) {
            writer.add(a);
            assertTrue(Files.isRegularFile(spool.directory().resolve("000000.obj")), "written as it arrives");
            writer.add(b);
            assertEquals(Optional.empty(), spool.read(), "no index yet, so not a complete spool");
            writer.add(root);
            writer.complete();
        }
        List<Spool.Item> items = spool.read().orElseThrow();
        assertEquals(
                List.of("aaaaaaaaaaaaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbbbbbbbbbbbb", "00000000000000000007"),
                items.stream().map(Spool.Item::name).toList());
        assertEquals(ObjectKind.COMMIT, items.getLast().kind());
        assertArrayEquals(root.bytes(), Files.readAllBytes(items.getLast().file()));
    }

    @Test
    void aWriterClosedWithoutCompletingLeavesAnIncompleteSpoolThatDiscardClears() throws IOException {
        Spool spool = new Spool(dir, 8);
        try (Spool.Writer writer = spool.open()) {
            writer.add(object(ObjectKind.DATA, "cccccccccccccccccccccccccc", 4));
        }
        assertEquals(Optional.empty(), spool.read());
        assertTrue(Files.exists(spool.directory()));
        spool.discard();
        assertTrue(Files.notExists(spool.directory()));
    }
}
