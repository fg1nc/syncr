package io.fginc.syncr.ui;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalAdminTest {
    @Test
    void anIncompleteCopyIsRefusedUnlessThePageAsksForIt(@TempDir Path temp) throws Exception {
        Path config = temp.resolve("cfg");
        Path root = Files.createDirectory(temp.resolve("first"));
        var setup = FolderSetup.perform(
                config,
                new FolderSetup.Request(
                        root,
                        "filesystem",
                        Map.of("root", temp.resolve("store").toString()),
                        Map.of(),
                        "isolated test passphrase".toCharArray(),
                        Optional.empty(),
                        new WireSize(WireSize.DEFAULT)));
        try (var daemon =
                Daemon.start(config, Roots.load(config), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(15)));
            var session = daemon.addRoot(setup.entry());
            Files.writeString(root.resolve("sample.txt"), "known");
            session.syncNow();
            // A commit of another device whose record cannot be read.
            var other = io.fginc.syncr.crypto.Identifier.random(io.fginc.syncr.crypto.RandomSource.secure());
            session.workspace()
                    .provider()
                    .put(
                            new io.fginc.syncr.storage.spi.ObjectKey(
                                    io.fginc.syncr.format.ObjectSealer.commitNamespace(other, 1),
                                    io.fginc.syncr.format.ObjectSealer.commitName(1)),
                            new byte[WireSize.DEFAULT]);
            Path into = temp.resolve("copy");
            var form = new HashMap<>(Map.of(
                    "action",
                    "restore",
                    "root",
                    root.toString(),
                    "repository",
                    setup.repository().encoded(),
                    "into",
                    into.toString()));
            String why = assertThrows(EngineException.class, () -> LocalAdmin.run(daemon, form))
                    .getMessage();
            assertTrue(why.contains("commit 1 of device " + other.encoded().substring(0, 6) + " refused"), why);
            assertFalse(Files.exists(into));
            form.put("allowIncomplete", "false");
            assertThrows(EngineException.class, () -> LocalAdmin.run(daemon, form));
            form.put("allowIncomplete", "true");
            String report = LocalAdmin.run(daemon, form);
            assertTrue(report.contains("this is not the latest state"), report);
            assertEquals("known", Files.readString(into.resolve("sample.txt")));
        }
    }

    @Test
    void recoverAndRetireWithoutStoppingOtherFolders(@TempDir Path temp) throws Exception {
        Path config = temp.resolve("cfg");
        Path root = Files.createDirectory(temp.resolve("first"));
        String pass = "isolated test passphrase";
        var location = Map.of("root", temp.resolve("store").toString());
        var first = FolderSetup.perform(
                config,
                new FolderSetup.Request(
                        root,
                        "filesystem",
                        location,
                        Map.of(),
                        pass.toCharArray(),
                        Optional.empty(),
                        new WireSize(WireSize.DEFAULT)));
        var form = new HashMap<>(Map.of(
                "action",
                "kit",
                "root",
                root.toString(),
                "repository",
                first.repository().encoded()));
        try (var daemon =
                Daemon.start(config, Roots.load(config), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(15)));
            assertThrows(
                    EngineException.class,
                    () -> LocalAdmin.run(daemon, Map.of("action", "retry", "root", root.toString())));
            var passFile = first.entry().passphraseFile().orElseThrow();
            Files.delete(passFile);
            assertThrows(EngineException.class, () -> daemon.addRoot(first.entry()));
            assertTrue(daemon.session(root).isEmpty());
            assertTrue(LocalAdmin.run(daemon, Map.of("action", "identify", "root", root.toString()))
                    .contains(first.repository().encoded()));
            assertThrows(
                    EngineException.class,
                    () -> LocalAdmin.run(daemon, Map.of("action", "retry", "root", root.toString())));
            LocalAdmin.run(
                    daemon,
                    Map.of(
                            "action",
                            "passphrase",
                            "root",
                            root.toString(),
                            "repository",
                            first.repository().encoded(),
                            "passphrase",
                            pass));
            var firstSession = daemon.session(root).orElseThrow();
            Files.writeString(root.resolve("sample.txt"), "survives recovery");
            firstSession.syncNow();
            var response = LocalAdmin.run(daemon, form);
            var kit = response.split("\"")[3];
            assertFalse(new String(Base64.getDecoder().decode(kit), java.nio.charset.StandardCharsets.ISO_8859_1)
                    .contains(pass));
            var description = LocalAdmin.run(daemon, Map.of("action", "import", "kit", kit));
            assertTrue(description.contains(first.repository().encoded()), description);
            var saved = Config.readKit(Base64.getDecoder().decode(kit));
            var details = Invite.of(saved, Optional.empty());
            Path second = temp.resolve("recovered");
            var recovered = FolderSetup.perform(
                    config,
                    new FolderSetup.Request(
                            second,
                            details.providerId(),
                            details.location(),
                            Map.of(),
                            pass.toCharArray(),
                            Optional.of(saved.repoId()),
                            saved.size()));
            var secondSession = daemon.addRoot(recovered.entry());
            secondSession.syncNow();
            assertEquals("survives recovery", Files.readString(second.resolve("sample.txt")));
            Files.writeString(second.resolve("second.txt"), "a published edit identifies this actor");
            secondSession.syncNow();
            form.put("action", "members");
            String members = LocalAdmin.run(daemon, form);
            assertTrue(members.contains(recovered.actor()), members);
            form.put("action", "passphrase");
            form.put("passphrase", "incorrect passphrase");
            assertThrows(EngineException.class, () -> LocalAdmin.run(daemon, form));
            assertTrue(daemon.session(root).isPresent());
            form.put("action", "retire");
            form.put("actor", recovered.actor());
            form.put("passphrase", "fresh replacement passphrase");
            assertTrue(LocalAdmin.run(daemon, form).contains("epoch"));
            assertSame(secondSession, daemon.session(second).orElseThrow());
            assertTrue(daemon.session(root).isPresent());
            form.put("action", "preview");
            assertTrue(LocalAdmin.run(daemon, form).contains("export"));
            form.put("action", "recreate");
            form.put("passphrase", "new migration passphrase");
            assertTrue(LocalAdmin.run(daemon, form).contains("Switched"));
            assertNotEquals(
                    first.repository(),
                    daemon.session(root).orElseThrow().workspace().config().repoId());
            assertEquals("survives recovery", Files.readString(root.resolve("sample.txt")));
            assertThrows(EngineException.class, () -> LocalAdmin.run(daemon, form));
        }
    }

    @Test
    void cleanProfileRecoversOnlyFromKitAndIndependentPassphrase(@TempDir Path temp) throws Exception {
        Path first = temp.resolve("old-profile");
        Path source = Files.createDirectory(temp.resolve("source"));
        var location = Map.of("root", temp.resolve("backend").toString());
        String password = "clean drill test secret";
        var setup = FolderSetup.perform(
                first,
                new FolderSetup.Request(
                        source,
                        "filesystem",
                        location,
                        Map.of(),
                        password.toCharArray(),
                        Optional.empty(),
                        new WireSize(WireSize.MIN)));
        String encoded;
        try (var old =
                Daemon.start(first, Roots.load(first), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(old.awaitRootsOpen(Duration.ofSeconds(30)));
            var hosted = old.addRoot(setup.entry());
            Files.write(source.resolve("binary.dat"), new byte[] {0, 1, -1, 2, 0});
            hosted.syncNow();
            encoded = LocalAdmin.run(
                            old,
                            Map.of(
                                    "action",
                                    "kit",
                                    "root",
                                    source.toString(),
                                    "repository",
                                    setup.repository().encoded()))
                    .split("\"")[3];
        }
        Path clean = temp.resolve("new-profile");
        Path dest = temp.resolve("restored");
        try (var fresh =
                Daemon.start(clean, Roots.load(clean), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            assertTrue(fresh.awaitRootsOpen(Duration.ofSeconds(30)));
            assertTrue(fresh.sessions().isEmpty());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> LocalAdmin.run(fresh, Map.of("action", "import", "kit", "%%%")));
            byte[] data = Base64.getDecoder().decode(encoded);
            var props = new java.util.Properties();
            props.load(new java.io.ByteArrayInputStream(data));
            props.remove("provider.root");
            var buffer = new java.io.ByteArrayOutputStream();
            props.store(buffer, "missing location");
            String missing = Base64.getEncoder().encodeToString(buffer.toByteArray());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> LocalAdmin.run(fresh, Map.of("action", "import", "kit", missing)));
            assertTrue(LocalAdmin.run(fresh, Map.of("action", "import", "kit", encoded))
                    .contains(setup.repository().encoded()));
            var kit = Config.readKit(data);
            var info = Invite.of(kit, Optional.empty());
            assertThrows(
                    EngineException.class,
                    () -> FolderSetup.perform(
                            clean,
                            new FolderSetup.Request(
                                    dest,
                                    info.providerId(),
                                    info.location(),
                                    Map.of(),
                                    "wrong secret".toCharArray(),
                                    Optional.of(kit.repoId()),
                                    kit.size())));
            assertFalse(Config.exists(dest));
            var restored = FolderSetup.perform(
                    clean,
                    new FolderSetup.Request(
                            dest,
                            info.providerId(),
                            info.location(),
                            Map.of(),
                            password.toCharArray(),
                            Optional.of(kit.repoId()),
                            kit.size()));
            assertNotEquals(setup.actor(), restored.actor());
            var session = fresh.addRoot(restored.entry());
            session.syncNow();
            assertEquals(-1, Files.mismatch(source.resolve("binary.dat"), dest.resolve("binary.dat")));
            Files.writeString(dest.resolve("after.txt"), "after recovery");
            session.syncNow();
        }
        try (var original =
                Workspace.open(source, password.toCharArray(), io.fginc.syncr.storage.spi.Providers.discover())) {
            new Indexer(original).poll();
            new Applier(original).apply();
            assertEquals("after recovery", Files.readString(source.resolve("after.txt")));
        }
    }
}
