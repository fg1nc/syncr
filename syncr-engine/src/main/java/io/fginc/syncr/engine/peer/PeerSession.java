package io.fginc.syncr.engine.peer;

import io.fginc.syncr.crypto.ObjectEnvelope;
import io.fginc.syncr.engine.TransferLimits;
import io.fginc.syncr.format.Sha256;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLSocket;

/** A mutually pinned session. Every dispatch rechecks local grant, actor, epoch, and retirement state. */
public final class PeerSession implements AutoCloseable {
    @FunctionalInterface
    public interface ActiveHandler {
        Reply handle(PeerSession session, Map<String, Object> request) throws IOException;
    }

    public sealed interface Reply permits ControlReply, ObjectReply {}

    public record ControlReply(Map<String, Object> message) implements Reply {
        public ControlReply {
            message = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(message));
        }
    }

    public record ObjectReply(String namespace, String name, PeerRepository.Control object) implements Reply {}

    public record ObjectReceipt(String hash, int bytes) {}

    private static final Set<String> REQUESTS = Set.of("PING", "CONTROL_GET", "INVENTORY", "GET_OBJECT", "STATUS");
    private final PeerEndpoint endpoint;
    private final SSLSocket socket;
    private final Socket transport;
    private final DataInputStream input;
    private final DataOutputStream output;
    private final boolean initiator;
    private final PeerTrustStore trust;
    private final PeerRepository repository;
    private final PeerRepository.Open localOpen, peerOpen;
    private final String peerDevice, sessionId, connectionOrder;
    private final boolean authenticated;
    private final boolean relayed;
    private final PeerWire.Limits limits;
    private final ActiveHandler handler;
    private final PeerEndpoint.Reservation admission;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicLong serving = new java.util.concurrent.atomic.AtomicLong();
    private long nextRequest, lastPeerRequest;
    private volatile long lastTraffic = System.nanoTime();
    private volatile long outboundObjectProgress;
    private Pending pending;
    private AutoCloseable grantSubscription, rootSubscription;
    private ScheduledFuture<?> watchdog;

    private PeerSession(
            PeerEndpoint endpoint,
            SSLSocket socket,
            Socket transport,
            DataInputStream input,
            DataOutputStream output,
            boolean initiator,
            PeerTrustStore trust,
            PeerRepository repository,
            PeerRepository.Open localOpen,
            PeerRepository.Open peerOpen,
            String peerDevice,
            String sessionId,
            String order,
            boolean authenticated,
            PeerWire.Limits limits,
            ActiveHandler handler,
            PeerEndpoint.Reservation admission) {
        this.endpoint = endpoint;
        this.socket = socket;
        this.transport = transport;
        this.input = input;
        this.output = output;
        this.initiator = initiator;
        this.trust = trust;
        this.repository = repository;
        this.localOpen = localOpen;
        this.peerOpen = peerOpen;
        this.peerDevice = peerDevice;
        this.sessionId = sessionId;
        this.connectionOrder = order;
        this.authenticated = authenticated;
        this.relayed = endpoint.relayed(transport);
        this.limits = limits;
        this.handler = handler;
        this.admission = admission;
        nextRequest = initiator ? 1 : 2;
    }

    static PeerSession handshake(
            PeerEndpoint endpoint,
            SSLSocket socket,
            Socket transport,
            boolean initiator,
            PeerIdentity identity,
            PeerTrustStore trust,
            String selectedRepo,
            ActiveHandler handler,
            PeerEndpoint.Reservation admission)
            throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        try {
            String device = PeerTls.device(socket);
            if (device.equals(identity.deviceId())) throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
            String nonce = HexFormat.of().formatHex(new SecureRandom().generateSeed(32));
            byte[] ourHello = PeerWire.encode(PeerWire.message(
                    "HELLO",
                    "deviceId",
                    identity.deviceId(),
                    "nonce",
                    nonce,
                    "minMajor",
                    1,
                    "maxMajor",
                    1,
                    "limits",
                    PeerWire.Limits.defaults().json()));
            PeerWire.write(out, new PeerWire.Frame(1, 0, ourHello), PeerWire.MAX_FRAME);
            byte[] theirHello = handshakeRead(in, "HELLO", PeerWire.MAX_FRAME);
            Map<String, Object> hello = PeerWire.decode(theirHello);
            if (!device.equals(PeerWire.string(hello, "deviceId")))
                throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
            if (PeerWire.integer(hello, "minMajor") > 1 || PeerWire.integer(hello, "maxMajor") < 1)
                throw new PeerException(PeerException.Code.UNSUPPORTED_VERSION);
            PeerWire.Limits limits =
                    PeerWire.Limits.defaults().min(PeerWire.Limits.from(PeerWire.object(hello.get("limits"))));
            PeerRepository repository;
            PeerRepository.Open local, peer;
            byte[] ourOpen, theirOpen;
            if (initiator) {
                repository = endpoint.repository(selectedRepo);
                local = repository.open();
                PeerTrustStore.Grant outboundGrant = trust.require(device, local.repoId());
                if (!outboundGrant.root().equals(repository.root().toRealPath())
                        || !outboundGrant.localActor().equals(local.actorId()))
                    throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
                ourOpen = PeerWire.encode(local.json());
                PeerWire.write(out, new PeerWire.Frame(1, 0, ourOpen), limits.maxFrameBytes());
                theirOpen = handshakeRead(in, "OPEN", limits.maxFrameBytes());
                peer = PeerRepository.Open.from(PeerWire.decode(theirOpen));
            } else {
                theirOpen = handshakeRead(in, "OPEN", limits.maxFrameBytes());
                peer = PeerRepository.Open.from(PeerWire.decode(theirOpen));
                repository = endpoint.repository(peer.repoId());
                local = repository.open();
                checkGrant(trust, device, repository, local, peer);
                ourOpen = PeerWire.encode(local.json());
                PeerWire.write(out, new PeerWire.Frame(1, 0, ourOpen), limits.maxFrameBytes());
            }
            checkGrant(trust, device, repository, local, peer);
            if (local.formatMajor() != ObjectEnvelope.FORMAT_MAJOR || peer.formatMajor() != ObjectEnvelope.FORMAT_MAJOR)
                throw new PeerException(PeerException.Code.UNSUPPORTED_VERSION);
            if (local.B() != peer.B()) throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
            repository.observe(peer);
            PeerException.Code refusal = repository.refusal();
            if (refusal != null && refusal != PeerException.Code.KEY_UPDATE_REQUIRED) throw new PeerException(refusal);
            boolean active = !local.locked()
                    && !peer.locked()
                    && local.epoch() == peer.epoch()
                    && local.bootstrapHash().equals(peer.bootstrapHash());
            if (active && refusal != null) throw new PeerException(refusal);
            byte[] transcript = initiator
                    ? PeerProof.transcript(ourHello, theirHello, ourOpen, theirOpen)
                    : PeerProof.transcript(theirHello, ourHello, theirOpen, ourOpen);
            if (active) {
                PeerEndpoint.Reservation proofBudget = endpoint.reserve(6L * local.B() + 256 * 1024);
                byte[] key;
                try {
                    key = repository.authKey();
                } finally {
                    proofBudget.close();
                }
                try {
                    PeerWire.write(
                            out,
                            new PeerWire.Frame(
                                    1,
                                    0,
                                    PeerWire.encode(PeerWire.message(
                                            "AUTH", "mac", Sha256.hex(PeerProof.mac(key, transcript, initiator))))),
                            limits.maxFrameBytes());
                    byte[] auth = handshakeRead(in, "AUTH", limits.maxFrameBytes());
                    byte[] received = HexFormat.of().parseHex(PeerWire.string(PeerWire.decode(auth), "mac"));
                    if (!MessageDigest.isEqual(received, PeerProof.mac(key, transcript, !initiator)))
                        throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
                } finally {
                    Arrays.fill(key, (byte) 0);
                }
            }
            String order = initiator ? identity.deviceId() + nonce : device + PeerWire.string(hello, "nonce");
            socket.setSoTimeout(90_000);
            return new PeerSession(
                    endpoint,
                    socket,
                    transport,
                    in,
                    out,
                    initiator,
                    trust,
                    repository,
                    local,
                    peer,
                    device,
                    PeerProof.sessionId(transcript),
                    order,
                    active,
                    limits,
                    handler,
                    admission);
        } catch (PeerException e) {
            try {
                PeerWire.write(
                        out,
                        new PeerWire.Frame(
                                1,
                                0,
                                PeerWire.encode(PeerWire.message(
                                        "ERROR", "code", e.code().name(), "retryable", false))),
                        PeerWire.MAX_FRAME);
            } catch (IOException ignored) {
            }
            throw e;
        } catch (IllegalArgumentException e) {
            throw PeerWire.invalid();
        }
    }

    private static byte[] handshakeRead(DataInputStream in, String expected, int limit) throws IOException {
        PeerWire.Frame frame = PeerWire.read(in, limit);
        if (frame.kind() != 1 || frame.requestId() != 0) throw PeerWire.invalid();
        Map<String, Object> m = PeerWire.decode(frame.payload());
        if (PeerWire.string(m, "op").equals("ERROR"))
            throw new PeerException(PeerException.Code.valueOf(PeerWire.string(m, "code")));
        if (!PeerWire.string(m, "op").equals(expected)) throw PeerWire.invalid();
        return frame.payload();
    }

    private static void checkGrant(
            PeerTrustStore trust,
            String device,
            PeerRepository repository,
            PeerRepository.Open local,
            PeerRepository.Open peer)
            throws IOException {
        PeerTrustStore.Grant grant = trust.require(device, local.repoId());
        if (!local.repoId().equals(peer.repoId())
                || !grant.root().equals(repository.root().toRealPath())
                || !grant.localActor().equals(local.actorId())
                || !grant.peerActor().equals(peer.actorId())
                || local.actorId().equals(peer.actorId())) throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
        Set<String> retired = repository.retiredActors();
        if (retired.contains(local.actorId()) || grant.approvedActors().stream().anyMatch(retired::contains))
            throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
    }

    void start() throws IOException {
        grantSubscription = trust.onChange(this::close);
        rootSubscription = repository.onChange(this::close);
        recheck(false);
        watchdog =
                endpoint.timers().scheduleAtFixedRate(() -> checkTimeouts(System.nanoTime()), 1, 1, TimeUnit.SECONDS);
        endpoint.execute(this::readLoop);
    }

    void checkTimeouts(long now) {
        Pending p;
        synchronized (this) {
            p = pending;
        }
        long sending = outboundObjectProgress;
        long idle = now - lastTraffic;
        if ((sending != 0 && now - sending > TimeUnit.SECONDS.toNanos(60))
                || idle > TimeUnit.SECONDS.toNanos(90)
                || (p != null && now - p.progress > TimeUnit.SECONDS.toNanos(60))) {
            // TLS close_notify needs the same record lock as the stalled writer. Break the
            // underlying connection first, even if another thread has already started close().
            endpoint.abort(transport);
            close();
            return;
        }
        if (idle > TimeUnit.SECONDS.toNanos(30) && p == null && sending == 0 && !closed())
            endpoint.execute(() -> {
                try {
                    ping();
                } catch (IOException e) {
                    close();
                }
            });
    }

    public boolean authenticated() {
        return authenticated && !closed();
    }

    public String peerDeviceId() {
        return peerDevice;
    }

    public PeerRepository.Open peerOpen() {
        return peerOpen;
    }

    /** Negotiated bounds for application paging and STATUS batches. */
    public PeerWire.Limits limits() {
        return limits;
    }

    /** Accounts for bounded receiving, AEAD and parsing work against the endpoint's shared memory budget. */
    public WorkReservation reserveObjectWork() throws IOException {
        recheck(true);
        return new WorkReservation(endpoint.reserve(6L * localOpen.B() + 256 * 1024));
    }

    public static final class WorkReservation implements AutoCloseable {
        private final PeerEndpoint.Reservation reservation;

        private WorkReservation(PeerEndpoint.Reservation reservation) {
            this.reservation = reservation;
        }

        @Override
        public void close() {
            reservation.close();
        }
    }

    public String sessionId() {
        return sessionId;
    }

    /** True when the bytes travel through a relay route rather than a socket between the devices. */
    boolean relayed() {
        return relayed;
    }

    String connectionOrder() {
        return connectionOrder;
    }

    public boolean closed() {
        return closed.get();
    }

    public void ping() throws IOException {
        request(PeerWire.message("PING"));
    }

    public Map<String, Object> request(Map<String, Object> message) throws IOException {
        return begin(message, null, null).await();
    }

    public ObjectReceipt controlGet(String namespace, String name, String expectedHash, OutputStream destination)
            throws IOException {
        PeerWire.hex(expectedHash, 32);
        Pending work = begin(
                PeerWire.message("CONTROL_GET", "repoId", localOpen.repoId(), "namespace", namespace, "name", name),
                destination,
                expectedHash);
        work.await();
        return new ObjectReceipt(work.hash, (int) work.count);
    }

    /** Fetch encrypted control staging when its exact hash is learned from the approved peer, e.g. MEMBERSHIP. */
    public ObjectReceipt controlGet(String namespace, String name, OutputStream destination) throws IOException {
        Pending work = begin(
                PeerWire.message("CONTROL_GET", "repoId", localOpen.repoId(), "namespace", namespace, "name", name),
                destination,
                null);
        work.await();
        return new ObjectReceipt(work.hash, (int) work.count);
    }

    public ObjectReceipt getObject(String namespace, String name, String expectedHash, OutputStream destination)
            throws IOException {
        PeerWire.hex(expectedHash, 32);
        Pending work = begin(
                PeerWire.message("GET_OBJECT", "namespace", namespace, "name", name, "expectedHash", expectedHash),
                destination,
                expectedHash);
        work.await();
        return new ObjectReceipt(work.hash, (int) work.count);
    }

    private Pending begin(Map<String, Object> message, OutputStream destination, String expectedHash)
            throws IOException {
        PeerWire.validate(message);
        checkEntryLimits(message);
        String op = PeerWire.string(message, "op");
        if (!REQUESTS.contains(op) || ((op.equals("CONTROL_GET") || op.equals("GET_OBJECT")) && destination == null))
            throw PeerWire.invalid();
        recheck(!op.equals("PING") && !op.equals("CONTROL_GET"));
        Pending work;
        synchronized (this) {
            if (pending != null) throw new PeerException(PeerException.Code.RESOURCE_LIMIT);
            if (nextRequest <= 0 || nextRequest > Long.MAX_VALUE - 2) {
                close();
                throw new PeerException(PeerException.Code.RESOURCE_LIMIT);
            }
            work = new Pending(nextRequest, message, destination, expectedHash);
            nextRequest += 2;
            pending = work;
        }
        try {
            send(work.id, message);
        } catch (IOException e) {
            close();
            throw e;
        }
        return work;
    }

    private void readLoop() {
        try {
            while (!closed()) {
                PeerWire.Frame frame = PeerWire.read(input, limits.maxFrameBytes());
                lastTraffic = System.nanoTime();
                if (frame.requestId() == 0) throw PeerWire.invalid();
                if (frame.kind() == 2) {
                    receiveFragment(frame);
                    continue;
                }
                Map<String, Object> message = PeerWire.decode(frame.payload());
                checkEntryLimits(message);
                String op = PeerWire.string(message, "op");
                if (REQUESTS.contains(op)) {
                    if ((frame.requestId() & 1) != (initiator ? 0 : 1)
                            || frame.requestId() <= lastPeerRequest
                            || !serving.compareAndSet(0, frame.requestId())) throw PeerWire.invalid();
                    lastPeerRequest = frame.requestId();
                    recheck(!op.equals("PING") && !op.equals("CONTROL_GET"));
                    endpoint.execute(() -> serve(frame.requestId(), message));
                } else {
                    receiveResponse(frame.requestId(), message);
                }
            }
        } catch (IOException | RuntimeException e) {
            close();
        }
    }

    @SuppressWarnings("try")
    private void serve(long id, Map<String, Object> request) {
        String op = PeerWire.string(request, "op");
        try {
            recheck(!op.equals("PING") && !op.equals("CONTROL_GET"));
            if (op.equals("PING")) {
                sendFinal(id, PeerWire.message("PONG"));
                return;
            }
            Reply reply;
            try (PeerEndpoint.Reservation ignored =
                    endpoint.reserve(Math.multiplyExact(6L, localOpen.B()) + 256 * 1024)) {
                if (op.equals("CONTROL_GET")) {
                    if (!PeerWire.string(request, "repoId").equals(localOpen.repoId()))
                        throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
                    String namespace = PeerWire.string(request, "namespace"), name = PeerWire.string(request, "name");
                    reply = new ObjectReply(namespace, name, repository.control(namespace, name));
                } else
                    reply = handler.handle(
                            this, java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(request)));
                recheck(!op.equals("CONTROL_GET"));
                if (reply instanceof ControlReply control) {
                    checkResponseType(op, PeerWire.string(control.message(), "op"));
                    sendFinal(id, control.message());
                } else if (reply instanceof ObjectReply object) {
                    if (!Set.of("CONTROL_GET", "GET_OBJECT").contains(op)
                            || !object.namespace().equals(PeerWire.string(request, "namespace"))
                            || !object.name().equals(PeerWire.string(request, "name"))
                            || object.object().B() != localOpen.B()) throw PeerWire.invalid();
                    outboundObjectProgress = System.nanoTime();
                    try {
                        sendObject(id, object);
                    } finally {
                        outboundObjectProgress = 0;
                    }
                }
            }
        } catch (PeerException e) {
            try {
                sendFinal(
                        id,
                        PeerWire.message(
                                "ERROR",
                                "code",
                                e.code().name(),
                                "retryable",
                                e.code() == PeerException.Code.RESOURCE_LIMIT
                                        || e.code() == PeerException.Code.RETRY_LATER
                                        || e.code() == PeerException.Code.NOT_FOUND));
            } catch (IOException failure) {
                close();
            }
        } catch (IOException | RuntimeException e) {
            close();
        } finally {
            serving.compareAndSet(id, 0);
        }
    }

    private void sendObject(long id, ObjectReply reply) throws IOException {
        PeerRepository.Control object = reply.object();
        send(
                id,
                PeerWire.message(
                        "OBJECT_BEGIN",
                        "namespace",
                        reply.namespace(),
                        "name",
                        reply.name(),
                        "B",
                        object.B(),
                        "hash",
                        object.hash()));
        MessageDigest digest = Sha256.newDigest();
        long[] total = {0};
        object.writer().writeTo(new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                if (length < 0 || total[0] + length > object.B()) throw PeerWire.invalid();
                while (length > 0) {
                    recheck(authenticated);
                    int count = TransferLimits.upload().chunk(Math.min(length, limits.maxFrameBytes()));
                    TransferLimits.upload().pace(count);
                    byte[] fragment = Arrays.copyOfRange(bytes, offset, offset + count);
                    writeFrame(new PeerWire.Frame(2, id, fragment));
                    outboundObjectProgress = System.nanoTime();
                    digest.update(fragment);
                    total[0] += count;
                    offset += count;
                    length -= count;
                }
            }
        });
        if (total[0] != object.B() || !Sha256.hex(digest.digest()).equals(object.hash())) throw PeerWire.invalid();
        sendFinal(id, PeerWire.message("OBJECT_END"));
    }

    private void receiveFragment(PeerWire.Frame frame) throws IOException {
        Pending work;
        synchronized (this) {
            work = pending;
        }
        if (work == null
                || work.id != frame.requestId()
                || !work.begun
                || work.count + frame.payload().length > peerOpen.B()) throw PeerWire.invalid();
        recheck(authenticated);
        byte[] bytes = frame.payload();
        for (int off = 0; off < bytes.length; ) {
            int n = TransferLimits.download().chunk(bytes.length - off);
            TransferLimits.download().pace(n);
            if (closed()) throw new IOException("peer closed");
            work.destination.write(bytes, off, n);
            off += n;
            lastTraffic = work.progress = System.nanoTime();
        }
        work.digest.update(bytes);
        work.count += bytes.length;
        work.progress = System.nanoTime();
    }

    private void receiveResponse(long id, Map<String, Object> message) throws IOException {
        Pending work;
        synchronized (this) {
            work = pending;
        }
        if (work == null || work.id != id) throw PeerWire.invalid();
        String op = PeerWire.string(message, "op");
        if (op.equals("ERROR")) {
            finish(work, null, new PeerException(PeerException.Code.valueOf(PeerWire.string(message, "code"))));
            return;
        }
        if (op.equals("OBJECT_BEGIN")) {
            recheck(authenticated);
            if (work.destination == null
                    || work.begun
                    || PeerWire.integer(message, "B") != peerOpen.B()
                    || !PeerWire.string(message, "namespace").equals(PeerWire.string(work.message, "namespace"))
                    || !PeerWire.string(message, "name").equals(PeerWire.string(work.message, "name"))
                    || (work.expectedHash != null
                            && !PeerWire.string(message, "hash").equals(work.expectedHash))) throw PeerWire.invalid();
            work.hash = PeerWire.string(message, "hash");
            work.begun = true;
            work.progress = System.nanoTime();
            return;
        }
        if (op.equals("OBJECT_END")) {
            recheck(authenticated);
            if (!work.begun
                    || work.count != peerOpen.B()
                    || !Sha256.hex(work.digest.digest()).equals(work.hash)) throw PeerWire.invalid();
            finish(work, message, null);
            return;
        }
        checkResponseType(PeerWire.string(work.message, "op"), op);
        if (message.containsKey("storeGeneration")
                && !PeerWire.string(message, "storeGeneration").equals(peerOpen.storeGeneration()))
            throw PeerWire.invalid();
        recheck(authenticated);
        finish(work, message, null);
    }

    private static void checkResponseType(String request, String response) throws PeerException {
        if (!response.equals(
                switch (request) {
                    case "PING" -> "PONG";
                    case "INVENTORY" -> "INVENTORY_PAGE";
                    case "STATUS" -> "STATUS_RESULT";
                    default -> "OBJECT_BEGIN";
                })) throw PeerWire.invalid();
    }

    private synchronized void finish(Pending work, Map<String, Object> message, IOException error) {
        if (pending != work) return;
        pending = null;
        if (error == null) work.result.complete(message);
        else work.result.completeExceptionally(error);
    }

    private void recheck(boolean requireAuth) throws IOException {
        if (closed()) throw new IOException("peer session is closed");
        checkGrant(trust, peerDevice, repository, localOpen, peerOpen);
        PeerException.Code refusal = repository.refusal();
        if (refusal != null && (requireAuth || refusal != PeerException.Code.KEY_UPDATE_REQUIRED))
            throw new PeerException(refusal);
        if (requireAuth && !authenticated) throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
    }

    private void sendFinal(long id, Map<String, Object> message) throws IOException {
        serving.compareAndSet(id, 0);
        send(id, message);
    }

    private void checkEntryLimits(Map<String, Object> message) throws PeerException {
        Object entries = message.get("entries"), commits = message.get("commits");
        if ((entries instanceof java.util.List<?> values && values.size() > limits.maxEntries())
                || (commits instanceof java.util.List<?> roots && roots.size() > limits.maxEntries()))
            throw new PeerException(PeerException.Code.RESOURCE_LIMIT);
    }

    private void send(long id, Map<String, Object> message) throws IOException {
        checkEntryLimits(message);
        writeFrame(new PeerWire.Frame(1, id, PeerWire.encode(message)));
    }

    private void writeFrame(PeerWire.Frame frame) throws IOException {
        synchronized (output) {
            if (closed()) throw new IOException("peer session closed");
            PeerWire.write(output, frame, limits.maxFrameBytes());
            lastTraffic = System.nanoTime();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            if (!endpoint.tcp(transport).isClosed()) socket.close();
        } catch (IOException ignored) {
        }
        if (watchdog != null) watchdog.cancel(false);
        for (AutoCloseable subscription : new AutoCloseable[] {grantSubscription, rootSubscription})
            if (subscription != null)
                try {
                    subscription.close();
                } catch (Exception ignored) {
                }
        synchronized (this) {
            if (pending != null) {
                pending.result.completeExceptionally(new IOException("peer session closed"));
                pending = null;
            }
        }
        admission.close();
        endpoint.ended(this, transport);
    }

    private static final class Pending {
        final long id;
        final Map<String, Object> message;
        final OutputStream destination;
        final String expectedHash;
        final MessageDigest digest = Sha256.newDigest();
        final CompletableFuture<Map<String, Object>> result = new CompletableFuture<>();
        volatile long progress = System.nanoTime();
        long count;
        boolean begun;
        String hash;

        Pending(long id, Map<String, Object> message, OutputStream destination, String hash) {
            this.id = id;
            this.message = message;
            this.destination = destination;
            this.expectedHash = hash;
        }

        Map<String, Object> await() throws IOException {
            try {
                return result.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("peer request interrupted");
            } catch (ExecutionException e) {
                throw (IOException) e.getCause();
            }
        }
    }
}
