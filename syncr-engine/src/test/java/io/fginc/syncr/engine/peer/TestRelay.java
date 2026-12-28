package io.fginc.syncr.engine.peer;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * The smallest relay the client tests can meet on, following docs/RELAY.md: it admits a channel on
 * its credential and device proof, pairs two reciprocal channels, and then copies bytes it does
 * not read. It has no rate, idle or lifetime limits, no revocation and no replay memory, so it is
 * not a service to run.
 */
final class TestRelay implements AutoCloseable {
    private static final byte[] REGISTER = "syncr/relay/v1/register".getBytes(StandardCharsets.US_ASCII);

    private final RelayFixture fixture;
    private final SSLServerSocket listener;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<SSLSocket> sockets = ConcurrentHashMap.newKeySet();
    private final AtomicInteger accepted = new AtomicInteger();
    /** One channel per pair, repository and device, held until that channel closes. */
    private final Map<String, Channel> slots = new HashMap<>();

    TestRelay(RelayFixture fixture) throws IOException {
        this.fixture = fixture;
        listener = (SSLServerSocket) fixture.relayTls.getServerSocketFactory().createServerSocket();
        listener.setEnabledProtocols(new String[] {"TLSv1.3"});
        SSLParameters parameters = listener.getSSLParameters();
        parameters.setApplicationProtocols(new String[] {RelayTransport.ALPN});
        listener.setSSLParameters(parameters);
        listener.bind(new InetSocketAddress("127.0.0.1", 0));
        workers.submit(this::accept);
    }

    InetSocketAddress address() {
        return new InetSocketAddress("127.0.0.1", listener.getLocalPort());
    }

    /** Every connection ever accepted, admitted or not. */
    int acceptedChannels() {
        return accepted.get();
    }

    int activeChannels() {
        synchronized (slots) {
            return slots.size();
        }
    }

    /** Drops every channel at once, as a relay process that dies does. */
    @Override
    public void close() {
        closeQuietly(listener);
        sockets.forEach(TestRelay::closeQuietly);
        workers.shutdownNow();
    }

    private Void accept() throws IOException {
        while (true) {
            SSLSocket socket = (SSLSocket) listener.accept();
            accepted.incrementAndGet();
            sockets.add(socket);
            if (listener.isClosed()) closeQuietly(socket);
            workers.submit(() -> {
                try (socket) {
                    socket.setTcpNoDelay(true);
                    serve(new Channel(socket));
                } catch (Refusal | IOException | GeneralSecurityException | InterruptedException ended) {
                    // The client sees the refusal or the closed connection, and the tests assert on that.
                } finally {
                    sockets.remove(socket);
                }
                return null;
            });
        }
    }

    private void serve(Channel channel) throws Refusal, IOException, GeneralSecurityException, InterruptedException {
        try {
            admit(channel);
            pair(channel);
            channel.copyToPeer();
        } catch (Refusal refusal) {
            channel.send("REJECT", Map.of("code", refusal.code, "retryable", refusal.retryable));
            throw refusal;
        } finally {
            synchronized (slots) {
                slots.remove(channel.slot(), channel);
            }
            if (channel.peer != null) closeQuietly(channel.peer.socket);
        }
    }

    /** REGISTER and BIND: who issued the credential, who holds the device key, and one channel each. */
    private void admit(Channel channel) throws Refusal, IOException, GeneralSecurityException {
        Map<String, Object> register = channel.read("REGISTER");
        RelayCredential credential =
                RelayCredential.parse(RelayJson.encode(RelayJson.object(register.get("credential"))));
        RelayCredential.Claims claims = credential.claims();
        if (!claims.relayId().equals(fixture.relayId) || !credential.verify(fixture.issuer.getPublic())) {
            throw new Refusal("INVALID_CREDENTIAL", false);
        }
        if (!credential.current(Instant.now())) throw new Refusal("CREDENTIAL_EXPIRED", true);
        if (!provesDevice(register, credential)) throw new Refusal("DEVICE_PROOF_INVALID", false);

        channel.claims = claims;
        synchronized (slots) {
            if (slots.putIfAbsent(channel.slot(), channel) != null) throw new Refusal("DUPLICATE_CHANNEL", true);
        }
        String registrationId = RelayFixture.hex(16);
        String channelToken = RelayFixture.hex(32);
        Map<String, Object> registered = new LinkedHashMap<>();
        registered.put("major", 1);
        registered.put("registrationId", registrationId);
        registered.put("channelToken", channelToken);
        registered.put("expiresAt", Long.toString(Instant.now().getEpochSecond() + 30));
        channel.send("REGISTERED", registered);

        Map<String, Object> bind = channel.read("BIND");
        if (!registrationId.equals(bind.get("registrationId")) || !channelToken.equals(bind.get("channelToken"))) {
            throw new Refusal("REPLAYED_REGISTRATION", true);
        }
    }

    private boolean provesDevice(Map<String, Object> register, RelayCredential credential)
            throws IOException, GeneralSecurityException {
        byte[] der = Base64.getUrlDecoder().decode(RelayJson.string(register, "certificate"));
        X509Certificate certificate = (X509Certificate)
                CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der));
        if (!RelayCredential.fingerprint(certificate.getPublicKey())
                .equals(credential.claims().deviceId())) {
            return false;
        }
        byte[] encoded = credential.encoded();
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(certificate.getPublicKey());
        verifier.update(REGISTER);
        verifier.update(ByteBuffer.allocate(4).putInt(encoded.length).array());
        verifier.update(encoded);
        verifier.update(RelayCredential.parseHex(RelayJson.string(register, "nonce"), 32));
        verifier.update(RelayCredential.parseHex(fixture.relayId, 32));
        return verifier.verify(RelayCredential.parseHex(RelayJson.string(register, "proof"), 64));
    }

    /** The second of two reciprocal channels opens the route for both. */
    private void pair(Channel channel) throws Refusal, IOException {
        Channel other;
        synchronized (slots) {
            channel.bound = true;
            other = slots.get(slot(channel.claims, channel.claims.peerDeviceId()));
            if (other == null || !other.bound || other.peer != null) return;
            if (!reciprocal(channel.claims, other.claims)) throw new Refusal("PAIR_MISMATCH", false);
            channel.peer = other;
            other.peer = channel;
        }
        String routeGeneration = RelayFixture.hex(16);
        String tunnelId = RelayFixture.hex(16);
        for (Channel end : new Channel[] {channel, other}) {
            Map<String, Object> ready = new LinkedHashMap<>();
            ready.put("routeGeneration", routeGeneration);
            ready.put("tunnelId", tunnelId);
            ready.put("peerDeviceId", end.claims.peerDeviceId());
            ready.put("expiresAt", Long.toString(end.claims.expiresAt()));
            end.send("READY", ready);
        }
        channel.ready.countDown();
        other.ready.countDown();
    }

    private static boolean reciprocal(RelayCredential.Claims one, RelayCredential.Claims other) {
        return one.deviceId().equals(other.peerDeviceId())
                && one.peerDeviceId().equals(other.deviceId())
                && one.notBefore() == other.notBefore()
                && one.expiresAt() == other.expiresAt()
                && one.keyId().equals(other.keyId());
    }

    private static String slot(RelayCredential.Claims claims, String deviceId) {
        return claims.pairId() + claims.repoId() + deviceId;
    }

    private static void closeQuietly(AutoCloseable socket) {
        try {
            socket.close();
        } catch (Exception ignored) {
            // Closing a test socket is best effort.
        }
    }

    private static final class Refusal extends Exception {
        private static final long serialVersionUID = 1L;
        private final String code;
        private final boolean retryable;

        private Refusal(String code, boolean retryable) {
            super(code);
            this.code = code;
            this.retryable = retryable;
        }
    }

    private static final class Channel {
        private final SSLSocket socket;
        private final DataInputStream in;
        private final DataOutputStream out;
        /** Released once both READY frames are written, so no tunnel byte overtakes one. */
        private final CountDownLatch ready = new CountDownLatch(1);

        private volatile RelayCredential.Claims claims;
        private volatile boolean bound;
        private volatile Channel peer;

        private Channel(SSLSocket socket) throws IOException {
            this.socket = socket;
            in = new DataInputStream(socket.getInputStream());
            out = new DataOutputStream(socket.getOutputStream());
        }

        private String slot() {
            return claims == null ? "" : TestRelay.slot(claims, claims.deviceId());
        }

        private Map<String, Object> read(String op) throws IOException {
            Map<String, Object> message = RelayJson.decode(RelayFrame.read(in));
            if (!op.equals(message.get("op"))) throw new SocketException("expected " + op);
            return message;
        }

        private void send(String op, Map<String, Object> fields) throws IOException {
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("op", op);
            message.putAll(fields);
            RelayFrame.write(out, RelayJson.encode(message));
        }

        /** Also where a channel waits for its peer: bytes that arrive before that are refused. */
        private void copyToPeer() throws Refusal, IOException, InterruptedException {
            byte[] buffer = new byte[16_384];
            for (int count = in.read(buffer); count >= 0; count = in.read(buffer)) {
                if (peer == null) throw new Refusal("NOT_READY", false);
                ready.await();
                peer.out.write(buffer, 0, count);
                peer.out.flush();
            }
        }
    }
}
