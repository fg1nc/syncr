package io.fginc.syncr.engine;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import java.util.function.Function;

/** Admission limits cover clients that have not sent a line yet as well as running commands. */
final class ControlRequests implements AutoCloseable {
    static final int CLIENTS = 32;
    static final int COMMANDS = 16;
    static final int PER_ROOT = 4;
    private static final String BUSY = "ERROR BUSY command not started";
    private static final Set<String> OBSERVERS =
            Set.of("status", "status-json", "folder-status", "folder-status-json", "ping", "tray-status", "stop");
    private final Set<SocketChannel> clients = ConcurrentHashMap.newKeySet();
    private final Semaphore commands = new Semaphore(COMMANDS);
    private final Function<String, List<String>> handle;
    private final Runnable stop;
    private final Consumer<String> note;
    private volatile boolean closed;

    ControlRequests(Function<String, List<String>> handle, Runnable stop, Consumer<String> note) {
        this.handle = handle;
        this.stop = stop;
        this.note = note;
    }

    /** Called only by the acceptor. No worker queue or unbounded thread creation. */
    void accept(SocketChannel channel) throws IOException {
        if (closed || clients.size() >= CLIENTS) {
            try (channel) {
                channel.configureBlocking(false);
                channel.write(StandardCharsets.UTF_8.encode(BUSY + "\n\n"));
            }
            return;
        }
        clients.add(channel);
        if (closed) {
            clients.remove(channel);
            channel.close();
            return;
        }
        Thread.ofVirtual().name("syncr-command").start(() -> {
            try (channel) {
                serve(channel);
            } catch (IOException | RuntimeException e) {
                if (!closed) note.accept("control request failed: " + e.getMessage());
            } finally {
                clients.remove(channel);
            }
        });
    }

    private void serve(SocketChannel channel) throws IOException {
        var input = new BufferedReader(new InputStreamReader(Channels.newInputStream(channel), StandardCharsets.UTF_8));
        String line;
        var timeout = Daemon.Client.closeAfter(channel, 5000);
        try {
            var buffer = new StringBuilder();
            int ch;
            while ((ch = input.read()) != -1 && ch != '\n') {
                if (buffer.length() >= 1_048_576) throw new IOException("control request too large");
                buffer.append((char) ch);
            }
            if (ch == -1) return;
            line = buffer.toString().trim();
        } finally {
            timeout.interrupt();
        }
        if (closed) return;
        boolean observer = OBSERVERS.contains(line.split("\\s+", 2)[0]);
        boolean admitted = observer || commands.tryAcquire();
        List<String> reply;
        try {
            reply = !admitted ? List.of(BUSY) : line.isEmpty() ? List.of("ERROR empty request") : handle.apply(line);
        } finally {
            if (admitted && !observer) commands.release();
        }
        var out = new PrintWriter(Channels.newOutputStream(channel), false, StandardCharsets.UTF_8);
        var deadline = Daemon.Client.closeAfter(channel, 30000);
        try {
            for (String item : reply) out.print(item + "\n");
            out.print('\n');
            out.flush();
            if (line.equals("stop")) stop.run();
        } finally {
            deadline.interrupt();
        }
    }

    @Override
    public void close() {
        closed = true;
        // Never interrupt a worker in H2. RootSession.close drains admitted mutations.
        for (var channel : clients) {
            try {
                channel.close();
            } catch (IOException ignored) {
                // Already closing.
            }
        }
    }
}
