package io.fginc.syncr.engine.peer;

import java.io.IOException;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

final class PeerTls {
    static final String ALPN = "syncr-peer/1";

    private PeerTls() {}

    static SSLSocket wrap(
            Socket transport, boolean initiator, PeerIdentity identity, PeerTrustStore trust, String expectedDevice)
            throws IOException {
        try {
            // Deliberately never reuse a context: neither client cache nor server ticket keys survive a connection.
            SSLContext context = SSLContext.getInstance("TLSv1.3");
            KeyStore keys = KeyStore.getInstance("PKCS12");
            keys.load(null, null);
            char[] password = new char[0];
            keys.setKeyEntry("device", identity.privateKey(), password, new X509Certificate[] {identity.certificate()});
            KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(keys, password);
            context.init(
                    keyManagers.getKeyManagers(),
                    new TrustManager[] {new Pins(trust, expectedDevice)},
                    new SecureRandom());
            SSLSocket socket = (SSLSocket) context.getSocketFactory()
                    .createSocket(transport, transport.getInetAddress().getHostAddress(), transport.getPort(), true);
            socket.setUseClientMode(initiator);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setProtocols(new String[] {"TLSv1.3"});
            parameters.setApplicationProtocols(new String[] {ALPN});
            parameters.setNeedClientAuth(true);
            socket.setSSLParameters(parameters);
            socket.setSoTimeout(10_000);
            socket.startHandshake();
            if (!socket.getSession().getProtocol().equals("TLSv1.3")
                    || !socket.getApplicationProtocol().equals(ALPN))
                throw new PeerException(PeerException.Code.UNSUPPORTED_VERSION);
            socket.getSession().invalidate();
            return socket;
        } catch (GeneralSecurityException e) {
            throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
        }
    }

    static String device(SSLSocket socket) throws IOException {
        var chain = socket.getSession().getPeerCertificates();
        if (chain.length != 1 || !(chain[0] instanceof X509Certificate certificate))
            throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
        return PeerIdentity.fingerprint(certificate);
    }

    private static final class Pins extends X509ExtendedTrustManager {
        private final PeerTrustStore trust;
        private final String expected;

        Pins(PeerTrustStore trust, String expected) {
            this.trust = trust;
            this.expected = expected;
        }

        private void check(X509Certificate[] chain) throws CertificateException {
            try {
                if (chain == null || chain.length != 1 || chain[0].getEncoded().length > 8192)
                    throw new CertificateException();
                PeerIdentity.validate(chain[0]);
                String device = PeerIdentity.fingerprint(chain[0]);
                if (!trust.pinned(device) || (expected != null && !expected.equals(device)))
                    throw new CertificateException();
            } catch (GeneralSecurityException e) {
                throw new CertificateException("peer identity is not approved");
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
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            check(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            check(chain);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
