package io.fginc.syncr.engine.peer;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * The client side of the relay admission exchange (RELAY.md sections 3–4).
 *
 * <p>It opens one outbound TLS connection to the explicitly configured relay, proves possession
 * of this device's key over the operator credential, waits for the exact reciprocal pair, and
 * then stops framing: everything after READY is the existing peer TLS connection, end to end
 * between the two devices. The relay is never given a repository key, a passphrase, plaintext or
 * an inbound port on this machine, and no relay identifier reaches the peer transcript.
 */
public final class RelayTransport {
    static final String ALPN = "syncr-relay/1";
    private static final byte[] REGISTER_DOMAIN = "syncr/relay/v1/register".getBytes(StandardCharsets.US_ASCII);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(35);
    private static final Set<String> CLOSE_REASONS = Set.of(
            "CLIENT_CLOSING",
            "RELAY_SHUTDOWN",
            "SESSION_EXPIRED",
            "RESOURCE_LIMIT",
            "NOT_READY",
            "REPLAYED_REGISTRATION");

    private final PeerIdentity identity;
    private final Consumer<RelayEvent> events;
    private final Duration connectTimeout;
    private final Duration readyTimeout;

    public RelayTransport(PeerIdentity identity) {
        this(identity, event -> {});
    }

    public RelayTransport(PeerIdentity identity, Consumer<RelayEvent> events) {
        this(identity, events, CONNECT_TIMEOUT, READY_TIMEOUT);
    }

    public RelayTransport(
            PeerIdentity identity, Consumer<RelayEvent> events, Duration connectTimeout, Duration readyTimeout) {
        this.identity = Objects.requireNonNull(identity, "identity");
        this.events = Objects.requireNonNull(events, "events");
        this.connectTimeout = positive(connectTimeout, "connectTimeout");
        this.readyTimeout = positive(readyTimeout, "readyTimeout");
    }

    /**
     * Opens one route for the configured repository. The returned route carries no peer
     * authentication of its own; {@link PeerEndpoint#connect(RelayRoute)} still performs the
     * whole pinned handshake, and a relay that alters the tunnel fails there.
     *
     * @throws RelayException with a bounded code; {@link RelayException#retryable()} follows
     *     RELAY.md section 6.
     */
    public RelayRoute open(RelayConfiguration.Entry entry, RelayCredential credential) throws IOException {
        try {
            check(entry, credential);
            events.accept(RelayEvent.of(
                    RelayEvent.Phase.CONNECTING,
                    entry.repoId(),
                    credential.claims().peerDeviceId()));
            Socket transport = new Socket();
            SSLSocket socket = connect(entry, transport);
            boolean opened = false;
            try {
                RelayRoute route = admit(socket, transport, entry, credential);
                opened = true;
                return route;
            } finally {
                if (!opened) close(socket);
            }
        } catch (RelayException e) {
            events.accept(refused(entry, credential, e.code(), e.retryable()));
            throw e;
        } catch (IOException e) {
            // A route that never opened is still a lifecycle outcome the caller may report.
            events.accept(refused(entry, credential, RelayCode.CLOSED, true));
            throw e;
        }
    }

    private static RelayEvent refused(
            RelayConfiguration.Entry entry, RelayCredential credential, RelayCode code, boolean retryable) {
        return new RelayEvent(
                RelayEvent.Phase.REFUSED,
                entry.repoId(),
                credential.claims().peerDeviceId(),
                null,
                null,
                code,
                retryable);
    }

    /**
     * Local checks that cannot depend on the relay. A credential is protected local input: this
     * turns a foreign, stale or misconfigured file into a configuration error before a byte is
     * sent, and never logs the credential itself.
     */
    private void check(RelayConfiguration.Entry entry, RelayCredential credential) throws RelayException {
        RelayCredential.Claims claims = credential.claims();
        if (!claims.deviceId().equals(identity.deviceId())) {
            throw new RelayException(RelayCode.CONFIGURATION, false, "credential belongs to another device");
        }
        if (!claims.relayId().equals(entry.relayId())) {
            throw new RelayException(RelayCode.CONFIGURATION, false, "credential names another relay");
        }
        if (!claims.repoId().equals(entry.repoId())) {
            throw new RelayException(RelayCode.CONFIGURATION, false, "credential names another repository");
        }
        if (!credential.verify(entry.issuerKey())) {
            throw new RelayException(
                    RelayCode.INVALID_CREDENTIAL, false, "credential is not signed by the pinned issuer");
        }
        if (!credential.current(Instant.now())) {
            throw new RelayException(RelayCode.CREDENTIAL_EXPIRED, false, "credential is outside its validity window");
        }
    }

    private SSLSocket connect(RelayConfiguration.Entry entry, Socket transport) throws IOException {
        InetSocketAddress address = new InetSocketAddress(entry.host(), entry.port());
        if (address.isUnresolved()) {
            close(transport);
            throw new RelayException(RelayCode.CONFIGURATION, true, "relay address cannot be resolved");
        }
        SSLSocket socket = null;
        try {
            transport.connect(address, Math.toIntExact(connectTimeout.toMillis()));
            transport.setTcpNoDelay(true);
            transport.setKeepAlive(true);
            SSLContext context = SSLContext.getInstance("TLSv1.3");
            context.init(null, new TrustManager[] {new Pin(entry.relayId())}, new SecureRandom());
            socket = (SSLSocket) context.getSocketFactory().createSocket(transport, entry.host(), entry.port(), true);
            socket.setUseClientMode(true);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setProtocols(new String[] {"TLSv1.3"});
            parameters.setApplicationProtocols(new String[] {ALPN});
            socket.setSSLParameters(parameters);
            socket.setSoTimeout(Math.toIntExact(connectTimeout.toMillis()));
            socket.startHandshake();
            if (!"TLSv1.3".equals(socket.getSession().getProtocol()) || !ALPN.equals(socket.getApplicationProtocol())) {
                throw new RelayException(RelayCode.RELAY_NOT_TRUSTED, false, "relay did not negotiate the relay ALPN");
            }
            return socket;
        } catch (GeneralSecurityException e) {
            close(socket);
            close(transport);
            throw new RelayException(RelayCode.CONFIGURATION, false, "TLS 1.3 is unavailable on this device");
        } catch (IOException | RuntimeException e) {
            close(socket);
            close(transport);
            if (e instanceof RelayException relay) throw relay;
            // Only a rejected certificate means the endpoint is not the pinned relay; a reset
            // connection is an ordinary retryable transport failure.
            if (e instanceof javax.net.ssl.SSLException) {
                boolean untrusted = untrusted(e);
                throw new RelayException(
                        untrusted ? RelayCode.RELAY_NOT_TRUSTED : RelayCode.CLOSED,
                        !untrusted,
                        untrusted ? "relay endpoint is not the pinned relay" : "the relay connection failed");
            }
            throw e;
        }
    }

    private static boolean untrusted(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.security.cert.CertificateException) return true;
            if (cause == cause.getCause()) return false;
        }
        return false;
    }

    private RelayRoute admit(
            SSLSocket socket, Socket transport, RelayConfiguration.Entry entry, RelayCredential credential)
            throws IOException {
        // Unbuffered by construction: the first byte after READY already belongs to the peer
        // TLS handshake and must stay in the socket for PeerTls.
        DataInputStream in = new DataInputStream(socket.getInputStream());
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        RelayCredential.Claims claims = credential.claims();
        boolean waitingForPair = false;
        try {
            RelayFrame.write(out, RelayJson.encode(register(credential)));
            Map<String, Object> registered = expect(read(in), "REGISTERED");
            RelayJson.fields(registered, "op", "major", "registrationId", "channelToken", "expiresAt");
            if (RelayJson.integer(registered, "major") != 1) {
                throw new RelayException(RelayCode.UNSUPPORTED_VERSION, false, "unsupported relay major");
            }
            String registrationId = RelayJson.string(registered, "registrationId");
            String channelToken = RelayJson.string(registered, "channelToken");
            RelayCredential.hex(registrationId, 16);
            RelayCredential.hex(channelToken, 32);
            RelayJson.decimal(registered, "expiresAt");
            events.accept(RelayEvent.of(RelayEvent.Phase.REGISTERED, claims.repoId(), claims.peerDeviceId()));

            Map<String, Object> bind = new LinkedHashMap<>();
            bind.put("op", "BIND");
            bind.put("registrationId", registrationId);
            bind.put("channelToken", channelToken);
            RelayFrame.write(out, RelayJson.encode(bind));
            waitingForPair = true;
            events.accept(RelayEvent.of(RelayEvent.Phase.BOUND, claims.repoId(), claims.peerDeviceId()));

            socket.setSoTimeout(Math.toIntExact(readyTimeout.toMillis()));
            Map<String, Object> ready = expect(read(in), "READY");
            RelayJson.fields(ready, "op", "routeGeneration", "tunnelId", "peerDeviceId", "expiresAt");
            String routeGeneration = RelayJson.string(ready, "routeGeneration");
            String tunnelId = RelayJson.string(ready, "tunnelId");
            String peerDeviceId = RelayJson.string(ready, "peerDeviceId");
            RelayCredential.hex(routeGeneration, 16);
            RelayCredential.hex(tunnelId, 16);
            RelayCredential.hex(peerDeviceId, 32);
            Instant expiresAt = Instant.ofEpochSecond(RelayJson.decimal(ready, "expiresAt"));
            // A relay that bridges this channel to any other device is a misroute, whatever it
            // claims. The inner handshake would fail anyway; refusing here keeps the reason exact.
            if (!peerDeviceId.equals(claims.peerDeviceId())) {
                throw new RelayException(RelayCode.PAIR_MISMATCH, false, "relay paired a different device");
            }
            // From here the channel is opaque; the peer handshake owns its own timeouts.
            socket.setSoTimeout(0);
            RelayRoute route = new RelayRoute(
                    socket,
                    transport,
                    claims.repoId(),
                    peerDeviceId,
                    routeGeneration,
                    tunnelId,
                    expiresAt,
                    identity.deviceId().compareTo(peerDeviceId) > 0,
                    events);
            events.accept(route.event(RelayEvent.Phase.READY));
            return route;
        } catch (SocketTimeoutException e) {
            closing(out, "CLIENT_CLOSING");
            throw new RelayException(
                    RelayCode.SESSION_EXPIRED,
                    true,
                    waitingForPair ? "no paired device joined the route in time" : "the relay did not answer in time");
        } catch (RelayException e) {
            if (e.code() != RelayCode.CLOSED) closing(out, "CLIENT_CLOSING");
            throw e;
        } catch (IllegalArgumentException e) {
            closing(out, "NOT_READY");
            throw RelayJson.invalid();
        } catch (java.io.EOFException e) {
            throw new RelayException(RelayCode.CLOSED, true, "relay closed the channel");
        }
    }

    private Map<String, Object> register(RelayCredential credential) throws IOException {
        byte[] nonce = new byte[32];
        new SecureRandom().nextBytes(nonce);
        byte[] certificate;
        try {
            certificate = identity.certificate().getEncoded();
        } catch (GeneralSecurityException e) {
            throw new RelayException(RelayCode.CONFIGURATION, false, "local device certificate cannot be encoded");
        }
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("op", "REGISTER");
        message.put("minMajor", 1);
        message.put("maxMajor", 1);
        message.put("credential", credential.json());
        message.put("deviceId", identity.deviceId());
        message.put("certificate", Base64.getUrlEncoder().withoutPadding().encodeToString(certificate));
        message.put("nonce", RelayCredential.hex(nonce));
        message.put("proof", RelayCredential.hex(proof(credential, nonce)));
        return message;
    }

    /** {@code ASCII("syncr/relay/v1/register") || u32be(len(credential)) || credential || nonce || relayId}. */
    private byte[] proof(RelayCredential credential, byte[] nonce) throws IOException {
        byte[] encoded = credential.encoded();
        byte[] relayId = RelayCredential.parseHex(credential.claims().relayId(), 32);
        byte[] message = ByteBuffer.allocate(
                        REGISTER_DOMAIN.length + 4 + encoded.length + nonce.length + relayId.length)
                .put(REGISTER_DOMAIN)
                .putInt(encoded.length)
                .put(encoded)
                .put(nonce)
                .put(relayId)
                .array();
        try {
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(identity.privateKey());
            signer.update(message);
            return signer.sign();
        } catch (GeneralSecurityException e) {
            throw new RelayException(RelayCode.DEVICE_PROOF_INVALID, false, "local device key cannot sign");
        }
    }

    private Map<String, Object> read(DataInputStream in) throws IOException {
        return RelayJson.decode(RelayFrame.read(in));
    }

    /** Accepts the awaited message, or turns the relay's own refusal into a bounded code. */
    private Map<String, Object> expect(Map<String, Object> message, String op) throws IOException {
        String actual;
        try {
            actual = RelayJson.string(message, "op");
        } catch (RuntimeException e) {
            throw RelayJson.invalid();
        }
        if (actual.equals(op)) return message;
        switch (actual) {
            case "REJECT" -> {
                RelayJson.fields(message, "op", "code", "retryable");
                throw new RelayException(
                        code(RelayJson.string(message, "code")),
                        RelayJson.bool(message, "retryable"),
                        "relay refused the channel");
            }
            case "CLOSE" -> {
                RelayJson.fields(message, "op", "reason", "retryable");
                String reason = RelayJson.string(message, "reason");
                if (!CLOSE_REASONS.contains(reason)) throw RelayJson.invalid();
                RelayCode code = switch (reason) {
                    case "SESSION_EXPIRED" -> RelayCode.SESSION_EXPIRED;
                    case "RESOURCE_LIMIT" -> RelayCode.RESOURCE_LIMIT;
                    case "NOT_READY" -> RelayCode.NOT_READY;
                    case "REPLAYED_REGISTRATION" -> RelayCode.REPLAYED_REGISTRATION;
                    default -> RelayCode.CLOSED;
                };
                throw new RelayException(code, RelayJson.bool(message, "retryable"), "relay closed the channel");
            }
            default -> throw RelayJson.invalid();
        }
    }

    private static RelayCode code(String value) throws RelayException {
        try {
            RelayCode code = RelayCode.valueOf(value);
            if (!code.wire()) throw new IllegalArgumentException("local-only code");
            return code;
        } catch (IllegalArgumentException e) {
            throw RelayJson.invalid();
        }
    }

    /** Best-effort CLOSE while control framing is still legal; never free-form text. */
    private void closing(DataOutputStream out, String reason) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("op", "CLOSE");
        message.put("reason", reason);
        message.put("retryable", true);
        try {
            RelayFrame.write(out, RelayJson.encode(message));
        } catch (IOException ignored) {
            // The relay may already have gone away; a close is never required for correctness.
        }
    }

    private static void close(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
            // Closing a refused route is best effort.
        }
    }

    private static Duration positive(Duration value, String name) {
        if (value == null || value.isNegative() || value.isZero() || value.toMillis() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(name);
        }
        return value;
    }

    /**
     * The pinned relay SPKI is the only client trust anchor (RELAY.md section 3). Certificate
     * dates, names and any public chain remain operator policy, so a renewed certificate over the
     * same key keeps working and a public CA cannot introduce a second relay.
     */
    private static final class Pin extends X509ExtendedTrustManager {
        private final String relayId;

        private Pin(String relayId) {
            this.relayId = relayId;
        }

        private void check(X509Certificate[] chain) throws CertificateException {
            if (chain == null || chain.length == 0) throw new CertificateException("no relay certificate");
            if (!RelayCredential.fingerprint(chain[0].getPublicKey()).equals(relayId)) {
                throw new CertificateException("relay certificate is not the pinned relay");
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            check(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            check(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            check(chain);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("the client never accepts an inbound relay connection");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            throw new CertificateException("the client never accepts an inbound relay connection");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            throw new CertificateException("the client never accepts an inbound relay connection");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
