package io.fginc.syncr.cli;

import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.ServerTrust;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.Console;
import java.io.PrintWriter;
import java.util.Locale;
import java.util.Optional;
import picocli.CommandLine.Model.CommandSpec;

/**
 * The first connection to a server this machine has never seen, on a terminal.
 *
 * <p>A backend that pins its server's identity refuses an unknown one outright,
 * which is right and also a dead end for someone who has just typed the address
 * in: the way out is a fingerprint they can check. So the command asks, once,
 * before it opens anything — and only ever about a key that is genuinely new.
 * A server that is already known, a backend that pins nothing, and a terminal
 * nobody is watching all fall straight through to the behaviour that was there
 * before this existed.
 */
final class Trust {

    private Trust() {}

    /**
     * Settles the host key before a workspace is opened.
     *
     * @param accept the {@code --trust-host-key} flag: yes without asking, for a script that has
     *     no one to ask. It still refuses a server that is known with a different key.
     * @return an exit code when the command must stop, empty when it should carry on
     */
    static Optional<Integer> settle(CommandSpec spec, String command, Backends.Target target, boolean accept) {
        Object factory = Providers.discover().factory(target.providerId()).orElse(null);
        if (!(factory instanceof ServerTrust pinning)) {
            return Optional.empty();
        }
        PrintWriter out = spec.commandLine().getOut();
        PrintWriter err = spec.commandLine().getErr();
        Console console = System.console();
        if (!accept && console == null) {
            // Nobody to ask. The open that follows fails with the refusal it always did; saying so
            // here as well would be noise on every scripted run that is perfectly fine.
            return Optional.empty();
        }
        ServerTrust.Offer offer;
        try {
            offer = pinning.probe(target.config());
        } catch (StorageException unreachable) {
            // Whether the server is down or the address is wrong, opening it says so better than a
            // question about a key nobody has seen.
            return Optional.empty();
        }
        String where = offer.host() + ":" + offer.port();
        switch (offer.status()) {
            case TRUSTED -> {
                return Optional.empty();
            }
            case CONFLICT -> {
                err.println(command + ": " + where + " offers " + offer.keyType() + " " + offer.fingerprint());
                err.println("  but " + offer.store() + " already records " + String.join(", ", offer.alreadyTrusted())
                        + " for it.");
                err.println("  Either that server changed its key or this is a different server.");
                err.println("  Nothing was changed. Ask whoever runs it, then edit that file by hand.");
                return Optional.of(Exit.FAILURE);
            }
            case UNKNOWN -> {
                if (!accept && !asks(console, out, offer, where)) {
                    err.println(command + ": " + where + " was not trusted; nothing was changed");
                    return Optional.of(Exit.FAILURE);
                }
                ServerTrust.Offer written = pinning.trust(target.config(), offer.fingerprint());
                out.printf(
                        "trusted %s %s for %s; recorded in %s%n",
                        written.keyType(), written.fingerprint(), where, written.store());
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /** The question, with the fingerprint set out so it can be read against another one. */
    private static boolean asks(Console console, PrintWriter out, ServerTrust.Offer offer, String where) {
        out.printf("%s is not in %s.%n", where, offer.store());
        out.printf("It offers a %s host key:%n", offer.keyType());
        out.printf("  %s%n", offer.fingerprint());
        if (!offer.alreadyTrusted().isEmpty()) {
            out.printf("That file already records %s for this server.%n", String.join(", ", offer.alreadyTrusted()));
        }
        out.println("Compare it with the fingerprint the server's operator gives you; on the server,");
        out.println("  ssh-keygen -lf /etc/ssh/ssh_host_*_key.pub");
        out.println("prints it. Accepting means this key is this server from now on, and the password");
        out.println("or key you authenticate with is offered to whoever holds it.");
        out.flush();
        String answer = console.readLine("Trust this host key? [y/N] ");
        return answer != null && answer.trim().toLowerCase(Locale.ROOT).matches("y|yes");
    }
}
