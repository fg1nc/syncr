package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.cert.CertificateFactory;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PeerIdentityTrustTest {
    @TempDir
    Path dir;

    @Test
    void keyProfileAndIdentityPersistWithoutOverwritingExistingKey() throws Exception {
        Path file = dir.resolve("device/identity");
        PeerIdentity first = PeerIdentity.create(file);
        PeerIdentity second = PeerIdentity.load(file);
        assertEquals(first.deviceId(), second.deviceId());
        assertEquals(64, first.deviceId().length());
        PeerIdentity.validate(first.certificate());
        assertThrows(IOException.class, () -> PeerIdentity.create(file));
        assertEquals(first.deviceId(), PeerIdentity.load(file).deviceId());
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix"))
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file));
        PeerIdentity renewed = PeerIdentity.renewCertificate(file);
        assertEquals(first.deviceId(), renewed.deviceId());
        assertFalse(java.util.Arrays.equals(
                first.certificate().getEncoded(), renewed.certificate().getEncoded()));
        byte[] bad = first.certificate().getEncoded();
        bad[bad.length - 1] ^= 1;
        var certificate = (java.security.cert.X509Certificate)
                CertificateFactory.getInstance("X.509").generateCertificate(new java.io.ByteArrayInputStream(bad));
        assertThrows(java.security.GeneralSecurityException.class, () -> PeerIdentity.validate(certificate));
    }

    @Test
    void grantsRequireExplicitRootActorsAndRetainHistoryAcrossRecoveryReapprovalAndRestart() throws Exception {
        Path config = dir.resolve("device"), root = Files.createDirectories(dir.resolve("root"));
        String peer = "aa".repeat(32),
                repo = "bb".repeat(16),
                local = "cc".repeat(16),
                actor = "dd".repeat(16),
                next = "ee".repeat(16);
        try (var trust = new PeerTrustStore(config)) {
            assertThrows(PeerException.class, () -> trust.require(peer, repo));
            trust.approve(peer, repo, root, local, actor);
            trust.approve(peer, repo, root, local, next);
            assertEquals(Set.of(actor, next), trust.require(peer, repo).approvedActors());
            assertThrows(IOException.class, () -> trust.approve(peer, repo, dir.resolve("other-root"), local, next));
            trust.rebindLocalActor(repo, root, "ff".repeat(16));
            assertFalse(trust.pinned(peer));
            trust.approve(peer, repo, root, "ff".repeat(16), next);
        }
        try (var trust = new PeerTrustStore(config)) {
            var grant = trust.require(peer, repo);
            assertEquals("ff".repeat(16), grant.localActor());
            assertEquals(Set.of(actor, next), grant.approvedActors());
            trust.disable(peer, repo);
        }
        try (var trust = new PeerTrustStore(config)) {
            assertFalse(trust.pinned(peer));
        }
    }

    @Test
    void canonicalGrantReloadDoesNotRequireAnOnlineRoot() throws Exception {
        Path root = Files.createDirectories(dir.resolve("removable-root"));
        Path canonical = root.toRealPath();
        String peer = "aa".repeat(32), repo = "bb".repeat(16), local = "cc".repeat(16), actor = "dd".repeat(16);
        try (var trust = new PeerTrustStore(dir.resolve("device"))) {
            trust.approve(peer, repo, root, local, actor);
        }
        Files.delete(root);
        try (var trust = new PeerTrustStore(dir.resolve("device"))) {
            assertEquals(canonical, trust.require(peer, repo).root());
        }
    }

    @Test
    void simultaneousIdentityCreationHasOnlyOneWinner() throws Exception {
        Path file = dir.resolve("device/identity");
        java.util.concurrent.atomic.AtomicInteger successes = new java.util.concurrent.atomic.AtomicInteger();
        Runnable create = () -> {
            try {
                PeerIdentity.create(file);
                successes.incrementAndGet();
            } catch (IOException expected) {
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
        CompletableFuture.allOf(CompletableFuture.runAsync(create), CompletableFuture.runAsync(create))
                .join();
        assertEquals(1, successes.get());
        PeerIdentity.load(file);
    }
}
