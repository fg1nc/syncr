package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

/**
 * {@code --json} is documented as "the same content for a script". A script
 * parses stdout, so stdout has to be a document in every state this command
 * can be in — including the state a script most needs to detect.
 */
class StatusJsonTest {

    @TempDir
    Path directory;

    private record Run(int exit, String out, String err) {}

    private Run status(String... arguments) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        // A configuration directory of its own: this must answer for a daemon
        // that is not running, and the developer's own may well be.
        String previous = System.getProperty("syncr.config");
        System.setProperty("syncr.config", directory.resolve("config").toString());
        try {
            CommandLine cli =
                    SyncrCli.commandLine().setOut(new PrintWriter(out)).setErr(new PrintWriter(err));
            int exit = cli.execute(arguments);
            return new Run(exit, out.toString(), err.toString());
        } finally {
            if (previous == null) {
                System.clearProperty("syncr.config");
            } else {
                System.setProperty("syncr.config", previous);
            }
        }
    }

    @Test
    void withNoDaemonTheAnswerIsStillADocument() {
        Run run = status("status", "--json");
        // The shape `syncr peer status --json` already answers with, so one
        // script can read both the same way.
        assertEquals("{\"daemon\":false}", run.out().trim(), run.err());
        // Still a failure for the shell: a stopped daemon is an answer to the
        // question and not a successful status.
        assertEquals(Exit.FAILURE, run.exit(), run.err());
    }

    @Test
    void theSentenceForAPersonGoesToStderr() {
        Run run = status("status", "--json");
        // stdout stays parseable precisely because the prose is not on it.
        assertTrue(run.err().contains("no daemon is running"), run.err());
        assertFalse(run.out().contains("no daemon is running"), run.out());
    }

    @Test
    void withNoDaemonTheProseFormIsUnchanged() {
        Run run = status("status");
        assertTrue(run.err().contains("no daemon is running"), run.err());
        assertEquals("", run.out().trim(), run.out());
        assertEquals(Exit.FAILURE, run.exit());
    }
}
