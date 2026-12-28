package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Argon2;
import io.fginc.syncr.crypto.Bootstrap;
import io.fginc.syncr.crypto.KeyHierarchy;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.crypto.SecretBytes;
import io.fginc.syncr.format.MembershipRecord;
import io.fginc.syncr.format.ObjectSealer;
import io.fginc.syncr.format.RepositoryWriter;
import io.fginc.syncr.storage.spi.Capabilities;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PendingRotationTest {
    private static final String ROTATED = "new rotation passphrase";

    @TempDir
    Path dir;

    record Pair(byte[] membership, byte[] bootstrap) {}

    @Test
    void reopenCompletesAPartialRotationUsingTheExactFrozenCiphertexts() throws IOException {
        Path root = Files.createDirectories(dir.resolve("root"));
        Path pending = Config.stateDirectory(root).resolve(PendingRotation.DIRECTORY);
        Pair pair;
        try (Workspace ws = Corpus.init(root, dir.resolve("store"))) {
            pair = pair(ws);
            PendingRotation.stage(root, ws.config(), 2, pair.membership(), pair.bootstrap());
            if (root.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(pending));
                assertEquals(
                        PosixFilePermissions.fromString("rw-------"),
                        Files.getPosixFilePermissions(pending.resolve(PendingRotation.READY)));
            }
            FailingBootstrap provider = new FailingBootstrap(ws.provider());
            assertThrows(EngineException.class, () -> PendingRotation.resume(root, ws.config(), provider));
            assertEquals(2, provider.puts, "membership succeeded, bootstrap outcome was unknown");
            assertTrue(Files.isRegularFile(pending.resolve(PendingRotation.READY)));
            assertArrayEquals(pair.membership(), ws.provider().getBytes(membershipKey(), Corpus.SIZE.b()));
        }
        // Simulate a process lifetime ending after the membership record became visible.
        // The original in-memory new keys are gone; only the encrypted staged pair remains.
        try (Workspace reopened = Workspace.open(root, ROTATED.toCharArray(), Providers.discover())) {
            assertEquals(2, reopened.epoch());
            assertArrayEquals(pair.membership(), reopened.provider().getBytes(membershipKey(), Corpus.SIZE.b()));
            assertArrayEquals(
                    pair.bootstrap(), reopened.provider().getBytes(Workspace.bootstrapKey(2), Corpus.SIZE.b()));
            assertEquals(2, EpochAnchor.read(root, reopened.config().repoId()).floor());
            assertFalse(Files.exists(pending.resolve(PendingRotation.READY)));
            assertTrue(reopened.membership().isPresent());
        }
    }

    @Test
    void damagedStagingNeverUploadsAnyPartOfTheRotation() throws IOException {
        Path root = Files.createDirectories(dir.resolve("root"));
        try (Workspace ws = Corpus.init(root, dir.resolve("store"))) {
            Pair pair = pair(ws);
            PendingRotation.stage(root, ws.config(), 2, pair.membership(), pair.bootstrap());
            Path pending = Config.stateDirectory(root).resolve(PendingRotation.DIRECTORY);
            Files.writeString(pending.resolve("membership.b64"), "damaged");
            FailingBootstrap provider = new FailingBootstrap(ws.provider());
            assertThrows(EngineException.class, () -> PendingRotation.resume(root, ws.config(), provider));
            assertEquals(0, provider.puts);
            assertTrue(Files.isRegularFile(pending.resolve(PendingRotation.READY)));
        }
    }

    @Test
    void unsupportedEpochCannotBeStagedOrResumed() throws IOException {
        Path root = Files.createDirectories(dir.resolve("root"));
        try (Workspace ws = Corpus.init(root, dir.resolve("store"))) {
            Pair pair = pair(ws);
            Path pending = Config.stateDirectory(root).resolve(PendingRotation.DIRECTORY);
            assertThrows(
                    EngineException.class,
                    () -> PendingRotation.stage(
                            root, ws.config(), Workspace.MAX_EPOCHS + 1, pair.membership(), pair.bootstrap()));
            assertFalse(Files.exists(pending));

            PendingRotation.stage(root, ws.config(), 2, pair.membership(), pair.bootstrap());
            Path ready = pending.resolve(PendingRotation.READY);
            Files.writeString(
                    ready, Files.readString(ready).replace("epoch=2\n", "epoch=" + (Workspace.MAX_EPOCHS + 1) + "\n"));
            FailingBootstrap provider = new FailingBootstrap(ws.provider());
            assertThrows(EngineException.class, () -> PendingRotation.resume(root, ws.config(), provider));
            assertEquals(0, provider.puts);
            assertTrue(Files.isRegularFile(ready));
        }
    }

    private static Pair pair(Workspace ws) {
        RandomSource random = RandomSource.secure();
        try (SecretBytes root = SecretBytes.adopt(random.bytes(32));
                SecretBytes rootSecret = SecretBytes.adopt(random.bytes(32))) {
            KeyHierarchy keys = KeyHierarchy.forEpoch(ws.config().repoId(), root);
            try {
                MembershipRecord record = new MembershipRecord(
                        ws.config().repoId(),
                        2,
                        ws.actor(),
                        ws.epochRoot().reveal(),
                        List.of(ws.actor()),
                        List.of(),
                        0);
                byte[] membership = new RepositoryWriter(
                                new ObjectSealer(keys, Corpus.SIZE, random),
                                ws.state().actorKey())
                        .writeMembership(record)
                        .bytes();
                java.util.Arrays.fill(record.previousEpochRoot(), (byte) 0);
                Bootstrap.Descriptor old = ws.descriptor();
                byte[] bootstrap = Bootstrap.create(
                        Corpus.SIZE,
                        ws.config().repoId(),
                        rootSecret,
                        root,
                        new Bootstrap.Descriptor(
                                old.version(), 2, old.pathPolicy(), old.attributeSet(), old.initialActor()),
                        ROTATED.toCharArray(),
                        Argon2.Params.recommended(),
                        Optional.empty(),
                        random);
                return new Pair(membership, bootstrap);
            } finally {
                keys.close();
            }
        }
    }

    private static ObjectKey membershipKey() {
        return new ObjectKey(MembershipRecord.NAMESPACE, MembershipRecord.name(2));
    }

    private static final class FailingBootstrap implements StorageProvider {
        final StorageProvider delegate;
        int puts;

        FailingBootstrap(StorageProvider delegate) {
            this.delegate = delegate;
        }

        @Override
        public PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
            puts++;
            return key.equals(Workspace.bootstrapKey(2)) ? PutOutcome.UNKNOWN : delegate.put(key, source, length);
        }

        @Override
        public long get(ObjectKey key, OutputStream destination, long maxLength) {
            return delegate.get(key, destination, maxLength);
        }

        @Override
        public ListPage list(String namespace, Optional<String> token) {
            return delegate.list(namespace, token);
        }

        @Override
        public Capabilities capabilities() {
            return delegate.capabilities();
        }

        @Override
        public void close() {}
    }
}
