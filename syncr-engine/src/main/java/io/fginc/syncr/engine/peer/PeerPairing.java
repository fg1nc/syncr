package io.fginc.syncr.engine.peer;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * A device that has never been approved cannot open a peer session: the peer endpoint pins
 * certificates in its TLS trust manager and refuses an unknown one before any message is read.
 * That is the property worth keeping, and it is also what makes pairing require someone to read a
 * fingerprint off one screen and type it into another.
 *
 * <p>This is the way out, and it is deliberately a separate channel rather than a relaxation of
 * that pin. Here the server accepts any well-formed peer certificate, because the whole point is to
 * learn one it has not seen. Three things keep that safe, and they are structural rather than
 * conditional:
 *
 * <ul>
 *   <li>Nothing but an introduction is reachable. No repository, store, session or handler is wired
 *       to this listener, so there is no path from here to history or objects even for a caller who
 *       gets everything else right.
 *   <li>It exists only while an owner holds a pairing window open, and it accepts one introduction
 *       and stops. Outside that window an unknown device meets the peer endpoint and is refused
 *       exactly as before, learning nothing, not even that the repository exists.
 *   <li>It speaks its own protocol name, so a pairing connection cannot be mistaken for a peer
 *       session and a peer session cannot arrive here.
 * </ul>
 *
 * <p>The joining device pins the first device's fingerprint, which it has from the invite, so the
 * asymmetry is only on the side that is genuinely meeting a stranger.
 */
public final class PeerPairing {
    /** Distinct from {@code syncr-peer/1}: the two protocols must never be confused for each other. */
    static final String ALPN = "syncr-pair/1";

    /**
     * One fixed-size message each way, and no parser. The peer protocol validates against a closed
     * list of operations, and teaching it two more would couple pairing to the thing it is meant to
     * stay outside of. Sixty-five bytes of version and two hex identifiers cannot be malformed in
     * an interesting way.
     */
    private static final int VERSION = 1;

    private static final int REQUEST_BYTES = 1 + 32 + 32;
    private static final int HANDSHAKE_TIMEOUT_MILLIS = 10_000;

    private PeerPairing() {}

    /**
     * What one device told another about itself. The device id is taken from the certificate it
     * proved possession of during the handshake, not from anything it said; the repository and
     * actor are claims, and approving them is the owner's decision.
     */
    public record Introduction(String deviceId, String repoId, String actor) {
        public Introduction {
            PeerWire.hex(deviceId, 32);
            PeerWire.hex(repoId, 16);
            PeerWire.hex(actor, 16);
        }
    }

    /**
     * Accepts one introduction, or nothing if the window closes first. The socket is the caller's
     * to open and close, so the window is visible in the code that opened it rather than hidden
     * here.
     */
    public static java.util.Optional<Introduction> accept(ServerSocket listener, PeerIdentity identity, Duration window)
            throws IOException {
        long deadline = System.nanoTime() + window.toNanos();
        while (System.nanoTime() < deadline) {
            int remaining = (int) Math.max(1, (deadline - System.nanoTime()) / 1_000_000);
            listener.setSoTimeout(remaining);
            Socket transport;
            try {
                transport = listener.accept();
            } catch (java.net.SocketTimeoutException expired) {
                return java.util.Optional.empty();
            }
            try (Socket open = transport;
                    SSLSocket socket = wrap(open, false, identity, null)) {
                String device = PeerIdentity.fingerprint(
                        (X509Certificate) socket.getSession().getPeerCertificates()[0]);
                DataInputStream input = new DataInputStream(socket.getInputStream());
                DataOutputStream output = new DataOutputStream(socket.getOutputStream());
                byte[] request = new byte[REQUEST_BYTES];
                input.readFully(request);
                if (request[0] != VERSION) throw new PeerException(PeerException.Code.UNSUPPORTED_VERSION);
                String text = new String(request, 1, REQUEST_BYTES - 1, java.nio.charset.StandardCharsets.US_ASCII);
                Introduction introduction = new Introduction(device, text.substring(0, 32), text.substring(32));
                output.writeByte(VERSION);
                output.flush();
                return java.util.Optional.of(introduction);
            } catch (IOException | RuntimeException rejected) {
                // One bad caller must not end the window; the owner is waiting for a good one.
                if (System.nanoTime() >= deadline) return java.util.Optional.empty();
            }
        }
        return java.util.Optional.empty();
    }

    /** Introduces this device to one holding a pairing window open, pinning the fingerprint given. */
    public static void introduce(
            InetSocketAddress address, PeerIdentity identity, String expectedDevice, String repoId, String actor)
            throws IOException {
        PeerWire.hex(expectedDevice, 32);
        try (Socket transport = new Socket();
                Socket open = connect(transport, address);
                SSLSocket socket = wrap(open, true, identity, expectedDevice)) {
            PeerWire.hex(repoId, 16);
            PeerWire.hex(actor, 16);
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            DataInputStream input = new DataInputStream(socket.getInputStream());
            output.writeByte(VERSION);
            output.write((repoId + actor).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            output.flush();
            if (input.readByte() != VERSION) throw new PeerException(PeerException.Code.UNSUPPORTED_VERSION);
        }
    }

    private static Socket connect(Socket socket, InetSocketAddress address) throws IOException {
        socket.connect(address, HANDSHAKE_TIMEOUT_MILLIS);
        return socket;
    }

    /**
     * {@code expectedDevice} of null is the server side meeting a stranger on purpose. It still
     * requires a well-formed peer certificate and proof of the matching key, so the fingerprint the
     * owner is shown is one the caller demonstrably holds.
     */
    private static SSLSocket wrap(Socket transport, boolean initiator, PeerIdentity identity, String expectedDevice)
            throws IOException {
        try {
            SSLContext context = SSLContext.getInstance("TLSv1.3");
            KeyStore keys = KeyStore.getInstance("PKCS12");
            keys.load(null, null);
            char[] password = new char[0];
            keys.setKeyEntry("device", identity.privateKey(), password, new X509Certificate[] {identity.certificate()});
            KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(keys, password);
            context.init(
                    keyManagers.getKeyManagers(),
                    new TrustManager[] {new Introducers(expectedDevice)},
                    new SecureRandom());
            SSLSocket socket = (SSLSocket) context.getSocketFactory()
                    .createSocket(transport, transport.getInetAddress().getHostAddress(), transport.getPort(), true);
            socket.setUseClientMode(initiator);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setProtocols(new String[] {"TLSv1.3"});
            parameters.setApplicationProtocols(new String[] {ALPN});
            parameters.setNeedClientAuth(true);
            socket.setSSLParameters(parameters);
            socket.setSoTimeout(HANDSHAKE_TIMEOUT_MILLIS);
            socket.startHandshake();
            if (!socket.getSession().getProtocol().equals("TLSv1.3")
                    || !socket.getApplicationProtocol().equals(ALPN)) {
                throw new PeerException(PeerException.Code.UNSUPPORTED_VERSION);
            }
            socket.getSession().invalidate();
            return socket;
        } catch (GeneralSecurityException e) {
            throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
        }
    }

    /** Accepts any well-formed peer certificate when meeting a stranger; pins it when dialling one. */
    private static final class Introducers extends X509ExtendedTrustManager {
        private final String expected;

        Introducers(String expected) {
            this.expected = expected;
        }

        private void check(X509Certificate[] chain) throws CertificateException {
            try {
                if (chain == null || chain.length != 1 || chain[0].getEncoded().length > 8192) {
                    throw new CertificateException();
                }
                PeerIdentity.validate(chain[0]);
                if (expected != null && !expected.equals(PeerIdentity.fingerprint(chain[0]))) {
                    throw new CertificateException();
                }
            } catch (GeneralSecurityException e) {
                throw new CertificateException("peer identity is not usable for pairing");
            }
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            check(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            check(chain);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            check(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            check(chain);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, javax.net.ssl.SSLEngine engine)
                throws CertificateException {
            check(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, javax.net.ssl.SSLEngine engine)
                throws CertificateException {
            check(chain);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
