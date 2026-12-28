package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.format.ObjectFetcher;
import io.fginc.syncr.format.ObjectRef;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.testkit.MemoryStorageProviderFactory;
import io.fginc.syncr.testkit.MemoryStores;
import io.fginc.syncr.testkit.ProviderFaults;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DownloadsTest {
    private final Downloads downloads = new Downloads();
    private final Downloads another = new Downloads();

    @AfterEach
    void release() {
        downloads.clear();
        another.clear();
    }

    private static ObjectRef ref(int seed, byte[] wire) {
        return new ObjectRef(new Identifier(Corpus.bytes(seed, Identifier.LENGTH)), Sha256.of(wire));
    }

    @Test
    void distinctKeysOverlapButDuplicatesDoNotAndBothReadPassesCheckHashes() {
        byte[] wire = Corpus.bytes(3, (1 << 20) + 65536);
        ObjectRef a = ref(1, wire);
        ObjectRef b = ref(2, wire);
        CountDownLatch pair = new CountDownLatch(2);
        AtomicInteger gets = new AtomicInteger();
        ObjectFetcher source = (namespace, name) -> {
            gets.incrementAndGet();
            pair.countDown();
            try {
                assertTrue(pair.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
            return wire;
        };
        ObjectFetcher pages = downloads.verify(source, List.of(a, a, b), 2).orElseThrow();
        assertArrayEquals(wire, pages.fetchVerified(a));
        ObjectFetcher apply = downloads.forApply(source);
        assertArrayEquals(wire, apply.fetchVerified(b));
        ObjectRef conflict = new ObjectRef(a.name(), Sha256.of(new byte[0]));
        assertThrows(FormatException.class, () -> pages.fetchVerified(conflict));
        assertThrows(FormatException.class, () -> apply.fetchVerified(conflict));
        assertEquals(2, gets.get());
        assertTrue(downloads.verify(source, List.of(a, conflict), 2).isEmpty());
    }

    @Test
    void anotherCommitChecksTheProviderAgainAndCannotBorrowAnUnlistedPage() {
        byte[] wire = Corpus.bytes(3, Corpus.SIZE.b());
        ObjectRef a = ref(1, wire);
        ObjectRef b = ref(2, wire);
        assertTrue(downloads.verify((ns, name) -> wire, List.of(a), 1).isPresent());
        ObjectFetcher missing = (ns, name) -> {
            if (name.equals(a.name().encoded())) throw new FormatException("missing object");
            return wire;
        };
        ObjectFetcher pages = downloads.verify(missing, List.of(b), 1).orElseThrow();
        assertThrows(FormatException.class, () -> pages.fetchVerified(a));
        assertTrue(downloads.verify(missing, List.of(a), 1).isEmpty());
        assertThrows(FormatException.class, () -> downloads.forApply(missing).fetchVerified(a));
        assertTrue(downloads.verify((ns, name) -> wire, List.of(a), 1).isPresent());
        assertTrue(downloads
                .verify((ns, name) -> new byte[wire.length], List.of(a), 1)
                .isEmpty());
    }

    @Test
    void providerErrorsPropagateAfterDrainingAndDiscardPartialResults() {
        byte[] wire = Corpus.bytes(3, Corpus.SIZE.b());
        ObjectRef a = ref(1, wire);
        ObjectRef b = ref(2, wire);
        StorageException outage = new StorageException(FailureKind.RETRYABLE_TRANSPORT, "offline");
        ObjectFetcher source = (ns, name) -> {
            if (name.equals(b.name().encoded())) throw outage;
            return wire;
        };
        assertSame(outage, assertThrows(StorageException.class, () -> downloads.verify(source, List.of(a, b), 2)));
        ObjectFetcher offline = (ns, name) -> {
            throw outage;
        };
        assertThrows(StorageException.class, () -> downloads.forApply(offline).fetchVerified(a));
    }

    @Test
    void rootsShareTheByteCeilingButNeverEachOthersContents() {
        byte[] wire = Corpus.bytes(3, 1 << 20);
        ObjectFetcher source = (ns, name) -> wire;
        ObjectFetcher missing = (ns, name) -> {
            throw new FormatException("missing object");
        };
        ObjectRef first = ref(1, wire);
        assertTrue(downloads.verify(source, List.of(first), 1).isPresent());
        assertThrows(FormatException.class, () -> another.forApply(missing).fetchVerified(first));
        int slots = Downloads.BUDGET_BYTES / wire.length;
        for (int i = 0; i < slots; i++) {
            assertTrue(another.verify(source, List.of(ref(i + 2, wire)), 1).isPresent());
        }
        assertThrows(FormatException.class, () -> downloads.forApply(missing).fetchVerified(first));
        assertArrayEquals(wire, another.forApply(missing).fetchVerified(ref(slots + 1, wire)));
    }

    @Test
    void badDependenciesWaitAndFullVerificationNeverReadsFromTheApplyBuffer(@TempDir Path dir) throws IOException {
        String store = "download-verify";
        Map<String, String> config = Map.of("store", store);
        byte[] contents = Corpus.bytes(11, 3 * Corpus.SIZE.b());
        ProviderFaults faults = new ProviderFaults();
        Providers providers = Providers.of(List.of(faults.wrap(new MemoryStorageProviderFactory())));
        try (Workspace writer = Workspace.init(
                Files.createDirectory(dir.resolve("first")),
                "memory",
                config,
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                providers)) {
            Files.write(writer.root().resolve("large"), contents);
            assertTrue(new Publisher(writer).publish().published());
            try (Workspace receiver = Workspace.connect(
                    Files.createDirectory(dir.resolve("second")),
                    "memory",
                    config,
                    writer.config().repoId(),
                    Corpus.PASSPHRASE.toCharArray(),
                    providers)) {
                faults.arm(ProviderFaults.Fault.CORRUPTION, ProviderFaults.Operation.GET);
                Indexer indexer = new Indexer(receiver);
                assertEquals(1, indexer.poll().pending());
                assertTrue(indexer.snapshot().commits().isEmpty());
                faults.heal();
                assertEquals(1, indexer.poll().indexed());
                faults.arm(ProviderFaults.Fault.CORRUPTION, ProviderFaults.Operation.GET);
                var report = new Verifier(receiver).verify(true);
                assertFalse(report.ok());
                assertTrue(report.problems().stream().anyMatch(problem -> problem.contains("dependency")));
                faults.heal();
                assertEquals(1, new Applier(receiver).apply().applied());
                assertArrayEquals(contents, Files.readAllBytes(receiver.root().resolve("large")));
                assertTrue(new Verifier(receiver).verify(true).ok());
            }
        } finally {
            MemoryStores.forget(store);
        }
    }
}
