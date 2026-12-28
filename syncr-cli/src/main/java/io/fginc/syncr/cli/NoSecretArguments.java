package io.fginc.syncr.cli;

import picocli.CommandLine.Option;

/**
 * Refuses secrets on the command line. The options exist only so that
 * {@code --passphrase} or {@code --secret} produce a clear refusal instead of
 * an "unknown option" message that would echo the value. Real secrets are read
 * from the console by the command itself when its milestone ships; nothing is
 * read at parse time, so the parser never blocks on stdin.
 */
final class NoSecretArguments {

    static final String MESSAGE =
            "secrets are prompted for, never accepted as arguments; remove --passphrase/--secret/--password from the command line (provider credentials go in --credentials-file)";

    @Option(
            names = {"-p", "--passphrase"},
            hidden = true,
            arity = "0..1",
            fallbackValue = "")
    String passphrase;

    @Option(
            names = {"-s", "--secret"},
            hidden = true,
            arity = "0..1",
            fallbackValue = "")
    String secret;

    @Option(
            names = {"--password"},
            hidden = true,
            arity = "0..1",
            fallbackValue = "")
    String password;

    boolean rejected() {
        return passphrase != null || secret != null || password != null;
    }
}
