package io.fginc.syncr.engine.peer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Dedicated, opt-in peer TCP endpoint. All addresses are supplied locally; no HTTP/control routing. */
public final class PeerEndpoint implements AutoCloseable {
    private final PeerIdentity identity;
    private final PeerTrustStore trust;
    private final Map<String, PeerRepository> repositories = new ConcurrentHashMap<>();
    private final Map<String, PeerSession> active = new ConcurrentHashMap<>();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final Map<Socket, RelayRoute> routes = new ConcurrentHashMap<>();
    private final Semaphore slots = new Semaphore(4);
    private final ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("syncr-peer-timers").factory());
    // On Windows a virtual writer can stay parked in Poller.poll while the reader is
    // waiting for the rest of the same TLS record. Use the platform socket poll
    // path for session I/O there. Admission still limits us to four connections.
    private final ExecutorService workers = System.getProperty("os.name", "").startsWith("Windows")
            ? Executors.newCachedThreadPool(
                    Thread.ofPlatform().daemon().name("syncr-peer-io-", 0).factory())
            : Executors.newVirtualThreadPerTaskExecutor();
    private final long memoryBudget;
    private long reserved;
    private volatile boolean closed;
    private ServerSocket listener;
    private Thread accepting;
    private Consumer<PeerSession> accepted = session -> {};
    private PeerSession.ActiveHandler handler = (session, request) -> {
        throw new PeerException(PeerException.Code.NOT_FOUND);
    };

    public PeerEndpoint(PeerIdentity identity, PeerTrustStore trust, Collection<PeerRepository> repositories)
            throws IOException {
        this(
                identity,
                trust,
                repositories,
                Math.min(256L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 2));
    }

    public PeerEndpoint(
            PeerIdentity identity, PeerTrustStore trust, Collection<PeerRepository> repositories, long memoryBudget)
            throws IOException {
        this.identity = identity;
        this.trust = trust;
        long heapBudget = Runtime.getRuntime().maxMemory() / 2;
        if (memoryBudget < 4L * 1024 * 1024 || memoryBudget > heapBudget)
            throw new IOException("peer budget exceeds available heap budget");
        this.memoryBudget = memoryBudget;
        for (PeerRepository repository : repositories) {
            var watched = repository.root().toRealPath();
            if (identity.source().startsWith(watched) || trust.directory().startsWith(watched))
                throw new IOException("device credentials and trust state must be outside watched roots");
            PeerRepository.Open descriptor = repository.open();
            if (6L * descriptor.B() + 256 * 1024 + 2L * 1024 * 1024 > memoryBudget)
                throw new IOException(
                        "peer memory budget cannot admit one B-byte operation; increase local budget and heap");
            String id = descriptor.repoId();
            if (this.repositories.putIfAbsent(id, repository) != null)
                throw new IOException("one root per repository is supported");
        }
    }
    /** Install the bounded authenticated application dispatcher used by SYN-047 before listening. */
    public void activeHandler(PeerSession.ActiveHandler handler) {
        if (listener != null || !sockets.isEmpty()) throw new IllegalStateException("endpoint already started");
        this.handler = java.util.Objects.requireNonNull(handler);
    }

    public void onAccepted(Consumer<PeerSession> callback) {
        accepted = java.util.Objects.requireNonNull(callback);
    }

    public synchronized InetSocketAddress listen(InetSocketAddress address) throws IOException {
        if (closed || listener != null || address.isUnresolved())
            throw new IOException("invalid explicit peer listener address");
        ServerSocket bound = new ServerSocket();
        try {
            bound.bind(address, 4);
            return listenBound(bound);
        } catch (IOException | RuntimeException e) {
            bound.close();
            throw e;
        }
    }

    /** Takes ownership of a listener reserved before the previous runtime was closed. */
    public synchronized InetSocketAddress listenBound(ServerSocket bound) throws IOException {
        if (closed || listener != null || !bound.isBound() || bound.isClosed())
            throw new IOException("invalid reserved peer listener");
        listener = bound;
        accepting = Thread.ofVirtual().name("syncr-peer-accept").start(() -> {
            while (!closed) {
                Socket socket;
                try {
                    socket = listener.accept();
                } catch (IOException e) {
                    break;
                }
                if (!slots.tryAcquire()) {
                    closeSocket(socket);
                    continue;
                }
                sockets.add(socket);
                workers.submit(() -> {
                    try {
                        PeerSession session = establish(socket, false, null, null);
                        try {
                            accepted.accept(session);
                        } catch (RuntimeException failure) {
                            session.close();
                            throw failure;
                        }
                    } catch (IOException | RuntimeException e) {
                        release(socket);
                    }
                });
            }
        });
        return (InetSocketAddress) listener.getLocalSocketAddress();
    }

    public PeerSession connect(InetSocketAddress address, String expectedDevice, String repoId) throws IOException {
        PeerWire.hex(expectedDevice, 32);
        PeerWire.hex(repoId, 16);
        if (closed || address.isUnresolved() || !slots.tryAcquire())
            throw new PeerException(PeerException.Code.RESOURCE_LIMIT);
        Socket socket = new Socket();
        sockets.add(socket);
        try {
            socket.connect(address, 10_000);
            return establish(socket, true, expectedDevice, repoId);
        } catch (IOException | RuntimeException e) {
            release(socket);
            throw e;
        }
    }

    /**
     * Runs the same authenticated peer handshake over an opaque relay tunnel (RELAY.md section 8).
     *
     * <p>The route supplies bytes and nothing else: pinned TLS, HELLO/OPEN/AUTH, the grant, epoch
     * and actor checks and the one-active-session rule are unchanged, and no relay identifier
     * enters the transcript. A relayed session therefore has the same object identities, commit
     * identities and durable progress as a direct one, and a route close is only a transport
     * failure.
     */
    public PeerSession connect(RelayRoute route) throws IOException {
        if (closed || !slots.tryAcquire()) throw new PeerException(PeerException.Code.RESOURCE_LIMIT);
        Socket socket = route.attach();
        sockets.add(socket);
        routes.put(socket, route);
        try {
            return establish(
                    socket, route.initiator(), route.peerDeviceId(), route.initiator() ? route.repoId() : null);
        } catch (IOException | RuntimeException e) {
            release(socket);
            throw e;
        }
    }

    private PeerSession establish(Socket socket, boolean initiator, String expected, String repoId) throws IOException {
        var deadline = timers.schedule(() -> abort(socket), 10, TimeUnit.SECONDS);
        Reservation admission = reserve(2L * 1024 * 1024);
        PeerSession created = null;
        try {
            var tls = PeerTls.wrap(socket, initiator, identity, trust, expected);
            PeerSession session =
                    PeerSession.handshake(this, tls, socket, initiator, identity, trust, repoId, handler, admission);
            created = session;
            String key = session.peerOpen().repoId() + ":" + session.peerDeviceId();
            synchronized (active) {
                PeerSession previous = active.get(key);
                if (previous != null && !previous.closed()) {
                    if (!replaces(session, previous)) {
                        session.close();
                        throw new PeerException(PeerException.Code.RETRY_LATER);
                    }
                    previous.close();
                }
                active.put(key, session);
            }
            session.start();
            return session;
        } catch (IOException | RuntimeException e) {
            if (created != null) created.close();
            admission.close();
            throw e;
        } finally {
            deadline.cancel(false);
        }
    }

    /**
     * Whether a new session takes over from a live one with the same peer. Both devices have to
     * answer alike, so this uses only what both know: a direct session beats a relayed one, and
     * the connection order decides between two of the same kind. That order starts from a random
     * nonce, so using it across kinds could hold a peer on the relay for as long as it lasts.
     */
    private static boolean replaces(PeerSession session, PeerSession previous) {
        if (session.relayed() != previous.relayed()) return previous.relayed();
        return previous.connectionOrder().compareTo(session.connectionOrder()) > 0;
    }

    boolean relayed(Socket transport) {
        return routes.containsKey(transport);
    }

    PeerRepository repository(String repoId) throws PeerException {
        PeerRepository repository = repositories.get(repoId);
        if (repository == null) throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
        return repository;
    }

    ScheduledExecutorService timers() {
        return timers;
    }

    void execute(Runnable task) {
        workers.submit(task);
    }

    synchronized Reservation reserve(long amount) throws PeerException {
        if (amount < 0 || reserved > memoryBudget - amount) throw new PeerException(PeerException.Code.RESOURCE_LIMIT);
        reserved += amount;
        return new Reservation(amount);
    }

    final class Reservation implements AutoCloseable {
        private long amount;

        Reservation(long amount) {
            this.amount = amount;
        }

        @Override
        public void close() {
            synchronized (PeerEndpoint.this) {
                reserved -= amount;
                amount = 0;
            }
        }
    }

    void ended(PeerSession session, Socket socket) {
        active.remove(session.peerOpen().repoId() + ":" + session.peerDeviceId(), session);
        release(socket);
    }

    Socket tcp(Socket socket) {
        RelayRoute route = routes.get(socket);
        return route == null ? socket : route.tcp();
    }

    void abort(Socket socket) {
        closeSocket(tcp(socket));
    }

    private void release(Socket socket) {
        if (sockets.remove(socket)) {
            abort(socket);
            RelayRoute route = routes.remove(socket);
            if (route != null) route.ended();
            slots.release();
        }
    }

    private static void closeSocket(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    /** A reload can bind the same port immediately after close. Let the outstanding accept
     * release the old socket before returning, while workers can still handle a last arrival. */
    private synchronized void stopListening() {
        closed = true;
        try {
            if (listener != null) listener.close();
            if (accepting != null) accepting.join();
        } catch (IOException ignored) {
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        stopListening();
        active.values().forEach(PeerSession::close);
        sockets.forEach(this::release);
        workers.shutdownNow();
        timers.shutdownNow();
    }
}
