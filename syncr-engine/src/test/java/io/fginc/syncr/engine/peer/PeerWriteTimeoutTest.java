package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.*;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PeerWriteTimeoutTest {
    @Test
    void transfersAnObjectLargerThanTheSocketSendBuffer(@TempDir Path dir) throws Exception {
        try (var f = new PeerTestSupport(dir);
                var listener = new ServerSocket() {
                    @Override
                    public Socket accept() throws IOException {
                        Socket socket = super.accept();
                        socket.setSendBufferSize(8192);
                        return socket;
                    }
                };
                var server = f.endpointA();
                var client = f.endpointB()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            var descriptor = f.repoA.open();
            try (var receiver =
                    client.connect(server.listenBound(listener), f.identityA.deviceId(), descriptor.repoId())) {
                for (int i = 0; i < 3; i++) {
                    var receipt = receiver.controlGet(
                            "meta", "bootstrap", descriptor.bootstrapHash(), OutputStream.nullOutputStream());
                    assertEquals(descriptor.B(), receipt.bytes());
                    assertEquals(descriptor.bootstrapHash(), receipt.hash());
                }
                receiver.ping();
            }
        }
    }

    @Test
    void watchdogBreaksAStalledTlsWriteAndRemainsAvailable(@TempDir Path dir) throws Exception {
        var incoming = new CompletableFuture<PeerSession>();
        try (var f = new PeerTestSupport(dir);
                var transport = new StalledSocket();
                var listener = new ServerSocket() {
                    @Override
                    public Socket accept() throws IOException {
                        if (transport.isConnected()) return super.accept();
                        implAccept(transport);
                        return transport;
                    }
                };
                var server = f.endpointA();
                var client = f.endpointB()) {
            server.onAccepted(incoming::complete);
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            try (var receiver = client.connect(
                    server.listenBound(listener),
                    f.identityA.deviceId(),
                    f.repoA.open().repoId())) {
                PeerSession sender = incoming.get(10, TimeUnit.SECONDS);
                transport.stall = true;
                var request = CompletableFuture.runAsync(() -> assertThrows(
                        IOException.class,
                        () -> receiver.controlGet("meta", "bootstrap", OutputStream.nullOutputStream())));
                try {
                    assertTrue(transport.writing.await(5, TimeUnit.SECONDS));
                    // Advance past the object deadline, but stay within the idle deadline.
                    server.timers()
                            .submit(() -> sender.checkTimeouts(System.nanoTime() + TimeUnit.SECONDS.toNanos(65)))
                            .get(5, TimeUnit.SECONDS);
                    assertTrue(transport.isClosed());
                    assertTrue(sender.closed());
                    request.get(5, TimeUnit.SECONDS);
                    assertTrue(server.timers().submit(() -> true).get(5, TimeUnit.SECONDS));
                } finally {
                    transport.release.countDown();
                }
            }
        }
    }

    /** Hold a real TLS record write until the underlying socket is closed. */
    private static final class StalledSocket extends Socket {
        private final CountDownLatch writing = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile boolean stall;

        @Override
        public OutputStream getOutputStream() throws IOException {
            return new FilterOutputStream(super.getOutputStream()) {
                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    if (stall) {
                        writing.countDown();
                        try {
                            if (!release.await(15, TimeUnit.SECONDS)) throw new IOException("test write timed out");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException(interrupted);
                        }
                    }
                    out.write(bytes, offset, length);
                }
            };
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                release.countDown();
            }
        }
    }
}
