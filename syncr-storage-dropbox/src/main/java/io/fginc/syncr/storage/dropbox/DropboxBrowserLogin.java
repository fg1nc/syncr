package io.fginc.syncr.storage.dropbox;

import com.dropbox.core.DbxSessionStore;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A sign-in with syncr's own Dropbox app where the browser brings the answer
 * back: a listener on this computer's loopback addresses, open only until the
 * answer, {@link #close} or {@link #PATIENCE}. It takes one path, and ignores
 * a request that does not carry the state of this sign-in. The code alone is
 * worth nothing to another program on the computer: Dropbox also wants the
 * PKCE verifier, which stays in this process.
 */
public final class DropboxBrowserLogin implements AutoCloseable {

    /** The ports registered with the Dropbox app; the first free one serves. */
    static final List<Integer> PORTS = List.of(28417, 28418, 28419);

    /** How long the person has to allow access. */
    public static final Duration PATIENCE = Duration.ofMinutes(10);

    private static final String PATH = "/dropbox";

    private final List<HttpServer> listeners;
    private final String redirectUri;
    private final State state = new State();
    private final DropboxLogin login;
    private final CompletableFuture<DropboxLogin.Granted> answer = new CompletableFuture<>();

    private DropboxBrowserLogin(List<HttpServer> listeners, int port, DropboxService service) {
        this.listeners = listeners;
        this.redirectUri = "http://localhost:" + port + PATH;
        this.login = DropboxLogin.begin(DropboxLogin.APP_KEY, service, redirectUri, state);
    }

    /** Starts listening. Empty when every registered port is taken: use {@link DropboxLogin#begin} then. */
    public static Optional<DropboxBrowserLogin> open() {
        return open(DropboxLogin.service(), PORTS, PATIENCE);
    }

    static Optional<DropboxBrowserLogin> open(DropboxService service, List<Integer> ports, Duration patience) {
        for (int port : ports) {
            List<HttpServer> listeners = listen(port);
            if (listeners.isEmpty()) continue;
            var opened = new DropboxBrowserLogin(listeners, port, service);
            opened.start(patience);
            return Optional.of(opened);
        }
        return Optional.empty();
    }

    /**
     * Both loopback addresses, because browsers differ in the one they try
     * first for {@code localhost}. Neither when one of them is taken: the
     * answer could reach the other program instead.
     */
    private static List<HttpServer> listen(int port) {
        List<HttpServer> open = new ArrayList<>();
        try {
            open.add(HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 4));
            InetAddress six = InetAddress.getByName("::1");
            if (NetworkInterface.getByInetAddress(six) != null) {
                open.add(HttpServer.create(new InetSocketAddress(six, port), 4));
            }
            return open;
        } catch (IOException taken) {
            open.forEach(server -> server.stop(0));
            return List.of();
        }
    }

    private void start(Duration patience) {
        answer.orTimeout(patience.toMillis(), TimeUnit.MILLISECONDS).whenComplete((granted, failure) -> stop());
        for (HttpServer listener : listeners) {
            listener.createContext("/", this::handle);
            listener.start();
        }
    }

    /** The address to open in a browser on this computer. */
    public String url() {
        return login.url();
    }

    /**
     * The answer. It fails with a {@link StorageException} that says why
     * when access was refused, Dropbox could not be reached, or nobody
     * answered in time.
     */
    public CompletableFuture<DropboxLogin.Granted> answer() {
        return answer.handle((granted, failure) -> {
            if (failure == null) return granted;
            throw failure instanceof StorageException known
                    ? known
                    : new StorageException(
                            FailureKind.AUTH_REQUIRED,
                            failure instanceof TimeoutException
                                    ? "nobody allowed access to Dropbox in time"
                                    : "the Dropbox sign-in was cancelled",
                            null,
                            failure);
        });
    }

    /** Gives up on a sign-in that has no answer yet. */
    @Override
    public void close() {
        answer.cancel(false);
    }

    /** From a thread of its own: stopping waits for the page that is being sent. */
    private void stop() {
        Thread.ofPlatform()
                .daemon()
                .name("syncr-dropbox-login")
                .start(() -> listeners.forEach(server -> server.stop(1)));
    }

    private void handle(HttpExchange x) throws IOException {
        try (x) {
            if (!x.getRequestURI().getPath().equals(PATH)) {
                page(x, 404, "Not found", "There is nothing at this address.");
                return;
            }
            if (!x.getRequestMethod().equals("GET")) {
                page(x, 405, "Not allowed", "Go back to syncr and connect again.");
                return;
            }
            answer(x);
        }
    }

    /** One request at a time: a browser may ask twice, and the code is good once. */
    private synchronized void answer(HttpExchange x) throws IOException {
        DropboxLogin.Granted granted;
        try {
            granted = login.finish(
                    redirectUri, state, parameters(x.getRequestURI().getRawQuery()));
        } catch (DropboxLogin.Unrelated | IllegalArgumentException stray) {
            page(x, 400, "This is not the sign-in syncr waits for", "Go back to syncr and connect again.");
            return;
        } catch (StorageException failure) {
            try {
                page(x, 200, "Dropbox is not connected", "Go back to syncr: it says why.");
            } finally {
                answer.completeExceptionally(failure);
            }
            return;
        }
        try {
            page(x, 200, "Dropbox is connected", "You can close this tab and go back to syncr.");
        } finally {
            answer.complete(granted);
        }
    }

    private static Map<String, String[]> parameters(String query) {
        Map<String, String[]> parameters = new HashMap<>();
        for (String pair : query == null ? new String[0] : query.split("&")) {
            int equals = pair.indexOf('=');
            if (equals < 1) continue;
            parameters.merge(
                    URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
                    new String[] {URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8)},
                    (first, second) -> new String[] {first[0], second[0]});
        }
        return parameters;
    }

    /** Fixed text only: nothing of the request may come back in the page. */
    private static void page(HttpExchange x, int status, String title, String text) throws IOException {
        byte[] html = ("<!doctype html><html lang=\"en\"><meta charset=\"utf-8\">"
                        + "<meta name=\"viewport\" content=\"width=device-width\"><meta name=\"color-scheme\" content=\"light dark\">"
                        + "<title>" + title + " · syncr</title>"
                        + "<style>body{font:16px/1.5 system-ui,sans-serif;max-width:28rem;margin:20vh auto;padding:0 1rem;"
                        + "text-align:center}h1{font-size:1.5rem}</style><h1>" + title + "</h1><p>" + text
                        + "</p></html>")
                .getBytes(StandardCharsets.UTF_8);
        var headers = x.getResponseHeaders();
        headers.set("Content-Type", "text/html; charset=utf-8");
        headers.set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("Cache-Control", "no-store");
        headers.set("Connection", "close");
        x.sendResponseHeaders(status, html.length);
        x.getResponseBody().write(html);
    }

    /** The random value that ties the answer to this sign-in. */
    private static final class State implements DbxSessionStore {
        private String value;

        @Override
        public synchronized String get() {
            return value;
        }

        @Override
        public synchronized void set(String value) {
            this.value = value;
        }

        @Override
        public synchronized void clear() {
            value = null;
        }
    }
}
