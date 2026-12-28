package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.format.MembershipRecord;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EpochAnchorTest {
    @TempDir
    Path dir;

    @Test
    void observedRotationCannotBeHiddenOnReopenEvenWithReusedPassphrase() throws IOException {
        Path root = Files.createDirectories(dir.resolve("root"));
        byte[] oldBootstrap;
        try (Workspace ws = Workspace.init(
                root,
                "filesystem",
                Map.of("root", dir.resolve("store").toString()),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover())) {
            oldBootstrap = ws.provider().getBytes(Workspace.BOOTSTRAP, Corpus.SIZE.b());
            new Members(ws).retire(List.of(Identifier.random(RandomSource.secure())), Corpus.PASSPHRASE.toCharArray());
        }
        try (Workspace current = Corpus.open(root)) {
            assertEquals(2, current.epoch());
            // The provider now withholds the new membership/bootstrap and replays the authentic old wrapper.
            current.provider().delete(new ObjectKey(MembershipRecord.NAMESPACE, MembershipRecord.name(2)));
            current.provider().delete(Workspace.bootstrapKey(2));
            current.provider().put(Workspace.BOOTSTRAP, oldBootstrap);
        }
        EngineException failure = assertThrows(EngineException.class, () -> Corpus.open(root));
        assertTrue(failure.getMessage().contains("locally observed epoch"), failure.getMessage());
    }

    @Test
    void observedSuccessorPersistsEvenBeforeItsPassphraseIsAvailable() throws IOException {
        Path root = Files.createDirectories(dir.resolve("root"));
        try (Workspace ws = Workspace.init(
                root,
                "memory",
                Map.of("store", "epoch-floor"),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover())) {
            ws.observeEpoch(2);
        }
        assertThrows(EngineException.class, () -> Corpus.open(root));
    }

    @Test
    void acceptedBootstrapForkAndRecreationTargetCannotChange() throws IOException {
        Path root = Files.createDirectories(dir.resolve("root"));
        Identifier repository = Identifier.random(RandomSource.secure());
        byte[] original = {1, 2, 3};
        EpochAnchor.accept(root, repository, 1, original);
        assertThrows(EngineException.class, () -> EpochAnchor.accept(root, repository, 1, new byte[] {1, 2, 4}));
        Identifier target = Identifier.random(RandomSource.secure());
        EpochAnchor.recreated(root, repository, target);
        assertEquals(target.encoded(), EpochAnchor.read(root, repository).recreated());
        assertThrows(
                EngineException.class,
                () -> EpochAnchor.recreated(root, repository, Identifier.random(RandomSource.secure())));
    }

    @Test
    void recreationFenceSurvivesReopeningTheOldRoot() throws IOException {
        Path root = Files.createDirectories(dir.resolve("root"));
        try (Workspace ws = Workspace.init(
                root,
                "memory",
                Map.of("store", "recreation-floor"),
                Corpus.PASSPHRASE.toCharArray(),
                Corpus.SIZE,
                Providers.discover())) {
            ws.observeRecreation(Identifier.random(RandomSource.secure()));
        }
        try (Workspace ws = Corpus.open(root)) {
            assertTrue(ws.fenced().isPresent());
            assertTrue(new Publisher(ws).publish().state().contains("FENCED"));
        }
    }
}
