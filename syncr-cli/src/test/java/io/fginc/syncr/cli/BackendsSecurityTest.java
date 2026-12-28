package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

class BackendsSecurityTest {

    @TempDir
    Path directory;

    @Test
    void plainFtpRequiresConsentLocallyEvenForAnInvite() throws IOException {
        var t = Backends.target("ftp", "ftp://user@example.com/notes", null, null, null);
        assertFalse(t.config().containsKey("allowInsecure"));
        assertThrows(IllegalArgumentException.class, () -> Backends.requireTransportConsent(t, false));
        var allowed = Backends.requireTransportConsent(t, true);
        assertEquals("true", allowed.config().get("allowInsecure"));
        assertThrows(IllegalArgumentException.class, () -> Backends.requireTransportConsent(allowed, false));
        for (String[] args : new String[][] {
            {"init", "folder", "--backend", "ftp", "--location", "ftp://user@example.com/notes"},
            {
                "connect",
                "folder",
                "--backend",
                "ftp",
                "--location",
                "ftp://user@example.com/notes",
                "--repository",
                "demo"
            }
        }) {
            var errors = new StringWriter();
            assertEquals(
                    Exit.USAGE,
                    SyncrCli.commandLine().setErr(new PrintWriter(errors)).execute(args));
            org.junit.jupiter.api.Assertions.assertTrue(errors.toString().contains("--allow-insecure-ftp"));
        }
    }

    @Test
    void malformedLocationsNeverEchoUserInfoPasswordsThroughCliErrors() {
        for (String backend : List.of("sftp", "ftp", "ftps", "webdav")) {
            String scheme = backend.equals("webdav") ? "https" : backend;
            for (String location : List.of(
                    scheme + "://user:DO_NOT_ECHO_SECRET@host/bad path", scheme + "://user:DO_NOT_ECHO_SECRET@/path")) {
                StringWriter out = new StringWriter();
                StringWriter err = new StringWriter();
                CommandLine cli =
                        SyncrCli.commandLine().setOut(new PrintWriter(out)).setErr(new PrintWriter(err));
                int exit = cli.execute(
                        "init", directory.resolve("root").toString(), "--backend", backend, "--location", location);
                assertEquals(Exit.USAGE, exit, err.toString());
                assertFalse(out.toString().contains("DO_NOT_ECHO_SECRET"));
                assertFalse(err.toString().contains("DO_NOT_ECHO_SECRET"));
            }
        }
    }

    @Test
    void rejectedLocationsHaveNoSecretBearingCause() throws IOException {
        for (String backend : List.of("sftp", "ftp", "ftps", "webdav", "dropbox")) {
            IllegalArgumentException error = assertThrows(
                    IllegalArgumentException.class,
                    () -> Backends.target(backend, "https://user:DO_NOT_ECHO_SECRET@/bad path", null, null, null));
            StringWriter stack = new StringWriter();
            error.printStackTrace(new PrintWriter(stack));
            assertFalse(stack.toString().contains("DO_NOT_ECHO_SECRET"));
        }
    }
}
