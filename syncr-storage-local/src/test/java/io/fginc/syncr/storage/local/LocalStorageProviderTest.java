package io.fginc.syncr.storage.local;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What the filesystem backend adds beyond the shared contract. */
class LocalStorageProviderTest {

    @TempDir
    Path dir;

    private StorageProvider open() {
        return new LocalStorageProviderFactory()
                .open(Map.of("root", dir.resolve("repo").toString()), Credentials.none());
    }

    @Test
    void isDiscoveredThroughServiceLoader() {
        Providers providers = Providers.discover();
        assertTrue(
                providers.ids().contains(LocalStorageProviderFactory.ID),
                providers.ids().toString());
        assertEquals(
                LocalStorageProviderFactory.class,
                providers.factory("filesystem").orElseThrow().getClass());
    }

    @Test
    void configurationIsValidated() {
        var factory = new LocalStorageProviderFactory();
        StorageException missing =
                assertThrows(StorageException.class, () -> factory.open(Map.of(), Credentials.none()));
        assertEquals(FailureKind.INVALID_CONFIGURATION, missing.kind());
        StorageException badPage = assertThrows(
                StorageException.class,
                () -> factory.open(Map.of("root", dir.toString(), "pageSize", "zero"), Credentials.none()));
        assertEquals(FailureKind.INVALID_CONFIGURATION, badPage.kind());
    }

    @Test
    void objectsAreFilesUnderNamespaceDirectoriesAndTempFilesAreNeverListed() throws IOException {
        try (StorageProvider p = open()) {
            p.put(new ObjectKey("commits", "c1"), "hello".getBytes(StandardCharsets.UTF_8));
            Path stored = dir.resolve("repo").resolve("commits").resolve("c1");
            assertEquals("hello", Files.readString(stored));

            Files.writeString(stored.resolveSibling(LocalStorageProvider.TEMP_PREFIX + "c2-abc"), "partial");
            assertEquals(
                    java.util.List.of("c1"),
                    p.list("commits", Optional.empty()).names(),
                    "a partial upload is invisible");
            try (Stream<Path> leftovers = Files.list(stored.getParent())) {
                assertEquals(2, leftovers.count());
            }
        }
    }

    @Test
    void aFailedUploadLeavesNoObjectAndNoTempFile() throws IOException {
        try (StorageProvider p = open()) {
            ReplayableSource failing = () -> new InputStream() {
                private int n;

                @Override
                public int read() throws IOException {
                    if (++n > 10) {
                        throw new IOException("disk went away");
                    }
                    return 'x';
                }
            };
            StorageException e =
                    assertThrows(StorageException.class, () -> p.put(new ObjectKey("commits", "gone"), failing, 100));
            assertEquals(FailureKind.RETRYABLE_TRANSPORT, e.kind());
            assertTrue(p.list("commits", Optional.empty()).names().isEmpty());
            Path ns = dir.resolve("repo").resolve("commits");
            try (Stream<Path> files = Files.list(ns)) {
                assertEquals(0, files.count(), "temp file cleaned up");
            }
        }
    }

    @Test
    void retryFromAFileSourceReusesTheSameBytes() throws IOException {
        Path spool = dir.resolve("spool.bin");
        Files.write(spool, new byte[] {1, 2, 3, 4});
        try (StorageProvider p = open()) {
            ObjectKey key = new ObjectKey("objects", "o1");
            assertEquals(PutOutcome.CONFIRMED, p.put(key, ReplayableSource.of(spool), 4));
            assertEquals(PutOutcome.CONFIRMED, p.put(key, ReplayableSource.of(spool), 4));
            assertArrayEquals(new byte[] {1, 2, 3, 4}, p.getBytes(key, 16));
            Files.write(spool, new byte[] {9, 9, 9, 9});
            assertThrows(
                    StorageException.class,
                    () -> p.put(key, ReplayableSource.of(spool), 4),
                    "changed spool is refused");
            assertFalse(Files.exists(
                    dir.resolve("repo").resolve("objects").resolve(LocalStorageProvider.TEMP_PREFIX + "o1")));
        }
    }

    @Test
    void sourceGrowthAfterStatNeverWritesBeyondTheCallersLimit() throws IOException {
        try (StorageProvider provider = open()) {
            ObjectKey key = new ObjectKey("objects", "growing");
            int limit = 64 * 1024;
            provider.put(key, new byte[limit]);
            Path stored = dir.resolve("repo/objects/growing");
            java.util.concurrent.atomic.AtomicBoolean grew = new java.util.concurrent.atomic.AtomicBoolean();
            java.io.ByteArrayOutputStream received = new java.io.ByteArrayOutputStream();
            java.io.OutputStream destination = new java.io.OutputStream() {
                @Override
                public void write(int value) throws IOException {
                    write(new byte[] {(byte) value}, 0, 1);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    received.write(bytes, offset, length);
                    if (grew.compareAndSet(false, true)) {
                        Files.write(stored, new byte[limit], java.nio.file.StandardOpenOption.APPEND);
                    }
                }
            };
            StorageException failure =
                    assertThrows(StorageException.class, () -> provider.get(key, destination, limit));
            assertEquals(FailureKind.INTEGRITY_FAILURE, failure.kind());
            assertTrue(grew.get(), "the file must grow after stat and the first read");
            assertEquals(limit, received.size(), "extra bytes must never reach the destination");
            assertEquals(2L * limit, Files.size(stored));
        }
    }
}
