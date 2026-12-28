package io.fginc.syncr.cli;

import io.fginc.syncr.engine.Roots;
import io.fginc.syncr.engine.SecretPlacement;
import java.io.Console;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Reads the repository passphrase without ever taking it from an argument:
 * from a file the user names (for scripts and tests) or from the console. A
 * file in a synchronized folder is refused, unless the daemon already uses it.
 */
final class Passphrase {

    private Passphrase() {}

    static char[] read(Optional<Path> file, String prompt) throws IOException {
        if (file.isPresent()) {
            SecretPlacement.requireReadable(Roots.configDirectory(), SecretPlacement.named(file.get(), null));
            return io.fginc.syncr.engine.PassphraseFiles.read(file.get());
        }
        Console console = System.console();
        if (console == null) {
            throw new IllegalStateException("no console to prompt for the passphrase; use --passphrase-file");
        }
        char[] passphrase = console.readPassword("%s: ", prompt);
        if (passphrase == null || passphrase.length == 0) {
            throw new IllegalStateException("empty passphrase");
        }
        return passphrase;
    }
}
