package io.fginc.syncr.engine.peer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The relay's splice point, under an operator who does not keep the bargain.
 *
 * <p>A relay is trusted for availability and routing metadata only, so this stands exactly where a
 * relay copies bytes between two channels and changes them instead. It can mutate, truncate,
 * reorder or inject, and it can drop the connection without a protocol close the way a crashed
 * process' socket does. It never sees repository plaintext: what flows through it is the peers'
 * own TLS 1.3 connection.
 */
final class RelaySplice implements AutoCloseable {
    private static final int CAPTURE_LIMIT = 1 << 20;

    interface Factory {
        RelaySplice create(Socket relaySide) throws IOException;
    }

    enum Tamper {
        /** Flip one bit of the next chunk. */
        MUTATE,
        /** Cut the stream short inside the next chunk, with no close of any kind. */
        TRUNCATE,
        /** Hold the next chunk back and deliver it after the one behind it. */
        REORDER,
        /** Write a record of the relay's own before the next chunk. */
        INJECT
    }

    private final ServerSocket listener;
    private final Socket clientSide;
    private final Socket ourSide;
    private final Socket relaySide;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicReference<Tamper> armed = new AtomicReference<>();
    private final java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();

    RelaySplice(Socket relaySide) throws IOException {
        this.relaySide = relaySide;
        listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        clientSide = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
        clientSide.setTcpNoDelay(true);
        ourSide = listener.accept();
        ourSide.setTcpNoDelay(true);
        workers.submit(() -> copy(relaySide, ourSide, true));
        workers.submit(() -> copy(ourSide, relaySide, false));
    }

    /** The end a client hands to {@link PeerEndpoint#connect(RelayRoute)}. */
    Socket clientSide() {
        return clientSide;
    }

    /** Applies {@code tamper} to the next chunk travelling towards the client. */
    void arm(Tamper tamper) {
        armed.set(tamper);
    }

    /** Everything the relay carried in either direction, up to a bound, as it saw it. */
    synchronized byte[] captured() {
        return captured.toByteArray();
    }

    /** Ends the route with a reset rather than a close, the way a peer that died does. */
    void reset() throws IOException {
        relaySide.setSoLinger(true, 0);
        relaySide.close();
    }

    @Override
    public void close() {
        for (Socket socket : new Socket[] {clientSide, ourSide, relaySide}) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Tearing down a middlebox is best effort.
            }
        }
        try {
            listener.close();
        } catch (IOException ignored) {
            // As above.
        }
        workers.shutdownNow();
    }

    private synchronized void record(byte[] chunk) {
        if (captured.size() < CAPTURE_LIMIT) captured.write(chunk, 0, chunk.length);
    }

    private void copy(Socket from, Socket to, boolean towardsClient) {
        byte[] held = null;
        try (InputStream in = from.getInputStream();
                OutputStream out = to.getOutputStream()) {
            byte[] buffer = new byte[16_384];
            int count;
            while ((count = in.read(buffer)) >= 0) {
                if (count == 0) continue;
                byte[] chunk = java.util.Arrays.copyOf(buffer, count);
                record(chunk);
                Tamper tamper = towardsClient ? armed.getAndSet(null) : null;
                if (tamper == null) {
                    if (held != null) {
                        // The held chunk arrives behind the one that overtook it.
                        out.write(chunk);
                        out.write(held);
                        out.flush();
                        held = null;
                        continue;
                    }
                    out.write(chunk);
                    out.flush();
                    continue;
                }
                switch (tamper) {
                    case MUTATE -> {
                        chunk[0] ^= 0x01;
                        out.write(chunk);
                    }
                    case TRUNCATE -> {
                        // The record's own header already promised bytes that now never arrive, and
                        // the stream ends there: no alert, no close notification, nothing.
                        out.write(chunk, 0, Math.max(0, chunk.length - 8));
                        out.flush();
                        to.shutdownOutput();
                        return;
                    }
                    case REORDER -> {
                        held = chunk;
                        continue;
                    }
                    case INJECT -> {
                        // A complete, plausible TLS 1.3 application-data record of the relay's own
                        // making: sixteen bytes it never held the keys to authenticate.
                        out.write(new byte[] {0x17, 0x03, 0x03, 0x00, 0x10});
                        out.write("relay was here!!".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                        out.write(chunk);
                    }
                }
                out.flush();
            }
        } catch (IOException ignored) {
            // The route ends as soon as the inner check fails, which is the expected end here.
        }
    }
}
