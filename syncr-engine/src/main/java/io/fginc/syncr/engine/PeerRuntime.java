package io.fginc.syncr.engine;

import io.fginc.syncr.engine.peer.PeerEndpoint;
import io.fginc.syncr.engine.peer.PeerException;
import io.fginc.syncr.engine.peer.PeerIdentity;
import io.fginc.syncr.engine.peer.PeerPairing;
import io.fginc.syncr.engine.peer.PeerSession;
import io.fginc.syncr.engine.peer.PeerTrustStore;
import io.fginc.syncr.engine.peer.RelayCode;
import io.fginc.syncr.engine.peer.RelayConfiguration;
import io.fginc.syncr.engine.peer.RelayCredential;
import io.fginc.syncr.engine.peer.RelayException;
import io.fginc.syncr.engine.peer.RelayRoute;
import io.fginc.syncr.engine.peer.RelayTransport;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/** Daemon-owned listener, dialer and bounded replication scheduler for P2P roots. */
public final class PeerRuntime implements AutoCloseable {
    public record Status(
            java.nio.file.Path root,
            String repoId,
            String deviceId,
            String address,
            String connection,
            // "direct", "relay", or empty when nothing is connected. Deliberately not folded into
            // connection: callers match on that value, and a route is not a connection state.
            String route,
            String error,
            Instant lastConnected,
            Instant lastProgress,
            Instant lastVerified,
            boolean inventoryKnown,
            PeerProgress.Summary progress) {}

    private static final long MIN_RETRY_MILLIS = 1_000;
    private static final long MAX_RETRY_MILLIS = 60_000;
    private volatile PeerConfiguration configuration;
    private final PeerIdentity identity;
    private final PeerTrustStore trust;
    private final PeerEndpoint endpoint;
    private final Map<String, RootSession> roots;
    private final Map<String, State> states = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(
            2, Thread.ofPlatform().daemon().name("syncr-peer-scheduler", 0).factory());
    private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private volatile boolean running = true;

    /**
     * A relay is a fallback, never a preference. Direct costs less, involves nobody else, and is
     * the only route that still works when the relay operator is down, so a peer that ends up on
     * the relay keeps probing direct and moves back as soon as it answers.
     */
    private final RelayConfiguration relays;

    private final java.nio.file.Path configDir;

    private final RelayTransport relayTransport;

    /** How long a peer stays on the relay before trying direct again. */
    private static final long DIRECT_RETRY_MILLIS = 60_000;

    /**
     * A pairing window the daemon holds itself. Pairing used to require the daemon stopped, which
     * makes it impossible from the web interface: the interface only exists while the daemon runs.
     * The daemon can do safely what an outside process cannot, because it owns the runtime the
     * approval affects.
     *
     * <p>It listens on its own ephemeral port rather than sharing the peer endpoint's. The endpoint
     * pins certificates and must keep doing so; a window that borrowed it would have to relax that
     * pin and decide afterwards what the connection was allowed to be. A separate socket cannot
     * reach a repository because nothing is wired to it.
     */
    private final Object pairingLock = new Object();

    private ServerSocket pairingSocket;
    private InetSocketAddress pairingAddress;
    private long pairingClosesAt;
    private final Map<String, PeerPairing.Introduction> introductions = new java.util.LinkedHashMap<>();

    /** An owner cannot compare more fingerprints than this, and a flood must not outlive one. */
    private static final int MAX_INTRODUCTIONS = 16;

    private static final Duration MAX_WINDOW = Duration.ofHours(1);

    /** Opens a pairing window and returns where a joining device should introduce itself. */
    public InetSocketAddress openPairing(Duration window) throws IOException {
        if (window.isNegative() || window.isZero() || window.compareTo(MAX_WINDOW) > 0) {
            throw new IllegalArgumentException("a pairing window must be between 1 second and 1 hour");
        }
        synchronized (pairingLock) {
            closePairingLocked();
            ServerSocket socket = new ServerSocket();
            socket.bind(new InetSocketAddress(configuration.listener().host(), 0), 4);
            pairingSocket = socket;
            pairingAddress = (InetSocketAddress) socket.getLocalSocketAddress();
            pairingClosesAt = System.nanoTime() + window.toNanos();
            workers.submit(() -> acceptIntroductions(socket, window));
            return pairingAddress;
        }
    }

    private void acceptIntroductions(ServerSocket socket, Duration window) {
        long deadline = System.nanoTime() + window.toNanos();
        while (running && System.nanoTime() < deadline && !socket.isClosed()) {
            try {
                Duration left = Duration.ofNanos(Math.max(1, deadline - System.nanoTime()));
                Optional<PeerPairing.Introduction> introduced = PeerPairing.accept(socket, identity, left);
                if (introduced.isEmpty()) break;
                synchronized (pairingLock) {
                    if (introductions.size() < MAX_INTRODUCTIONS) {
                        introductions.put(introduced.orElseThrow().deviceId(), introduced.orElseThrow());
                    }
                }
            } catch (IOException closed) {
                break;
            }
        }
        synchronized (pairingLock) {
            if (pairingSocket == socket) closePairingLocked();
        }
    }

    /** Where a joining device should introduce itself, while a window is open. */
    public Optional<InetSocketAddress> pairingAddress() {
        synchronized (pairingLock) {
            return pairingOpen() ? Optional.of(pairingAddress) : Optional.empty();
        }
    }

    public boolean pairingOpen() {
        synchronized (pairingLock) {
            return pairingSocket != null && !pairingSocket.isClosed() && System.nanoTime() < pairingClosesAt;
        }
    }

    /** Devices that have introduced themselves and are waiting for the owner to compare a fingerprint. */
    public List<PeerPairing.Introduction> pending() {
        synchronized (pairingLock) {
            return List.copyOf(introductions.values());
        }
    }

    public void closePairing() {
        synchronized (pairingLock) {
            closePairingLocked();
        }
    }

    private void closePairingLocked() {
        if (pairingSocket != null) {
            try {
                pairingSocket.close();
            } catch (IOException ignored) {
                // closing a listener nobody is using cannot fail in a way that matters
            }
            pairingSocket = null;
            pairingAddress = null;
        }
    }

    /**
     * Approves a device that introduced itself, from what the daemon already holds. No passphrase is
     * needed: the repository is open, so its identity and actor are known rather than re-derived.
     */
    public synchronized PeerPairing.Introduction approveIntroduced(String deviceId, java.nio.file.Path configDir)
            throws IOException {
        PeerPairing.Introduction introduction;
        synchronized (pairingLock) {
            introduction = introductions.get(deviceId);
        }
        if (introduction == null) throw new IllegalArgumentException("no device introduced itself as " + deviceId);
        RootSession session = roots.get(introduction.repoId());
        if (session == null) {
            throw new IllegalArgumentException("this daemon hosts no repository " + introduction.repoId());
        }
        var open = session.peerRepository().orElseThrow().open();
        trust.approve(
                introduction.deviceId(),
                open.repoId(),
                session.workspace().root(),
                open.actorId(),
                introduction.actor());
        // A grant alone is not an approval the daemon can act on; the peer has to be recorded
        // against the root too, or nothing is hosted for it and the joiner's session just closes.
        PeerConfiguration.load(configDir)
                .withEntry(new PeerConfiguration.Entry(
                        session.workspace().root(),
                        introduction.deviceId(),
                        open.repoId(),
                        introduction.actor(),
                        "",
                        0,
                        true))
                .save(configDir);
        synchronized (pairingLock) {
            introductions.remove(deviceId);
        }
        return introduction;
    }

    public static Optional<PeerRuntime> start(java.nio.file.Path configDir, Collection<RootSession> sessions)
            throws IOException {
        return start(configDir, sessions, null);
    }

    static Optional<PeerRuntime> start(
            java.nio.file.Path configDir, Collection<RootSession> sessions, java.net.ServerSocket reserved)
            throws IOException {
        if (!PeerConfiguration.exists(configDir)) {
            if (reserved != null) throw new IOException("missing peer configuration");
            return Optional.empty();
        }
        return Optional.of(new PeerRuntime(configDir, sessions, reserved));
    }

    private PeerRuntime(java.nio.file.Path configDir, Collection<RootSession> sessions, java.net.ServerSocket reserved)
            throws IOException {
        configuration = PeerConfiguration.load(configDir);
        identity = loadIdentity(configDir);
        trust = new PeerTrustStore(PeerConfiguration.trustDirectory(configDir));
        this.configDir = configDir;
        relays = RelayConfiguration.load(configDir);
        relayTransport = new RelayTransport(identity);
        roots = new LinkedHashMap<>();
        for (RootSession session : sessions) {
            session.peerReplicator()
                    .ifPresent(ignored ->
                            roots.put(session.workspace().config().repoId().hex(), session));
        }
        List<io.fginc.syncr.engine.peer.PeerRepository> repositories = new ArrayList<>();
        for (RootSession session : roots.values()) {
            session.peerRepository().ifPresent(repositories::add);
        }
        PeerEndpoint built = null;
        try {
            built = new PeerEndpoint(identity, trust, repositories);
            endpoint = built;
            endpoint.activeHandler((session, request) -> {
                RootSession root = roots.get(session.peerOpen().repoId());
                if (root == null || root.peerReplicator().isEmpty()) {
                    throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
                }
                return root.peerReplicator().orElseThrow().handler().handle(session, request);
            });
            endpoint.onAccepted(this::accepted);
            if (reserved != null) {
                if (!reserved.getLocalSocketAddress()
                        .equals(address(
                                configuration.listener().host(),
                                configuration.listener().port())))
                    throw new IOException("peer listener configuration changed during reload");
                endpoint.listenBound(reserved);
            } else if (configuration.listener().enabled()) {
                endpoint.listen(address(
                        configuration.listener().host(),
                        configuration.listener().port()));
            }
            for (PeerConfiguration.Entry entry : configuration.entries()) {
                State state = new State(entry, roots.get(entry.repoId()));
                states.put(key(entry.repoId(), entry.deviceId()), state);
            }
        } catch (IOException | RuntimeException e) {
            if (built != null) built.close();
            try {
                trust.close();
            } catch (IOException ignored) {
                e.addSuppressed(ignored);
            }
            throw e;
        }
        scheduler.scheduleWithFixedDelay(this::dialConfiguredPeers, 0, 1, TimeUnit.SECONDS);
    }

    private static PeerIdentity loadIdentity(java.nio.file.Path configDir) throws IOException {
        java.nio.file.Path file = PeerConfiguration.identityFile(configDir);
        if (!java.nio.file.Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("P2P is configured but this device has no identity; run 'syncr peer identity'");
        }
        try {
            return PeerIdentity.load(file);
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException("cannot load the local P2P device identity; re-enroll this device", e);
        }
    }

    private void dialConfiguredPeers() {
        if (!running) return;
        for (State state : states.values()) {
            // A relay route is a way to reach a peer that has no address of its own, so an entry
            // without one is inbound-only only while no relay is configured for its repository.
            if (!state.entry.enabled() || (!state.entry.hasAddress() && !hasRelay(state))) {
                // An inbound-only peer is only waiting when nothing is actually connected.
                if (state.entry.enabled() && !state.busy()) state.connection = "waiting-for-peer";
                continue;
            }
            if (state.root == null) {
                state.connection = "root-not-hosted";
                state.error = "register the P2P folder with this daemon";
                continue;
            }
            long now = System.currentTimeMillis();
            if (state.busy()) {
                // On the relay, keep checking whether direct has come back. Switching costs one
                // reconnection: the route is transport state, so the same history, objects and
                // durable progress carry straight over.
                if ("relay".equals(state.route)
                        && !state.probing
                        && state.entry.hasAddress()
                        && state.directRetryMillis > 0
                        && now >= state.directRetryMillis) {
                    state.directRetryMillis = now + DIRECT_RETRY_MILLIS;
                    workers.submit(() -> preferDirect(state));
                }
                continue;
            }
            // A probe that connects ends the relayed link before its own is installed. A dial in
            // between would replace the session that the probe has just opened.
            if (state.connecting || state.probing || now < state.nextAttemptMillis) continue;
            state.connecting = true;
            state.connection = "connecting";
            workers.submit(() -> connect(state));
        }
    }

    /**
     * Tries direct while the relay link is up, and swaps only if it succeeds. The existing link
     * stays until then, so a failed probe costs nothing: a peer reachable only through the relay
     * must not be knocked off it by the attempt to leave.
     */
    private boolean preferDirect(State state) {
        if (!running || !"relay".equals(state.route)) return false;
        try {
            state.probing = true;
            PeerSession session = endpoint.connect(
                    address(state.entry.host(), state.entry.port()), state.entry.deviceId(), state.entry.repoId());
            if (!session.authenticated()) {
                session.close();
                return false;
            }
            // The relayed link has to go first. startLink keeps whichever link is already live,
            // so installing the direct session before closing the relay one would throw away the
            // session just established and leave the peer on the route it was trying to leave.
            Link previous;
            synchronized (state) {
                previous = state.link;
                state.link = null;
            }
            RelayRoute previousRoute = state.relayRoute;
            state.relayRoute = null;
            state.route = "direct";
            state.directRetryMillis = 0;
            if (previous != null) previous.session.close();
            if (previousRoute != null) previousRoute.close();
            startLink(state, session);
            return true;
        } catch (IOException | RuntimeException stillUnreachable) {
            // Expected while the direct path is down; the relay link is untouched.
            return false;
        } finally {
            state.probing = false;
        }
    }

    /**
     * Runs the direct probe the scheduler would run at the next interval, and answers whether it
     * moved a peer off the relay. This exists so the swap can be tested for what it does rather
     * than when it happens; the interval itself is arithmetic on a clock and stays in
     * {@link #dialConfiguredPeers()}. The answer matters because a probe that finds the address
     * still unreachable is an ordinary outcome, not a failure, and a caller cannot tell the two
     * apart from the route alone.
     */
    boolean probeDirectNow() {
        boolean swapped = false;
        for (State state : states.values()) {
            if ("relay".equals(state.route) && state.entry.hasAddress()) swapped |= preferDirect(state);
        }
        return swapped;
    }

    /**
     * Direct first, relay second. Note that a stored address is a hint that can go stale: when one
     * is reassigned, the device answering it is a stranger and the handshake fails on the pin.
     * That reads like a refusal and is in fact the case a relay is best at routing around, so a
     * refusal is not a reason to stop here. It is only a reason to keep its wording, which says
     * something no relay error can.
     */
    private void connect(State state) {
        try {
            String direct = null;
            boolean answered = false;
            if (state.entry.hasAddress()) {
                try {
                    PeerSession session = endpoint.connect(
                            address(state.entry.host(), state.entry.port()),
                            state.entry.deviceId(),
                            state.entry.repoId());
                    if (!session.authenticated()) {
                        // Nothing to replicate yet, and the dialing side has nothing to serve:
                        // close and retry rather than hold a session the other cannot use.
                        session.close();
                        failed(state, notReplicating(session), true);
                        return;
                    }
                    state.route = "direct";
                    state.directRetryMillis = 0;
                    startLink(state, session);
                    return;
                } catch (IOException unreachable) {
                    String refused = refusedSession(unreachable);
                    answered = refused != null;
                    direct = answered ? refused : diagnostic(unreachable);
                }
            }
            if (!relayed(state, direct)) {
                failed(state, direct == null ? "no address and no relay configured" : direct, answered);
            }
        } catch (RuntimeException e) {
            failed(state, diagnostic(e), false);
        } finally {
            state.connecting = false;
        }
    }

    /**
     * Falls back to the configured relay. Returns false when there is none, so the caller reports
     * why the direct attempt failed rather than replacing it with a relay error nobody asked
     * about.
     */
    private boolean relayed(State state, String directFailure) {
        java.util.Optional<RelayConfiguration.Entry> configured = relay(state);
        if (configured.isEmpty()) return false;
        RelayConfiguration.Entry entry = configured.orElseThrow();
        RelayRoute route = null;
        try {
            RelayCredential credential = RelayConfiguration.credential(configDir, entry);
            route = relayTransport.open(entry, credential);
            PeerSession session = endpoint.connect(route);
            if (!session.authenticated()) {
                session.close();
                route.close();
                failed(state, notReplicating(session), true);
                return true;
            }
            state.route = "relay";
            state.relayRoute = route;
            state.directRetryMillis = System.currentTimeMillis() + DIRECT_RETRY_MILLIS;
            startLink(state, session);
            return true;
        } catch (IOException | RuntimeException e) {
            if (route != null) route.close();
            if (notThereYet(e)) {
                // The relay admitted this device and nobody was on the other side of the route.
                // That is the ordinary case when two devices wake within a minute of each other,
                // and treating it as a failure would double the wait each time, so two peers that
                // start together would keep missing each other for minutes. Each attempt already
                // costs the relay's own wait, so retrying at the shortest interval cannot spin.
                waiting(state);
                return true;
            }
            // Keep relay refusals distinct, so "the relay would not admit us" never reads as
            // "the peer will not talk to us", and keep the direct failure that is often the one
            // worth acting on.
            String relayFailure = "relay " + entry.address() + ": " + diagnostic(e);
            failed(state, directFailure == null ? relayFailure : relayFailure + "; direct: " + directFailure, false);
            return true;
        }
    }

    /** The relay route opened and expired with nobody on the other end: waiting, not failing. */
    private static boolean notThereYet(Throwable error) {
        return error instanceof RelayException relay && relay.code() == RelayCode.SESSION_EXPIRED && relay.retryable();
    }

    private void waiting(State state) {
        state.connection = "waiting-for-peer";
        state.error = null;
        state.retryMillis = MIN_RETRY_MILLIS;
        state.nextAttemptMillis = System.currentTimeMillis() + jitter(MIN_RETRY_MILLIS);
    }

    private java.util.Optional<RelayConfiguration.Entry> relay(State state) {
        return relays.find(state.entry.repoId()).filter(RelayConfiguration.Entry::enabled);
    }

    private boolean hasRelay(State state) {
        return relay(state).isPresent();
    }

    private void accepted(PeerSession session) {
        State state = states.get(key(session.peerOpen().repoId(), session.peerDeviceId()));
        if (state == null || state.root == null || !state.entry.enabled()) {
            session.close();
            return;
        }
        if (!session.authenticated()) {
            // A joining device is still locked while it stages the approved bootstrap, and a
            // device on another epoch cannot replicate either. Both may only use the restricted
            // control path, which PeerSession serves by itself: hold the session open instead of
            // replicating over it, and say so in status.
            hold(state, session);
            return;
        }
        startLink(state, session);
    }

    /** Keeps an inbound control-only session visible and open until its peer closes it. */
    private void hold(State state, PeerSession session) {
        PeerSession previous = state.control;
        if (previous != null && !previous.closed() && previous != session) previous.close();
        state.control = session;
        state.connection = session.peerOpen().locked() ? "peer-enrolling" : "needs-attention";
        state.error = session.peerOpen().locked() ? null : notReplicating(session);
    }

    private static String notReplicating(PeerSession session) {
        return session.peerOpen().locked()
                ? "the peer has not unlocked its repository yet"
                : "the peer repository is on a different epoch or bootstrap; compare and reapprove";
    }

    private void startLink(State state, PeerSession session) {
        Link previous = state.link;
        if (previous != null && !previous.session.closed()) {
            session.close();
            return;
        }
        Link link = new Link(session);
        state.link = link;
        state.inventoryKnown = false;
        state.connection = "connected";
        state.error = null;
        state.lastConnected = Instant.now();
        state.retryMillis = MIN_RETRY_MILLIS;
        workers.submit(() -> replicate(state, link));
    }

    private void replicate(State state, Link link) {
        PeerReplicator replicator = state.root.peerReplicator().orElseThrow();
        while (running && !link.session.closed()) {
            try {
                Optional<PeerReplicator.Turn> turn = replicator.automaticTurn(link.session, 8);
                state.progress = new PeerProgress(state.root.workspace())
                        .summary(
                                link.session.peerDeviceId(),
                                link.session.peerOpen().storeGeneration(),
                                state.root.workspace().epoch());
                if (turn.isEmpty()) {
                    // Paused: the link stays up so that the peer can still fetch what was published.
                    Thread.sleep(1_000);
                    continue;
                }
                PeerReplicator.Report report = turn.get().report();
                Applier.Report applied = turn.get().applied();
                state.observe(report);
                state.lastReport = report;
                state.lastApply = applied;
                if (report.discovered() > 0
                        || report.downloaded() > 0
                        || report.indexed() > 0
                        || report.receipts() > 0
                        || applied.applied() > 0
                        || applied.deleted() > 0
                        || applied.localChanges() > 0) {
                    state.lastProgress = Instant.now();
                    state.error = null;
                }
                Thread.sleep(report.pending() > 0 || report.discovered() > 0 ? 50 : 1_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException | RuntimeException e) {
                failed(state, link, e);
                link.session.close();
                break;
            }
        }
        synchronized (state) {
            if (state.link == link) {
                state.link = null;
                if (running && state.connection.equals("connected")) {
                    state.connection = "backoff";
                    state.nextAttemptMillis = System.currentTimeMillis() + jitter(state.retryMillis);
                    state.retryMillis = Math.min(MAX_RETRY_MILLIS, state.retryMillis * 2);
                }
            }
        }
    }

    long connectedDevices() {
        return states.values().stream()
                .filter(s -> "connected".equals(s.connection))
                .map(s -> s.entry.deviceId())
                .distinct()
                .count();
    }

    public List<Status> statuses() {
        return states.values().stream()
                .sorted(java.util.Comparator.comparing(s -> s.entry.root().toString()))
                .map(State::status)
                .toList();
    }

    public Optional<Status> status(java.nio.file.Path root) {
        return states.values().stream()
                .filter(state -> state.entry.root().equals(root.toAbsolutePath().normalize()))
                .findFirst()
                .map(State::status);
    }

    /** Performs one immediate bounded replication turn for daemon {@code sync}. */
    public void syncNow(java.nio.file.Path root) throws IOException {
        State state = states.values().stream()
                .filter(candidate ->
                        candidate.entry.root().equals(root.toAbsolutePath().normalize()))
                .findFirst()
                .orElseThrow(() -> new EngineException(root + " has no configured peer"));
        Link link = state.link;
        if (link == null || link.session.closed()) {
            throw new EngineException("peer is offline; local changes remain queued until it reconnects");
        }
        PeerReplicator replicator = state.root.peerReplicator().orElseThrow();
        try {
            var report = replicator.replicate(link.session, 8);
            replicator.apply();
            state.progress = new PeerProgress(state.root.workspace())
                    .summary(
                            link.session.peerDeviceId(),
                            link.session.peerOpen().storeGeneration(),
                            state.root.workspace().epoch());
            state.observe(report);
        } catch (IOException | RuntimeException e) {
            failed(state, link, e);
            throw e;
        }
    }

    /**
     * The installation identity and trust store this runtime holds open. A command that has to
     * meet another device — joining, for instance — uses these rather than opening its own, which
     * is what lets it run while the daemon does.
     */
    PeerIdentity identity() {
        return identity;
    }

    PeerTrustStore trust() {
        return trust;
    }

    public String deviceId() {
        return identity.deviceId();
    }

    /** The UDP responder belongs to the daemon. A toggle leaves the TCP sessions in place. */
    void updateDiscovery(PeerConfiguration.Discovering settings) {
        configuration = configuration.withDiscovery(settings);
        if (!settings.enabled()) closePairing();
    }

    public PeerConfiguration configuration() {
        return configuration;
    }

    /** Records why {@code link} ended, unless the peer is on another one: that one is not failing. */
    private void failed(State state, Link link, Exception e) {
        synchronized (state) {
            if (state.link == link) failed(state, diagnostic(e), true);
        }
    }

    private void failed(State state, String message, boolean connected) {
        state.error = message;
        if (message.contains("NOT_AUTHORIZED")
                || message.contains("ROOT_REVIEW_REQUIRED")
                || message.contains("EPOCH_FORK")
                || message.contains("KEY_UPDATE_REQUIRED")) {
            state.connection = "needs-attention";
            state.nextAttemptMillis = Long.MAX_VALUE;
            return;
        }
        state.connection = connected ? "backoff" : "waiting-for-peer";
        state.nextAttemptMillis = System.currentTimeMillis() + jitter(state.retryMillis);
        state.retryMillis = Math.min(MAX_RETRY_MILLIS, state.retryMillis * 2);
    }

    private static long jitter(long base) {
        return Math.max(MIN_RETRY_MILLIS, (long)
                (base * (0.75 + ThreadLocalRandom.current().nextDouble(0.5))));
    }

    /**
     * A peer that answers the connection but refuses the authenticated session is not the same as
     * one that is offline: its approval, grant or device identity no longer matches this device.
     * The refusing side deliberately sends no reason — an unapproved device learns nothing — so the
     * actionable part has to come from the local side of the attempt.
     */
    private static String refusedSession(Throwable error) {
        if (error instanceof PeerException
                || error instanceof java.net.ConnectException
                || error instanceof java.net.NoRouteToHostException
                || error instanceof java.net.UnknownHostException
                || error instanceof java.net.SocketTimeoutException) return null;
        return "the peer answered but refused the authenticated session; if this persists, confirm that this "
                + "device is still approved there (" + diagnostic(error) + ")";
    }

    private static String diagnostic(Throwable error) {
        String text;
        if (error instanceof PeerException peer) text = peer.code().name();
        else if (error.getMessage() == null || error.getMessage().isBlank())
            text = error.getClass().getSimpleName();
        else text = error.getMessage();
        text = text.replaceAll("[\\r\\n\\t]", " ").strip();
        return text.length() <= 1_024 ? text : text.substring(0, 1_024);
    }

    private static InetSocketAddress address(String host, int port) throws IOException {
        InetSocketAddress address = new InetSocketAddress(host, port);
        if (address.isUnresolved()) throw new IOException("peer address cannot be resolved: " + host);
        return address;
    }

    private static String key(String repoId, String deviceId) {
        return repoId + ":" + deviceId;
    }

    @Override
    public void close() {
        running = false;
        // Closing the socket is what ends a pairing window. A thread parked in accept() does
        // not answer an interrupt, so shutdownNow() alone leaves it there and the daemon never
        // exits: `daemon stop` reports "stopping" and the process stays alive.
        closePairing();
        scheduler.shutdownNow();
        states.values().forEach(state -> {
            if (state.link != null) state.link.session.close();
            if (state.control != null) state.control.close();
        });
        endpoint.close();
        workers.shutdownNow();
        try {
            trust.close();
        } catch (IOException ignored) {
        }
    }

    private final class State {
        private final PeerConfiguration.Entry entry;
        private final RootSession root;
        private volatile String connection;
        private volatile String error;
        private volatile boolean connecting;
        private volatile long nextAttemptMillis;
        private volatile long retryMillis = MIN_RETRY_MILLIS;

        /** Which route the current link uses, and when to try direct again if it is the relay. */
        private volatile String route = "";

        private volatile long directRetryMillis;

        private volatile RelayRoute relayRoute;

        private volatile boolean probing;

        /** The route only means something while a link is up; otherwise it is last time's answer. */
        private String reportedRoute() {
            return "connected".equals(connection) ? route : "";
        }

        private volatile Instant lastConnected = Instant.EPOCH;
        private volatile Instant lastProgress = Instant.EPOCH;
        private volatile Instant lastVerified;
        private volatile boolean inventoryKnown;

        private void observe(PeerReplicator.Report report) {
            inventoryKnown = report.inventoryComplete() && report.pending() == 0 && report.invalid() == 0;
            if (inventoryKnown && progress.invalid() == 0 && Destination.outstanding(progress) == 0)
                lastVerified = Instant.now();
        }

        private volatile Link link;
        private volatile PeerSession control;
        private volatile PeerReplicator.Report lastReport = new PeerReplicator.Report(0, 0, 0, 0, 0, 0, 0, false);
        private volatile Applier.Report lastApply = new Applier.Report(0, 0, 0, 0, List.of());
        private volatile PeerProgress.Summary progress = new PeerProgress.Summary(0, 0, 0, 0, 0, 0, 0, 0);

        private State(PeerConfiguration.Entry entry, RootSession root) {
            this.entry = entry;
            this.root = root;
            this.connection = entry.enabled() ? "waiting-for-peer" : "disabled";
            if (root == null) this.connection = "root-not-hosted";
        }

        /** True while a replication link or a control-only session is live for this peer. */
        private boolean busy() {
            PeerSession held = control;
            return (link != null && !link.session.closed()) || (held != null && !held.closed());
        }

        private Status status() {
            PeerProgress.Summary counters = progress;
            if (link == null && root != null) {
                PeerProgress.Summary local = new PeerProgress(root.workspace()).localSummary();
                counters = new PeerProgress.Summary(
                        local.locallyRecorded(),
                        counters.peerRetained(),
                        counters.peerIndexed(),
                        counters.applicationPending(),
                        counters.applicationApplied(),
                        Math.max(local.pending(), counters.pending()),
                        counters.invalid(),
                        counters.pendingPaths());
            }
            return new Status(
                    entry.root(),
                    entry.repoId(),
                    entry.deviceId(),
                    entry.address(),
                    connection,
                    reportedRoute(),
                    error,
                    lastConnected,
                    lastProgress,
                    lastVerified,
                    inventoryKnown,
                    counters);
        }
    }

    private record Link(PeerSession session) {}
}
