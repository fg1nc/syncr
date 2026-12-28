package io.fginc.syncr.benchmark;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * A TCP relay that makes a loopback server as far away as a real one. Every byte arrives half a
 * round trip after it was sent, in both directions, in order, whatever the protocol above it does.
 *
 * <p>Opening a connection costs a round trip too: the operating system completes the handshake
 * with the relay at once, so the first bytes a client sends are held for one more. What is in
 * flight in one direction is bounded by {@link #WINDOW_BYTES}, as a TCP window bounds it, so a
 * single stream moves at most that much per round trip. Bandwidth and loss are not modelled: this
 * measures what distance costs, not what a slow line does.
 */
final class DelayedLink implements AutoCloseable {

    private static final int CHUNK_BYTES = 16 * 1024;
    /** 4 MiB in flight per direction: what a tuned TCP stack reaches on a long path. */
    static final int WINDOW_BYTES = 4 << 20;

    private final ServerSocket listener;
    private final int targetPort;
    private final long roundTripNanos;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();

    private DelayedLink(ServerSocket listener, int targetPort, int roundTripMillis) {
        this.listener = listener;
        this.targetPort = targetPort;
        this.roundTripNanos = TimeUnit.MILLISECONDS.toNanos(roundTripMillis);
    }

    /** Relays {@code bind:port} (0 for any free port) to {@code 127.0.0.1:targetPort}. */
    static DelayedLink start(InetAddress bind, int port, int targetPort, int roundTripMillis) throws IOException {
        ServerSocket listener = new ServerSocket();
        listener.bind(new InetSocketAddress(bind, port));
        DelayedLink link = new DelayedLink(listener, targetPort, roundTripMillis);
        Thread.ofPlatform().daemon().start(link::accept);
        return link;
    }

    int port() {
        return listener.getLocalPort();
    }

    private void accept() {
        while (!listener.isClosed()) {
            try {
                Socket near = listener.accept();
                Socket far = new Socket(InetAddress.getByName("127.0.0.1"), targetPort);
                near.setTcpNoDelay(true);
                far.setTcpNoDelay(true);
                open.add(near);
                open.add(far);
                carry(near, far, roundTripNanos);
                carry(far, near, 0);
            } catch (IOException closedOrRefused) {
                // a refused target shows up at the client as a dropped connection
            }
        }
    }

    private record Chunk(byte[] bytes, long due) {}

    /** One direction: a reader stamps what it reads with the time it is due, a writer waits for that time. */
    private void carry(Socket from, Socket to, long handshakeNanos) {
        BlockingQueue<Chunk> flight = new ArrayBlockingQueue<>(WINDOW_BYTES / CHUNK_BYTES);
        Thread.ofPlatform().daemon().start(() -> {
            long ready = System.nanoTime() + handshakeNanos;
            byte[] buffer = new byte[CHUNK_BYTES];
            try {
                InputStream in = from.getInputStream();
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    long sent = Math.max(System.nanoTime(), ready);
                    flight.put(new Chunk(Arrays.copyOf(buffer, read), sent + roundTripNanos / 2));
                }
            } catch (IOException dropped) {
                // the end-of-stream marker below closes the other side
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            try {
                flight.put(new Chunk(new byte[0], System.nanoTime() + roundTripNanos / 2));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        Thread.ofPlatform().daemon().start(() -> {
            try {
                OutputStream out = to.getOutputStream();
                while (true) {
                    Chunk chunk = flight.take();
                    awaitDue(chunk.due());
                    if (chunk.bytes().length == 0) {
                        to.shutdownOutput();
                        return;
                    }
                    out.write(chunk.bytes());
                }
            } catch (IOException dropped) {
                closeQuietly(from);
                closeQuietly(to);
                flight.clear();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /**
     * Waits in steps of a fraction of a millisecond. One sleep of the whole remainder is what macOS
     * stretches: it coalesces the timers of a background process in proportion to their length, and
     * a 20 ms link then measures as 150.
     */
    private static void awaitDue(long due) {
        long remaining;
        while ((remaining = due - System.nanoTime()) > 0) {
            LockSupport.parkNanos(Math.min(remaining, 200_000));
        }
    }

    /** The round trip this machine really gets from a relay asked for {@code roundTripMillis}: a median, in ms. */
    static double calibrate(int roundTripMillis) throws IOException {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        try (ServerSocket echo = new ServerSocket(0, 1, loopback)) {
            Thread.ofPlatform().daemon().start(() -> {
                try (Socket peer = echo.accept()) {
                    peer.setTcpNoDelay(true);
                    int value;
                    while ((value = peer.getInputStream().read()) >= 0) {
                        peer.getOutputStream().write(value);
                    }
                } catch (IOException closed) {
                    // the measurement is over
                }
            });
            try (DelayedLink link = start(loopback, 0, echo.getLocalPort(), roundTripMillis);
                    Socket near = new Socket(loopback, link.port())) {
                near.setTcpNoDelay(true);
                double[] samples = new double[31];
                for (int i = 0; i < samples.length; i++) {
                    long start = System.nanoTime();
                    near.getOutputStream().write(1);
                    near.getInputStream().read();
                    samples[i] = (System.nanoTime() - start) / 1e6;
                }
                Arrays.sort(samples);
                return samples[samples.length / 2];
            }
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // nothing else to release
        }
    }

    @Override
    public void close() throws IOException {
        listener.close();
        open.forEach(DelayedLink::closeQuietly);
    }
}
