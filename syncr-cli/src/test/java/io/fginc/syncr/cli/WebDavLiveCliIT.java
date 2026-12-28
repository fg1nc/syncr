package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.storage.webdav.LiveWebDavServers;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import picocli.CommandLine;

/**
 * Two-client sync over Nextcloud and Apache httpd mod_dav. Off unless
 * {@code SYNCR_LIVE_WEBDAV=1} and {@code docker/compose.yaml} is up.
 */
@Tag("live")
@EnabledIfEnvironmentVariable(named = LiveWebDavServers.ENV, matches = "1")
class WebDavLiveCliIT {

    record Result(int exit, String out, String err) {}

    private static Result run(String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = SyncrCli.commandLine().setOut(new PrintWriter(out)).setErr(new PrintWriter(err));
        return new Result(cli.execute(args), out.toString(), err.toString());
    }

    @BeforeAll
    static void waitForServers() {
        LiveWebDavServers.waitUntilReady(LiveWebDavServers.Server.NEXTCLOUD);
        LiveWebDavServers.waitUntilReady(LiveWebDavServers.Server.APACHE);
    }

    @ParameterizedTest
    @EnumSource(LiveWebDavServers.Server.class)
    void twoFoldersSynchronize(LiveWebDavServers.Server server, @TempDir Path dir) throws Exception {
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Files.writeString(a.resolve("hello.txt"), "over " + server.name());
        Path pass = dir.resolve("pass.txt");
        Files.writeString(pass, "demo passphrase\n");
        Path creds = dir.resolve("creds.properties");
        Files.writeString(creds, "password=" + LiveWebDavServers.PASSWORD + "\n");
        String location = LiveWebDavServers.location(server, LiveWebDavServers.uniqueRepo("cli"));

        Result init = run(
                "init",
                a.toString(),
                "--backend",
                "webdav",
                "--location",
                location,
                "--credentials-file",
                creds.toString(),
                "--passphrase-file",
                pass.toString(),
                "--object-size",
                "262144");
        assertEquals(Exit.OK, init.exit(), init.err());
        String repoId = init.out().replaceAll("(?s).*initialized repository (\\S+).*", "$1");
        String persisted = Files.readString(a.resolve(".syncr/config.properties"));
        assertTrue(persisted.contains("provider.url="), persisted);
        assertTrue(!persisted.contains("password"), "no secret is persisted: " + persisted);

        Result sync = run(
                "sync",
                "--folder",
                a.toString(),
                "--passphrase-file",
                pass.toString(),
                "--credentials-file",
                creds.toString());
        assertEquals(Exit.OK, sync.exit(), sync.err());
        assertTrue(sync.out().startsWith("PUBLISHED: commit 1, 1 files"), sync.out());

        Result connect = run(
                "connect",
                b.toString(),
                "--backend",
                "webdav",
                "--location",
                location,
                "--credentials-file",
                creds.toString(),
                "--repository",
                repoId,
                "--passphrase-file",
                pass.toString());
        assertEquals(Exit.OK, connect.exit(), connect.err());
        Result syncB = run(
                "sync",
                "--folder",
                b.toString(),
                "--passphrase-file",
                pass.toString(),
                "--credentials-file",
                creds.toString());
        assertEquals(Exit.OK, syncB.exit(), syncB.err());
        assertEquals("over " + server.name(), Files.readString(b.resolve("hello.txt")));
        Result verify = run(
                "verify",
                "--folder",
                b.toString(),
                "--passphrase-file",
                pass.toString(),
                "--credentials-file",
                creds.toString());
        assertEquals(Exit.OK, verify.exit(), verify.err());
    }
}
