package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.format.MembershipRecord;
import io.fginc.syncr.format.RecreatedRecord;
import io.fginc.syncr.format.SealedObject;
import io.fginc.syncr.storage.spi.Capabilities;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.storage.spi.StorageProviderFactory;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Epoch changes observed during an operation must stop publication of live control records. */
class ControlEpochSecurityTest {
    @TempDir
    Path dir;

    private final AtomicReference<Consumer<ObjectKey>> beforeGet = new AtomicReference<>(key -> {});

    private Providers providers() {
        StorageProviderFactory delegate =
                Providers.discover().factory("filesystem").orElseThrow();
        return Providers.of(List.of(new StorageProviderFactory() {
            @Override
            public String id() {
                return delegate.id();
            }

            @Override
            public int spiMajorVersion() {
                return delegate.spiMajorVersion();
            }

            @Override
            public StorageProvider open(Map<String, String> config, Credentials credentials) {
                return new HookedProvider(delegate.open(config, credentials), beforeGet);
            }
        }));
    }

    private Workspace init() throws IOException {
        return Workspace.init(
                Files.createDirectories(dir.resolve("root")),
                "filesystem",
                Map.of("root", dir.resolve("store").toString()),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                providers());
    }

    private RecreatedRecord.Pointer pointer(Workspace ws, Identifier repoId, int epoch) {
        return new RecreatedRecord.Pointer(
                repoId,
                epoch,
                ws.actor(),
                0,
                Identifier.random(RandomSource.secure()),
                Corpus.SIZE.b(),
                "filesystem",
                Map.of("root", dir.resolve("new-store").toString()));
    }

    @Test
    void recreationDiscoveredDuringRetirementPollPreventsAnyRotationUpload() throws IOException {
        try (Workspace ws = init()) {
            SealedObject pointer =
                    ws.writer().writeRecreated(pointer(ws, ws.config().repoId(), ws.epoch()));
            ObjectKey key = new ObjectKey(pointer.namespace(), pointer.name());
            AtomicInteger reads = new AtomicInteger();
            beforeGet.set(requested -> {
                if (requested.equals(key) && reads.incrementAndGet() == 2) {
                    ws.provider().put(key, pointer.bytes());
                }
            });
            assertThrows(
                    EngineException.class,
                    () -> new Members(ws)
                            .retire(List.of(Identifier.random(RandomSource.secure())), "new passphrase".toCharArray()));
            assertEquals(2, reads.get(), "the pointer arrived between the preflight and polling checks");
            assertTrue(ws.fenced().isPresent());
            assertFalse(Files.exists(Config.stateDirectory(ws.root()).resolve(PendingRotation.DIRECTORY)));
            StorageException absent = assertThrows(
                    StorageException.class,
                    () -> ws.provider()
                            .getBytes(
                                    new ObjectKey(MembershipRecord.NAMESPACE, MembershipRecord.name(2)),
                                    Corpus.SIZE.b()));
            assertEquals(FailureKind.NOT_FOUND, absent.kind());
        }
    }

    @Test
    void epochObservedDuringExportPreventsTheCutoverPointer() throws IOException {
        try (Workspace ws = init()) {
            Files.writeString(ws.root().resolve("file.txt"), "content to export");
            assertTrue(new Publisher(ws).publish().published());
            AtomicInteger observations = new AtomicInteger();
            beforeGet.set(key -> {
                if (key.namespace().startsWith("objects/") && observations.getAndIncrement() == 0) {
                    ws.observeEpoch(ws.epoch() + 1);
                }
            });
            assertThrows(
                    EngineException.class,
                    () -> new Recreation(ws)
                            .recreate(
                                    dir.resolve("config"),
                                    "new passphrase".toCharArray(),
                                    Corpus.SIZE,
                                    false,
                                    providers(),
                                    Credentials.none()));
            assertTrue(observations.get() > 0, "epoch changed after export started reading content");
            assertTrue(new Recreation(ws).pointer().isEmpty(), "no cutover was published from the stale workspace");
            assertTrue(ws.fenced().isPresent());
        }
    }

    @Test
    void historicalEpochKeysCannotForgeACurrentRecreationPointer() throws IOException {
        SealedObject forged;
        try (Workspace ws = init()) {
            // A former member can use old keys to claim any payload epoch or actor.
            forged = ws.writer().writeRecreated(pointer(ws, ws.config().repoId(), 2));
            new Members(ws).retire(List.of(Identifier.random(RandomSource.secure())), "new passphrase".toCharArray());
        }
        try (Workspace current = Workspace.open(dir.resolve("root"), "new passphrase".toCharArray(), providers())) {
            assertEquals(2, current.epoch());
            ObjectKey key = new ObjectKey(forged.namespace(), forged.name());
            current.provider().put(key, forged.bytes());
            assertThrows(EngineException.class, () -> new Recreation(current).pointer());
            assertTrue(EpochAnchor.read(current.root(), current.config().repoId())
                    .recreated()
                    .isEmpty());
            assertTrue(current.fenced().isEmpty());

            current.provider().delete(key);
            SealedObject authentic = current.writer()
                    .writeRecreated(pointer(current, current.config().repoId(), current.epoch()));
            current.provider().put(key, authentic.bytes());
            assertTrue(new Recreation(current).pointer().isPresent());
            assertTrue(current.fenced().isPresent());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void currentKeyPointersStillRequireMatchingRepositoryAndEpoch(boolean wrongRepository) throws IOException {
        try (Workspace ws = init()) {
            SealedObject pointer = ws.writer()
                    .writeRecreated(pointer(
                            ws,
                            wrongRepository
                                    ? Identifier.random(RandomSource.secure())
                                    : ws.config().repoId(),
                            wrongRepository ? ws.epoch() : ws.epoch() + 1));
            ws.provider().put(new ObjectKey(pointer.namespace(), pointer.name()), pointer.bytes());
            assertThrows(EngineException.class, () -> new Recreation(ws).pointer());
            assertTrue(EpochAnchor.read(ws.root(), ws.config().repoId())
                    .recreated()
                    .isEmpty());
            assertTrue(ws.fenced().isEmpty());
        }
    }

    private record HookedProvider(StorageProvider delegate, AtomicReference<Consumer<ObjectKey>> beforeGet)
            implements StorageProvider {
        @Override
        public PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
            return delegate.put(key, source, length);
        }

        @Override
        public long get(ObjectKey key, OutputStream destination, long maxLength) {
            beforeGet.get().accept(key);
            return delegate.get(key, destination, maxLength);
        }

        @Override
        public ListPage list(String namespace, Optional<String> token) {
            return delegate.list(namespace, token);
        }

        @Override
        public void delete(ObjectKey key) {
            delegate.delete(key);
        }

        @Override
        public Capabilities capabilities() {
            return delegate.capabilities();
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
