package io.fginc.syncr.storage.local;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The two ways an upload gets its final name, and what a crash in the middle of either leaves behind. */
class LocalPublicationTest {

    private static final ObjectKey KEY = new ObjectKey("objects", "o1");
    private static final byte[] OURS = {1, 1, 1};
    private static final byte[] OTHERS = {2, 2, 2};

    @TempDir
    Path root;

    private Path target;
    private Path claim;

    @BeforeEach
    void namespace() throws IOException {
        target = root.resolve("objects").resolve("o1");
        claim = target.resolveSibling(".claim-o1");
        Files.createDirectories(target.getParent());
    }

    private LocalStorageProvider linking() {
        return new LocalStorageProvider(root, 10);
    }

    private LocalStorageProvider claiming() {
        return new LocalStorageProvider(root, 10, LocalClaimConformanceTest.NONE);
    }

    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private List<String> files() throws IOException {
        try (Stream<Path> files = Files.list(target.getParent())) {
            return files.map(f -> f.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void eitherWayLeavesOnlyTheObject() throws IOException {
        assertEquals(PutOutcome.CONFIRMED, linking().put(KEY, OURS));
        assertEquals(PutOutcome.CONFIRMED, claiming().put(new ObjectKey("objects", "o2"), OTHERS));
        assertEquals(List.of("o1", "o2"), files());
        assertArrayEquals(OURS, linking().getBytes(KEY, 10));
        assertArrayEquals(OTHERS, linking().getBytes(new ObjectKey("objects", "o2"), 10));
    }

    @Test
    void aTemporaryFileLinkedToItsObjectIsHiddenAndCanBeDeleted() throws IOException {
        linking().put(KEY, OURS);
        Path left = target.resolveSibling(LocalStorageProvider.TEMP_PREFIX + "o1-crashed");
        try {
            Files.createLink(left, target);
        } catch (IOException | UnsupportedOperationException e) {
            org.junit.jupiter.api.Assumptions.abort("the temporary directory has no hard links");
        }
        assertEquals(List.of("o1"), linking().list("objects", Optional.empty()).names());
        assertEquals(PutOutcome.CONFIRMED, linking().put(KEY, OURS));
        Files.delete(left);
        assertArrayEquals(OURS, linking().getBytes(KEY, 10));
    }

    @Test
    void aFailedLinkOnAVolumeWithHardLinksIsReportedAndStoresNothing() throws IOException {
        AtomicBoolean failed = new AtomicBoolean();
        LocalStorageProvider provider = new LocalStorageProvider(root, 10, (link, existing) -> {
            if (failed.compareAndSet(false, true)) {
                throw new FileSystemException(link.toString(), null, "Input/output error");
            }
            Files.copy(existing, link);
        });
        StorageException e = assertThrows(StorageException.class, () -> provider.put(KEY, OURS));
        assertEquals(FailureKind.RETRYABLE_TRANSPORT, e.kind());
        assertEquals(List.of(), files());
        assertEquals(PutOutcome.CONFIRMED, provider.put(KEY, OURS));
    }

    @Test
    void aRetryGetsPastTheClaimOfItsCrashedAttempt() throws Exception {
        Files.writeString(claim, digest(OURS));
        assertEquals(PutOutcome.CONFIRMED, claiming().put(KEY, OURS));
        assertEquals(List.of("o1"), files());
    }

    @Test
    void aNameClaimedForOtherBytesIsRefusedAndTheClaimantCanStillPublish() throws Exception {
        Files.writeString(claim, digest(OTHERS));
        StorageException e =
                assertThrows(StorageException.class, () -> claiming().put(KEY, OURS));
        assertEquals(FailureKind.INTEGRITY_FAILURE, e.kind());
        assertTrue(e.getMessage().contains(claim.toString()), e.getMessage());
        assertEquals(List.of(".claim-o1"), files());
        assertTrue(claiming().list("objects", Optional.empty()).names().isEmpty(), "a claim is not an object");
        assertEquals(PutOutcome.CONFIRMED, claiming().put(KEY, OTHERS));
        assertArrayEquals(OTHERS, claiming().getBytes(KEY, 10));
    }

    @Test
    void aRecentUnfinishedClaimIsNotBypassed() throws IOException {
        Files.createFile(claim);
        StorageException e =
                assertThrows(StorageException.class, () -> claiming().put(KEY, OURS));
        assertEquals(FailureKind.RETRYABLE_TRANSPORT, e.kind());
        assertTrue(e.getMessage().contains(claim.toString()), e.getMessage());
        assertFalse(Files.exists(target));
    }

    @Test
    void anAbandonedUnfinishedClaimIsReplaced() throws IOException {
        Files.createFile(claim);
        Files.setLastModifiedTime(
                claim,
                FileTime.fromMillis(System.currentTimeMillis()
                        - NameClaim.ABANDONED_AFTER.plus(Duration.ofMinutes(1)).toMillis()));
        assertEquals(PutOutcome.CONFIRMED, claiming().put(KEY, OURS));
        assertEquals(List.of("o1"), files());
    }

    /** A share can offer hard links to one client and not to another. */
    @Test
    void aLinkIsNotConfirmedWhileAClientWithoutHardLinksHoldsTheName() throws Exception {
        Files.writeString(claim, digest(OTHERS));
        assertEquals(PutOutcome.UNKNOWN, linking().put(KEY, OURS));
        StorageException e =
                assertThrows(StorageException.class, () -> claiming().put(KEY, OTHERS));
        assertEquals(FailureKind.INTEGRITY_FAILURE, e.kind());
        assertEquals(PutOutcome.CONFIRMED, linking().put(KEY, OURS));
        assertArrayEquals(OURS, linking().getBytes(KEY, 10));
    }
}
