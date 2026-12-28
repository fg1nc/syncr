package io.fginc.syncr.engine.peer;

import io.fginc.syncr.crypto.SecretBytes;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Finding a syncr device, and saying what this one is offering. Discovery carries the invite that
 * {@code peer share} prints and nothing else: a device that learns an address here still has to
 * present the pinned fingerprint, still has to be approved by the owner, and still needs the
 * passphrase to unlock anything.
 *
 * <p>Two networks need two send paths. On a local link a probe goes to a multicast group and every
 * reply is <em>unicast</em> back to whoever asked, so an offer's label reaches the device that
 * asked for it rather than the whole link. A tailnet has no broadcast domain at all, so there the
 * same probe is sent to each enumerated node in turn. The responder does not know the difference;
 * it answers whatever arrives.
 *
 * <p>The address in an answer is chosen per asker. A listener bound to a wildcard says where to
 * accept, never where to dial, so an invite built from it would send the other device nowhere.
 * Asking the routing table which local address reaches this particular asker gives the LAN address
 * to a device on the LAN and the tailnet address to a device on the tailnet, which is exactly the
 * distinction a person would otherwise have to make by hand.
 */
public final class Discovery implements AutoCloseable {
    /** Builds the invite for one offered root, for a device that would dial {@code local}. */
    @FunctionalInterface
    public interface InviteSource {
        String inviteFrom(InetAddress local);
    }

    /**
     * An armed offer: a label, the key and salt its invite is sealed under, the invite to build
     * for whoever asks, and the moment it stops. The key is derived once, here, because deriving
     * it per datagram would let anyone on the network spend this machine's CPU by asking.
     */
    private record Armed(String label, byte[] salt, SecretBytes key, InviteSource invite, long expiresAt) {}

    /**
     * One folder a device was offering when it answered: a label anyone can read, and an invite
     * only the repository's passphrase opens. {@link #open} turns the second into a string worth
     * acting on.
     */
    public record Offered(String label, byte[] salt, byte[] sealed) {}

    /**
     * A device that answered, with whatever it was offering at the time. The pairing address is
     * present only while that device is holding a window open, and is where an introduction goes.
     */
    public record Found(
            String deviceId,
            String label,
            InetSocketAddress endpoint,
            Optional<InetSocketAddress> pairing,
            String route,
            List<Offered> offers) {}

    public record Settings(int port, String group, String group6, String label, boolean tailscale, List<String> hosts) {
        public Settings {
            if (port <= 0 || port > 0xFFFF) throw new IllegalArgumentException("a discovery port is 1 to 65535");
            hosts = List.copyOf(hosts);
        }
    }

    /** A responder answers one source this often at most, so a probe flood cannot be amplified. */
    private static final Duration REPLY_INTERVAL = Duration.ofSeconds(1);

    private static final int RECEIVE_BUFFER = DiscoveryWire.MAX_DATAGRAM;

    /** A browse asks this many addresses at most, so a large tailnet stays a bounded question. */
    static final int MAX_TARGETS = 256;

    /**
     * How many offers one browse will try to open. Opening costs a 64 MiB key derivation, and what
     * answers a probe is whatever is on the network: without this, a device announcing its maximum
     * eight offers with eight different salts would turn every browse of ours into seconds of work
     * it chose for us. The offers past the budget are listed, not opened.
     */
    public static final int MAX_UNSEAL_ATTEMPTS = 8;

    private final Settings settings;
    private final String deviceId;
    private final int peerPort;
    private final java.util.function.IntSupplier pairingPort;
    private final Map<String, Armed> offers = new ConcurrentHashMap<>();
    private final Map<InetAddress, Long> lastReply = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final SecureRandom random = new SecureRandom();

    private MulticastSocket responder;
    private Thread thread;

    public Discovery(Settings settings, String deviceId, int peerPort) {
        this(settings, deviceId, peerPort, () -> 0);
    }

    public Discovery(Settings settings, String deviceId, int peerPort, java.util.function.IntSupplier pairingPort) {
        this.settings = settings;
        this.deviceId = deviceId;
        this.peerPort = peerPort;
        this.pairingPort = pairingPort;
    }

    /**
     * Starts answering probes. Binding the wildcard address covers every interface, which is what
     * makes one responder serve both the local link and a tailnet; joining the multicast group is
     * what makes the link half work at all, and a network stack that refuses the join leaves the
     * unicast half running rather than failing the daemon.
     */
    public synchronized void start() throws IOException {
        if (running.get()) return;
        MulticastSocket socket = new MulticastSocket(settings.port());
        socket.setSoTimeout((int) Duration.ofSeconds(1).toMillis());
        joinGroups(socket);
        responder = socket;
        running.set(true);
        thread = new Thread(this::answer, "syncr-discovery");
        thread.setDaemon(true);
        thread.start();
    }

    private void joinGroups(MulticastSocket socket) {
        for (NetworkInterface nif : usableInterfaces()) {
            for (String group : List.of(settings.group(), settings.group6())) {
                try {
                    socket.joinGroup(new InetSocketAddress(InetAddress.getByName(group), settings.port()), nif);
                } catch (IOException | RuntimeException unsupported) {
                    // An interface that cannot carry this group is normal: a tunnel, a bridge with
                    // multicast disabled, or IPv6 turned off. The unicast half still answers there.
                }
            }
        }
    }

    private void answer() {
        byte[] buffer = new byte[RECEIVE_BUFFER];
        while (running.get()) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                responder.receive(packet);
            } catch (SocketTimeoutException quiet) {
                continue;
            } catch (IOException closed) {
                if (running.get()) continue;
                return;
            }
            Optional<DiscoveryWire.Probe> probe = DiscoveryWire.probe(packet.getData(), packet.getLength());
            if (probe.isEmpty() || probe.orElseThrow().deviceId().equals(deviceId)) continue;
            if (!admit(packet.getAddress())) continue;
            try {
                byte[] reply = DiscoveryWire.encode(
                        announcementFor(probe.orElseThrow().nonce(), localAddressFor(packet.getAddress())));
                responder.send(new DatagramPacket(reply, reply.length, packet.getAddress(), packet.getPort()));
            } catch (IOException | RuntimeException unreachable) {
                // An asker that has gone away is not a fault; the next probe will find us.
            }
        }
    }

    /**
     * One reply per source per second. A probe is 59 bytes and an answer carrying offers can reach
     * a kilobyte, which would make an unarmed responder a small reflector for a spoofed source;
     * the rate limit bounds that to the size of one datagram a second.
     */
    private boolean admit(InetAddress source) {
        long now = System.nanoTime();
        Long previous = lastReply.get(source);
        if (previous != null && now - previous < REPLY_INTERVAL.toNanos()) return false;
        if (lastReply.size() > 4096) lastReply.clear();
        lastReply.put(source, now);
        return true;
    }

    private DiscoveryWire.Announcement announcementFor(byte[] nonce, InetAddress local) {
        List<DiscoveryWire.Offer> current = new ArrayList<>();
        long now = System.nanoTime();
        for (Armed armed : offers.values()) {
            if (armed.expiresAt() <= now) continue;
            try {
                current.add(new DiscoveryWire.Offer(
                        armed.label(),
                        armed.salt(),
                        OfferSeal.seal(
                                armed.key(),
                                deviceId,
                                armed.label(),
                                armed.invite().inviteFrom(local),
                                random::nextBytes)));
            } catch (RuntimeException unavailable) {
                // A root that cannot produce an invite right now is simply not offered.
            }
        }
        return new DiscoveryWire.Announcement(
                deviceId, nonce, peerPort, pairingPort.getAsInt(), settings.label(), current);
    }

    /**
     * The local address that reaches this asker, from the routing table rather than from a guess. A
     * connected datagram socket sends nothing: it only asks the kernel which source address it
     * would use, which is the same question the invite needs answered.
     */
    private InetAddress localAddressFor(InetAddress asker) {
        try (DatagramSocket probe = new DatagramSocket()) {
            probe.connect(asker, peerPort == 0 ? settings.port() : peerPort);
            InetAddress local = probe.getLocalAddress();
            if (local != null && !local.isAnyLocalAddress()) return local;
        } catch (SocketException | UncheckedIOException noRoute) {
            // Fall through: an address the asker supplied is better than nothing.
        }
        return asker;
    }

    /**
     * Arms an offer for one root, sealed under {@code passphrase}. It is not configuration: it
     * expires, and a restart forgets it.
     */
    public void offer(String root, String label, Duration duration, char[] passphrase, InviteSource invite) {
        if (duration.isNegative() || duration.isZero()) throw new IllegalArgumentException("an offer needs a duration");
        byte[] salt = OfferSeal.salt(random::nextBytes);
        SecretBytes key = OfferSeal.key(passphrase, salt);
        Armed previous = offers.put(root, new Armed(label, salt, key, invite, System.nanoTime() + duration.toNanos()));
        if (previous != null) previous.key().close();
    }

    /**
     * The invite inside an offer, if this is the repository's passphrase. A wrong one is an empty
     * answer: on a network anybody can announce anything, so an offer that does not open is an
     * ordinary outcome rather than a failure to report.
     */
    public static Optional<String> open(Found device, Offered offer, char[] passphrase) {
        try (SecretBytes key = OfferSeal.key(passphrase, offer.salt())) {
            return OfferSeal.open(key, device.deviceId(), offer.label(), offer.sealed());
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
    }

    public boolean revoke(String root) {
        Armed removed = offers.remove(root);
        if (removed != null) removed.key().close();
        return removed != null;
    }

    /** Armed offers and what is left of them, newest expiry last. */
    public List<Map.Entry<String, Duration>> armed() {
        long now = System.nanoTime();
        offers.entrySet().removeIf(e -> e.getValue().expiresAt() <= now);
        List<Map.Entry<String, Duration>> out = new ArrayList<>();
        for (var entry : offers.entrySet()) {
            out.add(Map.entry(
                    entry.getKey() + " (" + entry.getValue().label() + ")",
                    Duration.ofNanos(entry.getValue().expiresAt() - now)));
        }
        out.sort(Comparator.comparing(Map.Entry::getValue));
        return out;
    }

    public boolean running() {
        return running.get();
    }

    /**
     * Asks who is here and collects what answers for the whole window. The probe goes to the
     * multicast group for the local link and, one datagram each, to every address enumerated for a
     * tailnet or configured by hand.
     *
     * <p>A machine on both networks answers both probes, from two different addresses, so answers
     * are merged per device rather than raced: the route is chosen by rank and the others are
     * reported alongside it. Taking whichever datagram arrived first would make the address in an
     * invite depend on the weather.
     */
    public List<Found> browse(Duration window) throws IOException {
        byte[] nonce = new byte[DiscoveryWire.NONCE_BYTES];
        random.nextBytes(nonce);
        byte[] probe = DiscoveryWire.encode(new DiscoveryWire.Probe(deviceId, nonce));
        Map<String, List<Found>> answers = new LinkedHashMap<>();
        try (MulticastSocket socket = new MulticastSocket()) {
            socket.setSoTimeout(200);
            socket.setTimeToLive(1);
            for (InetSocketAddress target : targets()) {
                try {
                    socket.send(new DatagramPacket(probe, probe.length, target));
                } catch (IOException unreachable) {
                    // A node that is off, refused by an ACL or on a network this host cannot
                    // reach is a device that did not answer, not a browse that failed.
                }
            }
            long deadline = System.nanoTime() + window.toNanos();
            byte[] buffer = new byte[RECEIVE_BUFFER];
            while (System.nanoTime() < deadline) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException quiet) {
                    continue;
                }
                DiscoveryWire.announcement(packet.getData(), packet.getLength())
                        .filter(a -> java.security.MessageDigest.isEqual(a.nonce(), nonce))
                        .filter(a -> !a.deviceId().equals(deviceId))
                        .ifPresent(a -> answers.computeIfAbsent(a.deviceId(), key -> new ArrayList<>())
                                .add(new Found(
                                        a.deviceId(),
                                        a.label(),
                                        new InetSocketAddress(packet.getAddress(), a.port()),
                                        a.pairing() == 0
                                                ? Optional.empty()
                                                : Optional.of(new InetSocketAddress(packet.getAddress(), a.pairing())),
                                        route(packet.getAddress()),
                                        a.offers().stream()
                                                .map(o -> new Offered(o.label(), o.salt(), o.sealed()))
                                                .toList())));
            }
        }
        List<Found> merged = new ArrayList<>();
        for (List<Found> device : answers.values()) {
            merged.add(best(device));
        }
        return List.copyOf(merged);
    }

    /**
     * One entry per device: the answer on the best route, named with every route it answered on.
     * A local link is preferred over a tailnet because it is the shorter path and the one that
     * survives the tunnel being down, and both are preferred over an address we can only say we
     * dialled.
     */
    private static Found best(List<Found> answers) {
        Found chosen = answers.stream()
                .min(Comparator.comparingInt(found -> rank(found.route())))
                .orElseThrow();
        List<String> routes = new ArrayList<>();
        routes.add(chosen.route());
        answers.stream()
                .map(Found::route)
                .filter(route -> !routes.contains(route))
                .sorted()
                .forEach(routes::add);
        return new Found(
                chosen.deviceId(),
                chosen.label(),
                chosen.endpoint(),
                chosen.pairing(),
                String.join("+", routes),
                chosen.offers());
    }

    private static int rank(String route) {
        return switch (route) {
            case "lan" -> 0;
            case "tailnet" -> 1;
            case "local" -> 2;
            default -> 3;
        };
    }

    /**
     * One device per line, its offers indented under it. The daemon and the terminal print the
     * same thing because a browse without a daemon has to look like a browse with one.
     */
    public static List<String> lines(List<Found> found) {
        return lines(found, null);
    }

    /**
     * The same, with the offers this passphrase opens rendered as invites. An offer that does not
     * open reads as locked rather than as an error: on a shared network, most of what answers will
     * belong to somebody else.
     */
    public static List<String> lines(List<Found> found, char[] passphrase) {
        return lines(found, passphrase, MAX_UNSEAL_ATTEMPTS);
    }

    static List<String> lines(List<Found> found, char[] passphrase, int attempts) {
        List<String> out = new ArrayList<>();
        int budget = attempts;
        for (Found device : found) {
            out.add("device=" + device.deviceId() + " label=" + device.label() + " address="
                    + address(device.endpoint()) + " via=" + device.route()
                    + device.pairing().map(p -> " pairing=" + address(p)).orElse(""));
            for (Offered offer : device.offers()) {
                if (passphrase == null) {
                    out.add("  offer=" + offer.label() + " sealed");
                    continue;
                }
                if (budget == 0) {
                    out.add("  offer=" + offer.label() + " sealed (not opened: too many offers answered)");
                    continue;
                }
                budget--;
                Optional<String> invite = open(device, offer, passphrase);
                out.add("  offer=" + offer.label()
                        + invite.map(text -> " invite=" + text).orElse(" sealed (this passphrase does not open it)"));
            }
        }
        if (out.isEmpty()) out.add("no device answered");
        return out;
    }

    private static String address(InetSocketAddress endpoint) {
        String host = endpoint.getAddress().getHostAddress();
        int scope = host.indexOf('%');
        if (scope >= 0) host = host.substring(0, scope);
        return (endpoint.getAddress() instanceof java.net.Inet6Address ? "[" + host + "]" : host) + ":"
                + endpoint.getPort();
    }

    /** Where a probe is sent: the two groups for the local link, then every enumerated node. */
    private List<InetSocketAddress> targets() {
        List<InetSocketAddress> targets = new ArrayList<>();
        for (String group : List.of(settings.group(), settings.group6())) {
            try {
                targets.add(new InetSocketAddress(InetAddress.getByName(group), settings.port()));
            } catch (UnknownHostException malformed) {
                // A group that does not parse is configuration to fix, not a browse to abandon.
            }
        }
        // This host's own addresses are deliberately not filtered out. Two daemons on one
        // machine are a real topology, and the answer to a probe we sent ourselves is discarded
        // by device id anyway; one wasted datagram is cheaper than a rule that hides a neighbour.
        Set<InetAddress> unicast = new java.util.LinkedHashSet<>();
        if (settings.tailscale()) unicast.addAll(TailnetNodes.addresses());
        for (String host : settings.hosts()) {
            try {
                unicast.addAll(List.of(InetAddress.getAllByName(host.trim())));
            } catch (UnknownHostException unknown) {
                // A name that does not resolve is a node that did not answer.
            }
        }
        for (InetAddress address : unicast) {
            if (targets.size() >= MAX_TARGETS) break;
            targets.add(new InetSocketAddress(address, settings.port()));
        }
        return targets;
    }

    private static String route(InetAddress from) {
        if (TailnetNodes.isTailnetAddress(from)) return "tailnet";
        if (from.isLoopbackAddress()) return "local";
        return from.isLinkLocalAddress() || from.isSiteLocalAddress() ? "lan" : "unicast";
    }

    private static Collection<NetworkInterface> usableInterfaces() {
        List<NetworkInterface> out = new ArrayList<>();
        try {
            for (NetworkInterface nif : java.util.Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (nif.isUp() && !nif.isLoopback()) out.add(nif);
            }
        } catch (SocketException none) {
            // A host with no usable interface discovers nothing, which is the honest answer.
        }
        return out;
    }

    @Override
    public synchronized void close() {
        running.set(false);
        if (responder != null) responder.close();
        responder = null;
        offers.values().forEach(armed -> armed.key().close());
        offers.clear();
    }
}
