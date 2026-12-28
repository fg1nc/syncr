package io.fginc.syncr.engine;

import io.fginc.syncr.engine.peer.PeerEnrollment;
import io.fginc.syncr.engine.peer.PeerIdentity;
import io.fginc.syncr.engine.peer.PeerPairing;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The first two steps of taking up a discovered offer — enrolling this folder and introducing this
 * device — as one act, for a caller that has no terminal to run three commands in.
 *
 * <p>The terminal keeps {@code peer enroll}, {@code peer introduce} and {@code peer join} apart
 * because each is resumable by hand and two of them deliberately need no daemon at all: enrolling
 * writes one descriptor into a folder nobody is hosting, and introducing opens no repository. A
 * form submitted once has neither of those properties. Half an adoption — enrolled but never
 * introduced — is a state a page cannot show, name or clean up, so the page either lands both
 * steps or leaves nothing it has to explain.
 *
 * <p>What is deliberately <em>not</em> folded in is the join. Between the introduction and the
 * join sits the owner of the other device comparing {@link Introduced#device()} against what their
 * own screen shows and approving it, and that comparison is the approval. Running the join here
 * would turn it into a spinner.
 *
 * <p>This is a plain static helper rather than a method on the daemon because none of it touches
 * the daemon's hosted roots: it needs the device identity, the configuration directory and a
 * socket. The daemon supplies the first two and nothing else.
 */
public final class PeerAdoption {

    /**
     * How an introduction ended, which the joining screen has to tell apart. "Nobody answered" and
     * "somebody answered and said no" look identical in a progress bar and mean opposite things:
     * the first is worth retrying in ten seconds, the second never is.
     */
    public enum Outcome {
        /** Introduced; the other device now shows this fingerprint and its owner has to approve it. */
        WAITING,
        /** Nothing answered at the pairing address: the window has closed, or the device has gone. */
        OFFLINE,
        /** Something answered and rejected the introduction; the identity or the protocol did not match. */
        REFUSED
    }

    /**
     * The result of an adoption's first half. {@code device} is this device's own fingerprint,
     * which is exactly what the other device's pending list is about to show, so the two screens
     * are comparing one value rather than two representations of it.
     */
    public record Introduced(
            Outcome outcome, Path folder, String device, String actor, String peerDevice, String detail) {}

    private PeerAdoption() {}

    /**
     * Enrolls {@code folder} against the invite that came out of a discovered offer, then
     * introduces this device at {@code pairing}.
     *
     * <p>The pairing address comes from the announcement rather than from the invite. They are two
     * different doors: the invite carries the peer listener, which is where the session goes once
     * the device is approved, while a pairing window is a separate socket opened for the length of
     * the offer. Dialling the first with an introduction meets the certificate pin that pairing
     * exists to get around.
     *
     * <p>An enrollment that is already there is reused rather than refused, because the first
     * attempt may have enrolled and then failed to reach a window that had just closed; asking
     * someone to delete a hidden descriptor before trying again would be the interface admitting
     * it had no idea what it had done.
     */
    public static Introduced introduce(
            Path configDir, Path folder, String invite, String pairing, PeerIdentity identity) throws IOException {
        PeerInvite shared = PeerInvite.decode(invite);
        Path root = folder.toAbsolutePath().normalize();
        if (Config.exists(root)) {
            throw new EngineException(root + " is already a syncr folder; adopt into an empty one");
        }
        InetSocketAddress address = address(pairing);
        Files.createDirectories(root);
        PeerEnrollment enrollment = enroll(root, shared);
        var open = enrollment.open();
        try {
            PeerPairing.introduce(address, identity, shared.deviceId(), open.repoId(), open.actorId());
        } catch (java.net.SocketTimeoutException
                | java.net.ConnectException
                | java.net.NoRouteToHostException
                | java.net.UnknownHostException unreachable) {
            // Nothing was reached. A refused connection is in here on purpose: a pairing socket
            // that is not listening is a window that has closed, which is the same thing to the
            // person looking at the screen as a device that has gone to sleep.
            return new Introduced(
                    Outcome.OFFLINE,
                    enrollment.root(),
                    identity.deviceId(),
                    open.actorId(),
                    shared.deviceId(),
                    "nothing answered at " + pairing + "; the sharing device's window has closed or it is offline");
        } catch (IOException | RuntimeException refused) {
            // Something answered and would not have us: a fingerprint that is not the one the
            // offer named, a window already spent, or a socket that does not speak pairing at all.
            return new Introduced(
                    Outcome.REFUSED,
                    enrollment.root(),
                    identity.deviceId(),
                    open.actorId(),
                    shared.deviceId(),
                    "the sharing device refused the introduction ("
                            + (refused.getMessage() == null ? refused.toString() : refused.getMessage()) + ")");
        }
        return new Introduced(
                Outcome.WAITING,
                enrollment.root(),
                identity.deviceId(),
                open.actorId(),
                shared.deviceId(),
                "introduced; waiting for the sharing device to approve this fingerprint");
    }

    private static PeerEnrollment enroll(Path root, PeerInvite shared) throws IOException {
        if (Files.isRegularFile(Config.stateDirectory(root).resolve("peer-enrollment.json"))) {
            if (!PeerEnrollment.matches(root, shared)) {
                throw new EngineException("The saved enrollment differs from this invite. Use a new empty folder.");
            }
            return PeerEnrollment.load(root);
        }
        return PeerEnrollment.create(
                root, shared.repoId(), shared.objectSize(), shared.epoch(), shared.bootstrapHash());
    }

    /** {@code host:port} or {@code [ipv6]:port}, the one form every peer address takes. */
    private static InetSocketAddress address(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("a pairing address is required; the offer did not publish one");
        }
        String text = value.trim();
        String host;
        String port;
        if (text.startsWith("[")) {
            int close = text.indexOf(']');
            if (close < 0 || close + 2 > text.length() || text.charAt(close + 1) != ':') {
                throw new IllegalArgumentException("an address is host:port or [ipv6]:port");
            }
            host = text.substring(1, close);
            port = text.substring(close + 2);
        } else {
            int colon = text.lastIndexOf(':');
            if (colon <= 0 || colon == text.length() - 1 || text.indexOf(':') != colon) {
                throw new IllegalArgumentException("an address is host:port or [ipv6]:port");
            }
            host = text.substring(0, colon);
            port = text.substring(colon + 1);
        }
        int number;
        try {
            number = Integer.parseInt(port);
        } catch (NumberFormatException notANumber) {
            throw new IllegalArgumentException("an address needs a port from 1 to 65535");
        }
        if (host.isBlank() || number < 1 || number > 65_535) {
            throw new IllegalArgumentException("an address needs a port from 1 to 65535");
        }
        return new InetSocketAddress(host, number);
    }
}
