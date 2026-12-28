package io.fginc.syncr.ui;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.EngineException;
import io.fginc.syncr.engine.PeerInvite;
import io.fginc.syncr.engine.peer.PeerEnrollment;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SetupCheckTest {
    @TempDir
    Path dir;

    @Test
    void interruptedPeerEnrollmentCanOnlyResumeWithMatchingInvite() throws IOException {
        Assumptions.assumeTrue(SetupCheck.peerAvailable());
        Path root = Files.createDirectories(dir.resolve("staged")).toRealPath();
        Path config = dir.resolve("config");
        var invite = new PeerInvite(
                "ab".repeat(16), WireSize.MIN, 1, "de".repeat(32), "ff".repeat(32), "cc".repeat(16), "localhost:1234");
        var enrollment = PeerEnrollment.create(
                root, invite.repoId(), invite.objectSize(), invite.epoch(), invite.bootstrapHash());
        String review = SetupCheck.preview(config, root, "peer", true, Map.of("invite", invite.encode()));
        assertTrue(review.contains("\"files\":0"));
        assertTrue(PeerEnrollment.load(root)
                .open()
                .actorId()
                .equals(enrollment.open().actorId()));
        var other = new PeerInvite(
                "cd".repeat(16),
                WireSize.MIN,
                1,
                invite.bootstrapHash(),
                invite.deviceId(),
                invite.actor(),
                invite.address());
        assertThrows(
                IllegalArgumentException.class,
                () -> SetupCheck.preview(config, root, "peer", true, Map.of("invite", other.encode())));
        Files.writeString(root.resolve("unrelated"), "data");
        assertThrows(
                IllegalArgumentException.class,
                () -> SetupCheck.preview(config, root, "peer", true, Map.of("invite", invite.encode())));
    }

    @Test
    void validatesBeforeWritingAndCanRestartWithTheOriginalFolder() throws IOException {
        Path config = dir.resolve("config");
        Path root = Files.createDirectories(dir.resolve("work"));
        Path store = dir.resolve("drive");
        var settings = Map.of("store", store.toString());
        Files.writeString(root.resolve("one"), "data");
        Files.createDirectory(root.resolve("build"));
        String first = SetupCheck.preview(config, root, "filesystem", false, settings);
        assertTrue(first.contains("\"files\":1"), first);
        assertTrue(first.contains("\"excluded\":1"), first);
        assertTrue(first.contains("\"defaults\":true"), first);
        assertThrows(
                IllegalArgumentException.class, () -> SetupCheck.preview(config, root, "filesystem", true, settings));
        assertThrows(
                IllegalArgumentException.class,
                () -> SetupCheck.preview(config, root.resolve("one"), "filesystem", false, settings));
        assertThrows(
                EngineException.class,
                () -> SetupCheck.preview(
                        config,
                        root,
                        "filesystem",
                        false,
                        Map.of("store", root.resolve("store").toString())));
        Files.writeString(root.resolve(".syncrignore"), "[z-a]");
        assertThrows(
                IllegalArgumentException.class, () -> SetupCheck.preview(config, root, "filesystem", false, settings));
        Files.writeString(root.resolve(".syncrignore"), "one");
        String retry = SetupCheck.preview(config, root, "filesystem", false, settings);
        assertTrue(retry.contains("\"files\":0"), retry);
        assertTrue(retry.contains("\"existing\":true"), retry);
        assertFalse(Files.exists(root.resolve(".syncr")));
        assertFalse(Files.exists(store));
        assertFalse(Files.exists(config.resolve("secrets")));
    }
}
