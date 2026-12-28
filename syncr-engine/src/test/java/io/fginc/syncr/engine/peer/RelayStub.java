package io.fginc.syncr.engine.peer;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * A scripted relay endpoint. It exists to drive the adapter through refusals and hostile
 * responses that a correct relay never produces; the tunnel tests use {@link TestRelay}
 * instead.
 */
final class RelayStub implements AutoCloseable {
    interface Script {
        void run(Channel channel) throws Exception;
    }

    private final ServerSocket listener;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final CompletableFuture<Void> finished = new CompletableFuture<>();
    private volatile Socket accepted;

    RelayStub(SSLContext tls, Script script) throws IOException {
        SSLServerSocket socket = (SSLServerSocket) tls.getServerSocketFactory().createServerSocket();
        socket.setEnabledProtocols(new String[] {"TLSv1.3"});
        socket.setNeedClientAuth(false);
        socket.bind(new InetSocketAddress("127.0.0.1", 0));
        listener = socket;
        workers.submit(() -> {
            try (Socket client = listener.accept()) {
                accepted = client;
                SSLSocket ssl = (SSLSocket) client;
                SSLParameters parameters = ssl.getSSLParameters();
                parameters.setApplicationProtocols(new String[] {RelayTransport.ALPN});
                ssl.setSSLParameters(parameters);
                ssl.setSoTimeout(15_000);
                ssl.startHandshake();
                script.run(new Channel(ssl));
                finished.complete(null);
            } catch (Exception e) {
                finished.completeExceptionally(e);
            }
        });
    }

    InetSocketAddress address() {
        return (InetSocketAddress) listener.getLocalSocketAddress();
    }

    CompletableFuture<Void> finished() {
        return finished;
    }

    @Override
    public void close() throws IOException {
        Socket socket = accepted;
        if (socket != null) socket.close();
        listener.close();
        workers.shutdownNow();
    }

    /** One accepted control channel. Nothing here validates the client; the script decides. */
    static final class Channel {
        private final SSLSocket socket;
        private final DataInputStream in;
        private final DataOutputStream out;

        private Channel(SSLSocket socket) throws IOException {
            this.socket = socket;
            in = new DataInputStream(socket.getInputStream());
            out = new DataOutputStream(socket.getOutputStream());
        }

        /** True when the client sent nothing at all within the window. */
        boolean quiet(int millis) throws IOException {
            socket.setSoTimeout(millis);
            try {
                return in.read() < 0;
            } catch (java.net.SocketTimeoutException e) {
                return true;
            } finally {
                socket.setSoTimeout(15_000);
            }
        }

        /** Raw tunnel bytes, which are only legal after READY. */
        byte[] tunnel(int count) throws IOException {
            return in.readNBytes(count);
        }

        Map<String, Object> read() throws IOException {
            return RelayJson.decode(RelayFrame.read(in));
        }

        void send(Map<String, Object> message) throws IOException {
            RelayFrame.write(out, RelayJson.encode(message));
        }

        void registered() throws IOException {
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("op", "REGISTERED");
            message.put("major", 1);
            message.put("registrationId", RelayFixture.hex(16));
            message.put("channelToken", RelayFixture.hex(32));
            message.put("expiresAt", Long.toString(java.time.Instant.now().getEpochSecond() + 30));
            send(message);
        }

        void ready(String peerDeviceId) throws IOException {
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("op", "READY");
            message.put("routeGeneration", RelayFixture.hex(16));
            message.put("tunnelId", RelayFixture.hex(16));
            message.put("peerDeviceId", peerDeviceId);
            message.put("expiresAt", Long.toString(java.time.Instant.now().getEpochSecond() + 300));
            send(message);
        }

        void reject(String code, boolean retryable) throws IOException {
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("op", "REJECT");
            message.put("code", code);
            message.put("retryable", retryable);
            send(message);
        }

        void closed(String reason, boolean retryable) throws IOException {
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("op", "CLOSE");
            message.put("reason", reason);
            message.put("retryable", retryable);
            send(message);
        }
    }
}
