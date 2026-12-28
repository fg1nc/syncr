package io.fginc.syncr.ui;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.fginc.syncr.about.About;
import io.fginc.syncr.engine.BulkReview;
import io.fginc.syncr.engine.CapacityReport;
import io.fginc.syncr.engine.Conflicts;
import io.fginc.syncr.engine.Daemon;
import io.fginc.syncr.engine.DaemonConfig;
import io.fginc.syncr.engine.EngineException;
import io.fginc.syncr.engine.EventLog;
import io.fginc.syncr.engine.PrivateFiles;
import io.fginc.syncr.engine.Repairer;
import io.fginc.syncr.engine.Resolver;
import io.fginc.syncr.engine.RootSession;
import io.fginc.syncr.engine.SecretPlacement;
import io.fginc.syncr.engine.StorePlacement;
import io.fginc.syncr.engine.Verifier;
import io.fginc.syncr.filesystem.IgnorePreview;
import io.fginc.syncr.filesystem.IgnoreRules;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.VersionId;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/** See the package documentation. One instance per daemon; closed with it. */
public final class WebUi implements AutoCloseable {

    public static final String TOKEN_FILE = "ui.token";
    public static final String URL_FILE = "ui.url";
    public static final String ORIGINS_FILE = "ui.origins";
    /** Where a password set from the page is written when no file was named for it. */
    public static final String PASSWORD_FILE = "ui.pass";

    static final String LOCAL_SESSION = "X-Syncr-Session";
    private final LocalLogin local = new LocalLogin(java.time.Clock.systemUTC());
    static final String SESSION_COOKIE = "syncr_session";
    static final String HEADER = "X-Syncr";
    static final String TOKEN_HEADER = "X-Syncr-Token";
    static final int MAX_REQUEST_BYTES = 64 * 1024;
    /** Shortest password the published entrance accepts; the CLI refuses a shorter one first. */
    public static final int PASSWORD_MINIMUM_LENGTH = Password.MINIMUM_LENGTH;
    /** How long a sign-in at the published entrance lasts; it does not survive a restart either. */
    static final Duration SESSION_LIFETIME = Duration.ofDays(7);

    /**
     * What the daemon serves with: the loopback port (0 picks a free one), the origins of the
     * proxies that publish it, the password that guards them — wiped once held as a verifier —
     * and the file that password came from, which a change made in the page rewrites.
     */
    public record Options(int port, List<String> origins, char[] password, Path passwordFile) {
        public static Options loopback(int port) {
            return new Options(port, List.of(), null, null);
        }
    }

    public record Login(String mode, boolean desktop) {}

    @FunctionalInterface
    public interface Startup {
        Login configure(String requested) throws IOException;
    }

    /**
     * A Dropbox sign-in that began. The browser gets the address to open; the
     * refresh token stays here.
     *
     * @param token the refresh token once access is allowed; cancelling it gives up the sign-in
     * @param exchange turns the code the person pastes into the refresh token; null when the
     *     answer comes back by itself
     */
    public record Authorization(
            String url,
            java.util.concurrent.CompletableFuture<String> token,
            java.util.function.Function<String, String> exchange) {}

    private record Pending(String appKey, Instant expires, Authorization authorization) {
        boolean connected() {
            var token = authorization.token();
            return token.isDone() && !token.isCompletedExceptionally();
        }
    }

    private final java.util.function.Function<String, Authorization> authorize;
    private final Map<String, Pending> pendingLogins = new ConcurrentHashMap<>();
    private final Startup startup;
    private final String build = buildJson();
    private final Daemon daemon;
    private final HttpServer server;
    private final String token;
    private final Path configDir;
    private final List<String> trustedOrigins;
    private final Set<String> publishedHosts;
    private volatile Password password;
    private volatile Path passwordFile;
    private final Map<String, Instant> sessions = new ConcurrentHashMap<>();

    private WebUi(
            Daemon daemon,
            Path configDir,
            Options options,
            Startup startup,
            java.util.function.Function<String, Authorization> authorize)
            throws IOException {
        this.authorize = authorize;
        this.startup = startup;
        this.daemon = daemon;
        this.configDir = PrivateFiles.directory(configDir);
        this.trustedOrigins =
                options.origins().stream().map(WebUi::origin).distinct().toList();
        this.publishedHosts = this.trustedOrigins.stream().map(WebUi::hostOf).collect(Collectors.toUnmodifiableSet());
        if (!this.trustedOrigins.isEmpty() && options.password() == null) {
            throw new IllegalArgumentException("a published origin needs a password");
        }
        this.password = options.password() == null ? null : new Password(options.password());
        this.passwordFile = options.passwordFile();
        // A crash can leave an old port on disk. Remove it before publishing a new
        // credential so a native client cannot send that credential to a stale address.
        Files.deleteIfExists(configDir.resolve(URL_FILE));
        this.token = rotateToken(configDir.resolve(TOKEN_FILE));
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), options.port()), 16);
        server.createContext("/", this::handle);
        // Some requests last as long as the work they ask for (a sync, a check). There must be threads left
        // for the pages meanwhile, or one long upload makes the whole interface stop answering.
        server.setExecutor(Executors.newFixedThreadPool(32, r -> {
            Thread t = new Thread(r, "syncr-ui");
            t.setDaemon(true);
            return t;
        }));
        server.start();
        try {
            // Publish ui.url last. Its presence tells desktop launchers the UI is ready.
            PrivateFiles.write(
                    configDir.resolve(ORIGINS_FILE),
                    this.trustedOrigins.isEmpty() ? "" : String.join("\n", this.trustedOrigins) + "\n");
            daemon.uiLogin(this::url);
            PrivateFiles.write(configDir.resolve(URL_FILE), address() + "\n");
        } catch (IOException failure) {
            close();
            throw failure;
        }
    }

    /** Serves on {@code 127.0.0.1:port}; port 0 picks a free one. The public base URL is written to {@code ui.url}. */
    public static WebUi start(Daemon daemon, Path configDir, int port) throws IOException {
        return start(daemon, configDir, Options.loopback(port));
    }

    /**
     * As above, additionally serving a page at each of the options' origins — the local
     * reverse proxy that publishes this loopback server to a private network. The bind never
     * leaves {@code 127.0.0.1}. That published entrance is guarded by the password rather
     * than by the token, which stays with whoever can read this configuration directory; it is
     * therefore required, and the characters it is built from are wiped.
     */
    public static WebUi start(Daemon daemon, Path configDir, Options options) throws IOException {
        return start(daemon, configDir, options, null);
    }

    public static WebUi start(Daemon daemon, Path configDir, Options options, Startup startup) throws IOException {
        return start(daemon, configDir, options, startup, null);
    }

    public static WebUi start(
            Daemon daemon,
            Path configDir,
            Options options,
            Startup startup,
            java.util.function.Function<String, Authorization> authorize)
            throws IOException {
        return new WebUi(daemon, configDir, options, startup, authorize);
    }

    /** Starts a sign-in, which replaces one still waiting for its answer. An empty app key means syncr's own. */
    private synchronized String beginDropbox(Map<String, String> form) throws IOException {
        if (authorize == null) throw new IllegalArgumentException("Dropbox login is unavailable");
        pendingLogins.values().removeIf(p -> {
            if (p.connected() && p.expires().isAfter(Instant.now())) return false;
            p.authorization().token().cancel(false);
            return true;
        });
        if (pendingLogins.size() >= 16)
            throw new IllegalArgumentException("Too many Dropbox sign-ins. Try again in an hour.");
        String appKey = dropboxKey(form);
        var auth = authorize.apply(appKey);
        String id = java.util.UUID.randomUUID().toString();
        pendingLogins.put(id, new Pending(appKey, Instant.now().plus(Duration.ofHours(1)), auth));
        return "{\"url\":" + Json.quote(auth.url()) + ",\"id\":" + Json.quote(id) + ",\"paste\":"
                + (auth.exchange() != null) + "}";
    }

    /** The app key a request is about: what was typed, or what the folder was set up with. */
    private static String dropboxKey(Map<String, String> form) throws IOException {
        if (!"watch".equals(form.get("mode")))
            return form.getOrDefault("f.appKey", "").strip();
        Path folder = Path.of(required(form, "folder"));
        return io.fginc.syncr.engine.Config.load(folder).providerConfig().getOrDefault("appKey", "");
    }

    private Pending dropboxLogin(Map<String, String> form) {
        var pending = pendingLogins.get(required(form, "login"));
        if (pending == null || pending.expires().isBefore(Instant.now()))
            throw new IllegalArgumentException("This Dropbox sign-in expired. Connect to Dropbox again.");
        return pending;
    }

    private String dropboxState(Map<String, String> form) {
        var pending = dropboxLogin(form);
        if (pending.connected()) return "{\"state\":\"connected\"}";
        var token = pending.authorization().token();
        if (!token.isDone()) return "{\"state\":\"waiting\"}";
        Throwable why = token.exceptionNow();
        return "{\"state\":\"failed\",\"error\":" + Json.quote(dropboxFailure(why)) + "}";
    }

    /** Without the advice of a storage failure, which is to sign in from the command line. */
    private static String dropboxFailure(Throwable why) {
        if (why instanceof java.util.concurrent.CompletionException && why.getCause() != null) why = why.getCause();
        return "Dropbox sign-in failed: "
                + (why instanceof io.fginc.syncr.storage.spi.StorageException storage
                        ? storage.detail()
                        : why.getMessage())
                + ".";
    }

    private String dropboxCode(Map<String, String> form) {
        var auth = dropboxLogin(form).authorization();
        String code = required(form, "code");
        if (auth.exchange() == null) throw new IllegalArgumentException("This Dropbox sign-in takes no code.");
        try {
            auth.token().complete(auth.exchange().apply(code));
        } catch (RuntimeException rejected) {
            throw new IllegalArgumentException(dropboxFailure(rejected), rejected);
        }
        return "{\"state\":\"connected\"}";
    }

    private String cancelDropbox(Map<String, String> form) {
        var pending = pendingLogins.remove(required(form, "login"));
        if (pending != null) pending.authorization().token().cancel(false);
        return "{\"ok\":true}";
    }

    /** Adds a folder with the token of a finished sign-in, which stays usable until a folder was added. */
    private String finishDropbox(Map<String, String> form) throws IOException {
        boolean watch = "watch".equals(form.get("mode"));
        if (!watch) {
            if (!"dropbox".equals(form.get("backend"))) throw new IllegalArgumentException("Expected Dropbox");
            if (!required(form, "f.root").strip().startsWith("/"))
                throw new IllegalArgumentException("The folder in Dropbox starts with /, such as /repositories.");
        }
        var pending = dropboxLogin(form);
        if (!pending.appKey().equals(dropboxKey(form)))
            throw new IllegalArgumentException("This Dropbox sign-in belongs to another app key.");
        if (!pending.connected()) throw new IllegalArgumentException("Connect to Dropbox first.");
        var values = new LinkedHashMap<>(form);
        values.put("f.refreshToken", pending.authorization().token().join());
        String added = watch ? watchRoot(values) : addRoot(values);
        pendingLogins.remove(form.get("login"));
        return added;
    }

    private String loginSettings(String requested) {
        if (startup == null) throw new IllegalArgumentException("Login settings unavailable in this installation");
        try {
            Login login = startup.configure(requested);
            return "{\"mode\":" + Json.quote(login.mode()) + ",\"desktop\":" + login.desktop() + "}";
        } catch (IOException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private String address() {
        return "http://127.0.0.1:" + port() + "/";
    }

    /** Only for an explicit browser launch or a login link requested on the control socket. */
    public String url() {
        return address() + "?code=" + local.code();
    }

    /** Public addresses suitable for startup messages and logs. */
    public List<String> urls() {
        List<String> all = new ArrayList<>();
        all.add(address());
        trustedOrigins.forEach(o -> all.add(o + "/"));
        return List.copyOf(all);
    }

    /**
     * The origin form a browser sends: scheme and host, lowercased, and a port only
     * when it is not the scheme's default. Anything a browser would never send as an
     * {@code Origin} — a path, a query, credentials, a missing host — is refused here
     * rather than silently never matching.
     */
    public static String origin(String value) {
        URI uri;
        try {
            uri = new URI(value.trim());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("invalid published origin, expected https://host[:port]");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https")) {
            throw new IllegalArgumentException("a published UI origin requires https://");
        }
        if (uri.getHost() == null || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("invalid published origin (host, and no credentials)");
        }
        if (!(uri.getPath() == null || uri.getPath().isEmpty())
                || uri.getQuery() != null
                || uri.getFragment() != null) {
            throw new IllegalArgumentException("invalid published origin (scheme and host only, no path)");
        }
        int port = uri.getPort();
        int standard = 443;
        return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT)
                + (port == -1 || port == standard ? "" : ":" + port);
    }

    /**
     * The host a {@code Host} or {@code Origin} header names, without its port and lowercased.
     * Only the name is compared: which port the operator's proxy answers on is its business,
     * and getting that comparison wrong would demand the wrong credential, never grant one.
     */
    private static String hostOf(String value) {
        String host = value.trim().toLowerCase(Locale.ROOT);
        int scheme = host.indexOf("://");
        if (scheme >= 0) {
            host = host.substring(scheme + 3);
        }
        int slash = host.indexOf('/');
        if (slash >= 0) {
            host = host.substring(0, slash);
        }
        if (host.startsWith("[")) { // IPv6 literal
            int end = host.indexOf(']');
            return end < 0 ? host : host.substring(0, end + 1);
        }
        int colon = host.indexOf(':');
        return colon < 0 ? host : host.substring(0, colon);
    }

    private static String rotateToken(Path file) throws IOException {
        // A browser may still remember a token issued before the switch to one-use links.
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        PrivateFiles.write(file, token + "\n");
        return token;
    }

    private void handle(HttpExchange x) throws IOException {
        try {
            route(x);
        } catch (EngineException | IllegalArgumentException e) {
            json(x, 400, "{\"error\":" + Json.quote(e.getMessage()) + "}");
        } catch (io.fginc.syncr.storage.spi.StorageException e) {
            // A provider refusing a configuration is an answer to the request, not a fault in this
            // server. Reported as one it arrived in the page with a Java class name in front of it,
            // which is the least useful part of a sentence a person is meant to act on.
            int code = switch (e.kind()) {
                case RATE_LIMITED, RETRYABLE_TRANSPORT, NOT_FOUND -> 503;
                case INTEGRITY_FAILURE -> 500;
                default -> 400;
            };
            json(
                    x,
                    code,
                    "{\"error\":" + Json.quote(e.detail()) + ",\"kind\":"
                            + Json.quote(e.kind().name()) + ",\"advice\":"
                            + Json.quote(e.kind().recoveryAdvice()) + "}");
        } catch (RuntimeException e) {
            json(x, 500, "{\"error\":" + Json.quote(String.valueOf(e)) + "}");
        } catch (Throwable e) {
            // An Error is not this server's to recover from, but it is still this request's to
            // answer. Left to escape, the exchange closes with nothing written and the page reports
            // whatever its browser calls a connection that ended mid-sentence ("Load failed"),
            // which names neither the cause nor even the fact that the daemon was the one that
            // failed. A native image missing reflection metadata arrives exactly this way.
            try {
                json(x, 500, "{\"error\":" + Json.quote(String.valueOf(e)) + "}");
            } catch (Throwable unreportable) {
                e.addSuppressed(unreportable);
            }
            // Still not handled: whatever broke the image or the heap is not survivable here, and
            // the server's own log should say so.
            throw e;
        } finally {
            x.close();
        }
    }

    private void route(HttpExchange x) throws IOException {
        URI uri = x.getRequestURI();
        String path = uri.getPath();
        String method = x.getRequestMethod();
        Map<String, String> query = form(uri.getRawQuery());
        // Which entrance this arrived at decides which credential answers for it. A request can
        // claim either one, and gains nothing by claiming the one whose secret it does not hold.
        boolean published = published(x);
        if (published) {
            routePublished(x, path, method, query);
            return;
        }
        Headers headers = x.getRequestHeaders();
        String origin = headers.getFirst("Origin");
        String host = "127.0.0.1:" + port();
        if (!host.equals(headers.getFirst("Host"))
                || (origin != null && !origin.equals("http://" + host))
                || query.containsKey("token")) {
            if (path.startsWith("/api/")) {
                json(x, 403, "{\"error\":\"Request refused. Open a fresh link from 'syncr ui'.\"}");
            } else {
                text(x, 403, "invalid local request");
            }
            return;
        }
        if (path.equals("/") && query.containsKey("code")) {
            // Keeps the code from other sites. Not no-referrer: Safari would then send "Origin: null"
            // on this page's own posts, which the check above refuses.
            x.getResponseHeaders().set("Referrer-Policy", "same-origin");
            String session = method.equals("GET") ? local.exchange(query.get("code")) : null;
            if (session == null) {
                text(x, 403, "Invalid or expired link. Run 'syncr ui' again.");
            } else {
                serveStatic(x, "index.html", session);
            }
            return;
        }
        // Reloads cannot attach custom headers to navigation. Only the empty shell is public.
        if (method.equals("GET")
                && Set.of("/", "/index.html", "/app.js", "/dom.js", "/app.css").contains(path)) {
            serveStatic(x, path.equals("/") ? "index.html" : path.substring(1));
            return;
        }
        String session = headers.getFirst(LOCAL_SESSION);
        String nativeToken = headers.getFirst(TOKEN_HEADER);
        if (nativeToken != null ? !constantTimeEquals(nativeToken, token) : !local.valid(session)) {
            json(x, 401, "{\"error\":\"unauthenticated: open a fresh link from 'syncr ui'\"}");
            return;
        }
        if (path.equals("/logout") && method.equals("POST")) {
            if (!sameOrigin(x)) {
                json(x, 403, "{\"error\":\"cross-site request refused\"}");
                return;
            }
            local.revoke(session);
            json(x, 200, "{\"ok\":true}");
            return;
        }
        routeAuthenticated(x, path, method, query);
    }

    /** True when the request is addressed to a published origin rather than to the loopback server. */
    private boolean published(HttpExchange x) {
        if (publishedHosts.isEmpty()) {
            return false;
        }
        Headers h = x.getRequestHeaders();
        String host = h.getFirst("Host");
        String origin = h.getFirst("Origin");
        return (host != null && publishedHosts.contains(hostOf(host)))
                || (origin != null && publishedHosts.contains(hostOf(origin)));
    }

    /**
     * The published entrance: the password, never the token. Once signed in the request is
     * served exactly as a loopback one — same API, same CSRF requirements.
     */
    private void routePublished(HttpExchange x, String path, String method, Map<String, String> query)
            throws IOException {
        if (path.equals("/login") && method.equals("POST")) {
            signIn(x);
            return;
        }
        if (query.containsKey("token") || query.containsKey("code")) {
            // Planting the loopback token through the proxy would turn a password-guarded
            // entrance back into a link anyone could forward.
            text(x, 403, "syncr: this address is opened with its password, not with the token");
            return;
        }
        if (!signedIn(x)) {
            if (path.startsWith("/api/")) {
                json(x, 401, "{\"error\":\"signed out: open this address in a browser and sign in\"}");
            } else if (path.equals("/app.css")) {
                serveStatic(x, "app.css"); // the sign-in page's stylesheet, and no secret of its own
            } else if (path.equals("/") && method.equals("GET")) {
                serveLogin(x, 200, null);
            } else if (method.equals("GET")) {
                redirect(x, "/");
            } else {
                text(x, 405, "GET only");
            }
            return;
        }
        if (path.equals("/logout") && method.equals("POST")) {
            signOut(x);
            return;
        }
        routeAuthenticated(x, path, method, query);
    }

    private void routeAuthenticated(HttpExchange x, String path, String method, Map<String, String> query)
            throws IOException {
        if (!path.startsWith("/api/")) {
            if (!method.equals("GET")) {
                text(x, 405, "GET only");
                return;
            }
            serveStatic(x, path.equals("/") ? "index.html" : path.substring(1));
            return;
        }
        if ((path.equals("/api/startup") || path.startsWith("/api/local/")) && published(x)) {
            json(x, 403, "{\"error\":\"Only available on this computer\"}");
            return;
        }
        if (method.equals("GET")) {
            switch (path) {
                case "/api/startup" -> json(x, 200, loginSettings(null));
                case "/api/status" -> json(x, 200, statusJson(published(x)));
                case "/api/local/reviews" -> json(x, 200, reviews(query));
                case "/api/events" -> json(x, 200, Json.array(daemon.events()));
                case "/api/log" -> json(x, 200, logJson(query));
                case "/api/backends" -> json(x, 200, BackendCatalog.json());
                case "/api/peer" -> json(x, 200, peerJson());
                case "/api/peer/invite" -> json(x, 200, inviteJson(required(query, "folder")));
                // A browse with no passphrase reads the labels and opens nothing, which is what a
                // panel shows before anybody has said which folder is theirs.
                case "/api/peer/nearby" -> json(x, 200, nearbyJson(query, null));
                case "/api/peer/offers" -> json(x, 200, offersJson());
                case "/api/conflicts" -> json(x, 200, conflictsJson(session(query)));
                case "/api/history" -> {
                    RootSession s = session(query).orElseThrow(() -> new IllegalArgumentException("root is required"));
                    json(x, 200, historyJson(s, required(query, "path")));
                }
                case "/api/browse" -> {
                    RootSession s = session(query).orElseThrow(() -> new IllegalArgumentException("root is required"));
                    String dir = query.getOrDefault("path", "").trim();
                    json(
                            x,
                            200,
                            browseJson(s, dir.isEmpty() ? Optional.empty() : Optional.of(new RepositoryPath(dir))));
                }
                case "/api/roots/inspect" -> json(x, 200, inspectRoot(required(query, "folder")));
                case "/api/roots/ignore" -> json(x, 200, ignoreJson(rootOf(query)));
                case "/api/config" -> json(x, 200, configJson());
                case "/api/folders" -> json(x, 200, foldersJson(query.get("path")));
                default -> json(x, 404, "{\"error\":\"no such resource\"}");
            }
            return;
        }
        if (!method.equals("POST")) {
            json(x, 405, "{\"error\":\"GET or POST\"}");
            return;
        }
        if (!sameOrigin(x)) {
            json(x, 403, "{\"error\":\"cross-site request refused\"}");
            return;
        }
        byte[] request = x.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
        if (request.length > MAX_REQUEST_BYTES) {
            json(x, 413, "{\"error\":\"request exceeds 64 KiB\"}");
            return;
        }
        Map<String, String> body = form(new String(request, StandardCharsets.UTF_8));
        switch (path) {
            case "/api/local/reviews" -> {
                var root = session(body)
                        .orElseThrow(() -> new IllegalArgumentException("root is required"))
                        .workspace();
                var direction = BulkReview.Direction.valueOf(required(body, "direction"));
                String id = required(body, "id");
                boolean approve = switch (required(body, "decision")) {
                    case "approve" -> true;
                    case "keep" -> false;
                    default -> throw new IllegalArgumentException("expected approve or keep");
                };
                root.bulkReview().decide(direction, id, approve);
                daemon.log()
                        .add(
                                EventLog.Type.SETTING,
                                root.root(),
                                "",
                                direction + " bulk batch " + id + (approve ? " approved once" : " kept on hold"));
                json(x, 200, "{\"ok\":true}");
            }
            case "/api/local/dropbox" -> json(x, 200, beginDropbox(body));
            case "/api/local/dropbox/state" -> json(x, 200, dropboxState(body));
            case "/api/local/dropbox/code" -> json(x, 200, dropboxCode(body));
            case "/api/local/dropbox/cancel" -> json(x, 200, cancelDropbox(body));
            case "/api/local/dropbox/add" -> json(x, 200, finishDropbox(body));
            case "/api/local/policy/preview", "/api/local/policy/confirm" -> {
                var root = session(body).orElseThrow(() -> new IllegalArgumentException("root is required"));
                var preview = root.policy(
                        required(body, "direction"),
                        body.getOrDefault("windows", ""),
                        path.endsWith("/confirm") ? required(body, "revision") : null);
                json(
                        x,
                        200,
                        "{\"revision\":" + Json.quote(preview.revision()) + ",\"report\":"
                                + Json.quote(preview.report()) + "}");
            }
            case "/api/local/snapshot/preview", "/api/local/snapshot/restore" -> {
                boolean preview = path.endsWith("/preview");
                Instant at;
                try {
                    at = Instant.parse(required(body, "at"));
                } catch (java.time.format.DateTimeParseException invalid) {
                    throw new IllegalArgumentException("Include a date, time and offset.");
                }
                var result = io.fginc.syncr.engine.SnapshotRestore.run(
                        session(body).orElseThrow(() -> new IllegalArgumentException("root is required")),
                        at,
                        Path.of(required(body, "into")),
                        preview,
                        preview ? null : required(body, "revision"));
                if (!preview) daemon.log().add(EventLog.Type.RESTORED, Path.of(required(body, "root")), "", "");
                json(
                        x,
                        200,
                        "{\"revision\":" + Json.quote(result.revision()) + ",\"report\":" + Json.quote(result.report())
                                + "}");
            }
            case "/api/local/capacity" ->
                json(
                        x,
                        200,
                        capacityJson(CapacityReport.measure(
                                session(body).orElseThrow(() -> new IllegalArgumentException("root is required")))));
            case "/api/local/admin" -> json(x, 200, LocalAdmin.run(daemon, body));
            case "/api/startup" -> json(x, 200, loginSettings(required(body, "mode")));
            case "/api/peer/accept" ->
                json(x, 200, reply(daemon.handle("peer-accept " + body.getOrDefault("seconds", "120"))));
            case "/api/peer/confirm" -> json(x, 200, reply(daemon.handle("peer-approve " + required(body, "device"))));
            // The four below carry a repository passphrase, which is why they are POSTs even
            // where they only read: a query string is written to logs, kept in history and sent
            // on in a Referer, and a browse is not worth any of that.
            case "/api/peer/nearby" -> json(x, 200, browseWithPassphrase(body));
            case "/api/peer/discover" ->
                json(
                        x,
                        200,
                        reply(daemon.handle(
                                "peer-discover " + body.getOrDefault("mode", "").trim())));
            case "/api/peer/init" -> json(x, 200, initPeerFolder(body));
            case "/api/peer/offer" -> json(x, 200, offerFolder(body));
            case "/api/peer/revoke" -> json(x, 200, reply(daemon.handle("peer-revoke " + required(body, "root"))));
            case "/api/peer/adopt" -> json(x, 200, adopt(body));
            case "/api/peer/join" ->
                json(x, 200, reply(daemon.joinAdopted(Path.of(required(body, "folder")), required(body, "invite"))));
            case "/api/roots/ignore" -> json(x, 200, saveIgnore(body));
            case "/api/local/setup" ->
                json(
                        x,
                        200,
                        SetupCheck.preview(
                                configDir,
                                Path.of(required(body, "folder")),
                                required(body, "backend"),
                                "connect".equals(body.get("mode")),
                                body));
            case "/api/local/diagnose" -> json(x, 200, diagnosis(body));
            case "/api/roots/ignore/preview" -> json(x, 200, previewIgnore(body));
            case "/api/roots/pause" -> {
                if (body.containsKey("for")) {
                    var until =
                            io.fginc.syncr.engine.Pause.deadline(body.get("for"), java.time.Clock.systemDefaultZone());
                    json(x, 200, forRoots(body, s -> s.pauseUntil(until), "paused until " + until));
                } else json(x, 200, forRoots(body, RootSession::pause, "paused"));
            }
            case "/api/roots/resume" -> json(x, 200, forRoots(body, RootSession::resume, "resumed"));
            case "/api/roots/sync" -> json(x, 200, syncRoots(body));
            case "/api/roots/verify" -> json(x, 200, verifyRoots(body, false));
            case "/api/roots/verify-full" -> json(x, 200, verifyRoots(body, true));
            case "/api/roots/repair" -> json(x, 200, repairRoots(body));
            case "/api/conflicts/preview" -> {
                RootSession s = session(body).orElseThrow(() -> new IllegalArgumentException("root is required"));
                var preview = s.previewConflict(
                        new RepositoryPath(required(body, "path")), required(body, "keep"), !published(x));
                json(x, 200, conflictReviewJson(preview));
            }
            case "/api/conflicts/resolve", "/api/conflicts/discard" -> {
                RootSession s = session(body).orElseThrow(() -> new IllegalArgumentException("root is required"));
                String keep = path.endsWith("/discard") ? "current" : required(body, "keep");
                Resolver.Outcome o =
                        s.confirmConflict(new RepositoryPath(required(body, "path")), keep, required(body, "revision"));
                json(x, 200, outcomeJson(o));
            }
            case "/api/history/restore" -> {
                RootSession s = session(body).orElseThrow(() -> new IllegalArgumentException("root is required"));
                io.fginc.syncr.engine.History.Outcome o = s.restoreVersion(
                        new RepositoryPath(required(body, "path")), new VersionId(required(body, "version")));
                json(
                        x,
                        200,
                        "{\"ok\":true,\"path\":" + Json.quote(o.path().value()) + ",\"restored\":"
                                + Json.quote(o.restored().value()) + ",\"published\":"
                                + o.published().map(v -> Json.quote(v.value())).orElse("null") + "}");
            }
            case "/api/trust/probe" -> json(x, 200, offerJson(trustFor(body).probe(trustConfig(body))));
            case "/api/trust/accept" ->
                json(x, 200, offerJson(trustFor(body).trust(trustConfig(body), required(body, "fingerprint"))));
            case "/api/config" -> json(x, 200, saveConfig(body));
            case "/api/config/password" -> json(x, 200, setPassword(x, body));
            case "/api/roots/add" -> json(x, 200, addRoot(body));
            case "/api/roots/watch" -> json(x, 200, watchRoot(body));
            case "/api/roots/remove" -> {
                String root = required(body, "root");
                boolean removed = daemon.removeRoot(Path.of(root));
                json(x, 200, "{\"ok\":" + removed + ",\"root\":" + Json.quote(root) + "}");
            }
            case "/api/stop" -> {
                json(x, 200, "{\"ok\":true,\"stopping\":true}");
                daemon.stop();
            }
            default -> json(x, 404, "{\"error\":\"no such action\"}");
        }
    }

    private boolean signedIn(HttpExchange x) {
        String value = cookie(x, SESSION_COOKIE);
        if (value == null) {
            return false;
        }
        Instant expiry = sessions.get(value);
        if (expiry == null) {
            return false;
        }
        if (!expiry.isAfter(Instant.now())) {
            sessions.remove(value);
            return false;
        }
        return true;
    }

    /** The sign-in form's target: the one request the published entrance takes unauthenticated. */
    private void signIn(HttpExchange x) throws IOException {
        // A form post carries no custom header, so the origin it declares is the check left.
        String origin = x.getRequestHeaders().getFirst("Origin");
        if (origin != null && !publishedHosts.contains(hostOf(origin))) {
            text(x, 403, "cross-site sign-in refused");
            return;
        }
        if (password.throttled()) {
            long seconds = Math.max(1, password.retryAfter().toSeconds());
            x.getResponseHeaders().add("Retry-After", Long.toString(seconds));
            serveLogin(x, 429, "Too many attempts. Try again in " + seconds + " seconds.");
            return;
        }
        byte[] request = x.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
        if (request.length > MAX_REQUEST_BYTES) {
            text(x, 413, "request exceeds 64 KiB");
            return;
        }
        String given = form(new String(request, StandardCharsets.UTF_8)).getOrDefault("password", "");
        if (given.isEmpty() || !password.matches(given.toCharArray())) {
            password.failed();
            serveLogin(x, 401, "Wrong password.");
            return;
        }
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String value = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant now = Instant.now();
        sessions.values().removeIf(expiry -> !expiry.isAfter(now));
        sessions.put(value, now.plus(SESSION_LIFETIME));
        x.getResponseHeaders()
                .add(
                        "Set-Cookie",
                        SESSION_COOKIE + "=" + value + "; HttpOnly; SameSite=Strict; Path=/; Max-Age="
                                + SESSION_LIFETIME.toSeconds() + (secure(x) ? "; Secure" : ""));
        redirect(x, "/");
    }

    private void signOut(HttpExchange x) throws IOException {
        String origin = x.getRequestHeaders().getFirst("Origin");
        if (origin != null && !publishedHosts.contains(hostOf(origin))) {
            text(x, 403, "cross-site sign-out refused");
            return;
        }
        String value = cookie(x, SESSION_COOKIE);
        if (value != null) {
            sessions.remove(value);
        }
        x.getResponseHeaders().add("Set-Cookie", SESSION_COOKIE + "=; HttpOnly; SameSite=Strict; Path=/; Max-Age=0");
        redirect(x, "/");
    }

    /** {@code Secure} belongs on the cookie when the origin this arrived at is an https one. */
    private boolean secure(HttpExchange x) {
        String host = x.getRequestHeaders().getFirst("Host");
        String name = host == null ? "" : hostOf(host);
        return trustedOrigins.stream()
                .anyMatch(o -> o.startsWith("https://") && hostOf(o).equals(name));
    }

    private void serveLogin(HttpExchange x, int status, String message) throws IOException {
        byte[] page;
        try (InputStream in = WebUi.class.getResourceAsStream("login.html")) {
            page = in.readAllBytes();
        }
        String html = new String(page, StandardCharsets.UTF_8);
        if (message != null) {
            html = html.replace("<!--message-->", "<p class=\"error\">" + escape(message) + "</p>");
        }
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        Headers h = x.getResponseHeaders();
        h.add("Content-Type", "text/html; charset=utf-8");
        h.add("Cache-Control", "no-store");
        h.add("X-Content-Type-Options", "nosniff");
        h.add("Content-Security-Policy", "default-src 'self'; img-src 'self' data:; frame-ancestors 'none'");
        x.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = x.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void redirect(HttpExchange x, String location) throws IOException {
        x.getResponseHeaders().add("Location", location);
        x.sendResponseHeaders(303, -1);
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static String cookie(HttpExchange x, String name) {
        List<String> cookies = x.getRequestHeaders().get("Cookie");
        if (cookies == null) {
            return null;
        }
        for (String line : cookies) {
            for (String cookie : line.split(";")) {
                String[] kv = cookie.trim().split("=", 2);
                if (kv.length == 2 && kv[0].equals(name)) {
                    return kv[1];
                }
            }
        }
        return null;
    }

    /**
     * A state change needs the custom header (no cross-origin page can add it without a
     * preflight) and a local origin, or one the operator named with {@code --ui-origin}
     * for the proxy that publishes this server.
     */
    private boolean sameOrigin(HttpExchange x) {
        Headers h = x.getRequestHeaders();
        if (h.getFirst(HEADER) == null && h.getFirst(TOKEN_HEADER) == null) {
            return false;
        }
        String origin = h.getFirst("Origin");
        if (origin != null && !trusted(origin)) {
            return false;
        }
        String site = h.getFirst("Sec-Fetch-Site");
        return site == null || site.equals("same-origin") || site.equals("none");
    }

    private boolean trusted(String origin) {
        if (origin.equals("http://127.0.0.1:" + port()) || origin.equals("http://localhost:" + port())) {
            return true;
        }
        // A malformed Origin is one a browser did not send; it matches nothing.
        String normalized;
        try {
            normalized = origin(origin);
        } catch (IllegalArgumentException e) {
            return false;
        }
        return trustedOrigins.contains(normalized);
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, String> form(String encoded) {
        Map<String, String> out = new LinkedHashMap<>();
        if (encoded == null || encoded.isEmpty()) {
            return out;
        }
        for (String pair : encoded.split("&")) {
            int eq = pair.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            out.put(k, v);
        }
        return out;
    }

    /**
     * What the daemon will start with next time, beside what it is running with now. The page
     * shows the difference rather than pretending a saved port moved a bound socket.
     */
    private String configJson() throws IOException {
        DaemonConfig saved = DaemonConfig.load(configDir);
        return "{\"file\":" + Json.quote(saved.file().toString()) + ",\"saved\":{\"ui\":" + saved.ui() + ",\"port\":"
                + saved.uiPort() + ",\"origins\":" + Json.array(saved.uiOrigins()) + ",\"passwordFile\":"
                + saved.uiPasswordFile().map(f -> Json.quote(f.toString())).orElse("null")
                + "},\"running\":{\"port\":" + port() + ",\"origins\":" + Json.array(trustedOrigins)
                + ",\"passwordFile\":" + (passwordFile == null ? "null" : Json.quote(passwordFile.toString()))
                + ",\"password\":" + (password != null) + "}}";
    }

    /** Saves what the next start will read. Nothing here moves the running server. */
    private String saveConfig(Map<String, String> body) throws IOException {
        DaemonConfig saved = DaemonConfig.load(configDir);
        if (body.containsKey("port")) {
            String value = body.get("port").trim();
            int wanted;
            try {
                wanted = value.isEmpty() ? 0 : Integer.parseInt(value);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("port: " + value + " is not a number", e);
            }
            if (wanted < 0 || wanted > 65_535) {
                throw new IllegalArgumentException("port: " + value + " is not a port number");
            }
            saved.uiPort(wanted);
        }
        if (body.containsKey("origins")) {
            List<String> wanted = new ArrayList<>();
            for (String line : body.get("origins").split("[,\\s]+")) {
                if (!line.isBlank()) {
                    wanted.add(origin(line)); // the server's own rule, applied before it is stored
                }
            }
            saved.uiOrigins(wanted);
        }
        if (body.containsKey("passwordFile")) {
            String value = body.get("passwordFile").trim();
            Optional<Path> before = saved.uiPasswordFile();
            saved.uiPasswordFile(value.isEmpty() ? null : Path.of(value));
            if (!saved.uiPasswordFile().equals(before)) requirePasswordOutside(saved.uiPasswordFile());
        }
        if (!saved.uiOrigins().isEmpty()) {
            Path named = saved.uiPasswordFile()
                    .orElseThrow(
                            () -> new IllegalArgumentException(
                                    "set a password before publishing an address: a published address is never opened by the token"));
            if (!Files.isReadable(named)) {
                throw new IllegalArgumentException("the password file " + named + " cannot be read");
            }
        }
        saved.save();
        boolean restart = saved.uiPort() != port() && saved.uiPort() != 0
                || !saved.uiOrigins().equals(trustedOrigins)
                || !saved.ui();
        return "{\"ok\":true,\"file\":" + Json.quote(saved.file().toString()) + ",\"restart\":" + restart + "}";
    }

    /**
     * A new password for the published entrance: written to its file, in force at once, and
     * every other sign-in ended — the one asking is left signed in, as changing a password from
     * a page that then locks you out of it would be its own small disaster.
     */
    private String setPassword(HttpExchange x, Map<String, String> body) throws IOException {
        String given = required(body, "password");
        if (given.length() < Password.MINIMUM_LENGTH) {
            throw new IllegalArgumentException(
                    "the web interface password must be at least " + Password.MINIMUM_LENGTH + " characters");
        }
        DaemonConfig saved = DaemonConfig.load(configDir);
        Path file =
                passwordFile != null ? passwordFile : saved.uiPasswordFile().orElse(configDir.resolve(PASSWORD_FILE));
        requirePasswordOutside(Optional.of(file));
        PrivateFiles.write(file, given + "\n");
        Password replacement = new Password(given.toCharArray());
        String mine = cookie(x, SESSION_COOKIE);
        sessions.keySet().removeIf(session -> !session.equals(mine));
        password = replacement;
        passwordFile = file;
        saved.uiPasswordFile(file).save();
        return "{\"ok\":true,\"passwordFile\":" + Json.quote(file.toString()) + "}";
    }

    private void requirePasswordOutside(Optional<Path> file) throws IOException {
        SecretPlacement.requireOutside(
                configDir,
                file.map(f -> new SecretPlacement.Secret(SecretPlacement.Kind.UI_PASSWORD, f)).stream()
                        .toList());
    }

    private static String required(Map<String, String> m, String key) {
        String v = m.get(key);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException(key + " is required");
        }
        return v;
    }

    private static String capacityJson(CapacityReport c) {
        String rows = c.destinations().stream()
                .map(d -> "{\"name\":" + Json.quote(d.name()) + ",\"used\":" + d.used() + ",\"free\":" + d.available()
                        + ",\"overhead\":" + d.overhead() + ",\"week\":" + d.week() + ",\"month\":" + d.month()
                        + ",\"days\":" + d.daysLeft() + ",\"warning\":" + d.warning() + "}")
                .collect(Collectors.joining(","));
        return "{\"logical\":" + c.logical() + ",\"current\":" + c.current() + ",\"history\":" + c.history()
                + ",\"objectBytes\":" + c.objectBytes() + ",\"destinations\":[" + rows + "]}";
    }

    private Optional<RootSession> session(Map<String, String> params) {
        String root = params.get("root");
        if (root == null || root.isBlank()) {
            return Optional.empty();
        }
        RootSession s = daemon.session(Path.of(root))
                .orElseThrow(() -> new IllegalArgumentException(root + " is not hosted by this daemon"));
        return Optional.of(s);
    }

    private String syncRoots(Map<String, String> body) {
        var results = daemon.syncRoots(session(body).map(s -> s.workspace().root()));
        return Daemon.syncJson(results);
    }

    private String forRoots(Map<String, String> body, java.util.function.Consumer<RootSession> action, String did) {
        Optional<RootSession> one = session(body);
        List<RootSession> chosen = one.map(List::of).orElseGet(daemon::sessions);
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"action\":")
                .append(Json.quote(did))
                .append(",\"roots\":[");
        boolean first = true;
        for (RootSession s : chosen) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            String result;
            try {
                action.accept(s);
                result = did;
            } catch (RuntimeException e) {
                result = "failed: " + e.getMessage();
            }
            sb.append("{\"root\":")
                    .append(Json.quote(s.workspace().root().toString()))
                    .append(",\"result\":")
                    .append(Json.quote(result))
                    .append('}');
        }
        return sb.append("]}").toString();
    }

    private String verifyRoots(Map<String, String> body, boolean full) {
        Optional<RootSession> one = session(body);
        List<RootSession> chosen = one.map(List::of).orElseGet(daemon::sessions);
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"action\":\"verified\",\"full\":")
                .append(full)
                .append(",\"roots\":[");
        boolean first = true;
        for (RootSession s : chosen) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"root\":").append(Json.quote(s.workspace().root().toString()));
            try {
                Verifier.Report r = s.verify(full);
                sb.append(",\"ok\":")
                        .append(r.ok())
                        .append(",\"full\":")
                        .append(r.full())
                        .append(",\"actors\":")
                        .append(r.actors())
                        .append(",\"commits\":")
                        .append(r.commits())
                        .append(",\"objects\":")
                        .append(r.objectsChecked())
                        .append(",\"files\":")
                        .append(r.filesChecked())
                        .append(",\"problems\":")
                        .append(Json.array(r.problems()));
            } catch (RuntimeException e) {
                sb.append(",\"ok\":false,\"full\":"
                                + full
                                + ",\"actors\":0,\"commits\":0,\"objects\":0,\"files\":0,\"problems\":")
                        .append(Json.array(List.of(String.valueOf(e.getMessage()))));
            }
            sb.append('}');
        }
        return sb.append("]}").toString();
    }

    private String repairRoots(Map<String, String> body) {
        Optional<RootSession> one = session(body);
        List<RootSession> chosen = one.map(List::of).orElseGet(daemon::sessions);
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"action\":\"repaired\",\"roots\":[");
        boolean first = true;
        for (RootSession s : chosen) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"root\":").append(Json.quote(s.workspace().root().toString()));
            try {
                Repairer.Report r = s.repair();
                sb.append(",\"ok\":")
                        .append(r.ok())
                        .append(",\"repaired\":")
                        .append(r.repaired())
                        .append(",\"skipped\":")
                        .append(r.skipped())
                        .append(",\"failed\":")
                        .append(r.failed())
                        .append(",\"notes\":")
                        .append(Json.array(r.notes()));
            } catch (RuntimeException e) {
                sb.append(",\"ok\":false,\"repaired\":0,\"skipped\":0,\"failed\":1,\"notes\":")
                        .append(Json.array(List.of(String.valueOf(e.getMessage()))));
            }
            sb.append('}');
        }
        return sb.append("]}").toString();
    }

    /** The program that serves the page: its version, and its commit when it was built from one. */
    private static String buildJson() {
        return "{\"version\":" + Json.quote(About.version()) + ",\"commit\":" + Json.quote(About.commit())
                + ",\"committed\":"
                + About.committed().map(at -> Json.quote(at.toString())).orElse("null") + "}";
    }

    private String statusJson(boolean published) {
        List<String> reply = daemon.handle("status-json");
        String status = reply.get(1);
        // Splice the UI's own fields in front of the daemon's object. 'published' is what the
        // page needs to know to offer signing out; the loopback page has nothing to sign out of.
        return "{\"ui\":{\"port\":" + port() + ",\"configDir\":" + Json.quote(configDir.toString())
                + ",\"peerAvailable\":" + SetupCheck.peerAvailable() + ",\"published\":" + published + ",\"build\":"
                + build + "},"
                + status.substring(1);
    }

    private String diagnosis(Map<String, String> body) throws IOException {
        var root = session(body).orElseThrow(() -> new IllegalArgumentException("root is required"));
        var result = daemon.diagnose(root, required(body, "path"));
        String routes = result.routes().stream()
                .map(route -> "{\"destination\":" + Json.quote(route.destination()) + ",\"state\":"
                        + Json.quote(route.state().name())
                        + ",\"blocker\":" + Json.quote(route.blocker().name()) + ",\"verified\":"
                        + Json.quote(
                                route.verified() == null
                                        ? null
                                        : route.verified().toString()) + "}")
                .collect(Collectors.joining(",", "[", "]"));
        return "{\"cause\":" + Json.quote(result.cause().name()) + ",\"pattern\":" + Json.quote(result.pattern())
                + ",\"routes\":" + routes + "}";
    }

    private String reviews(Map<String, String> query) throws IOException {
        var batches = new ArrayList<String>();
        String id = query.get("id");
        for (var session : session(query).map(List::of).orElseGet(daemon::sessions)) {
            var ws = session.workspace();
            for (var hold : ws.bulkReview().pending()) {
                if (id != null && !id.equals(hold.id())) continue;
                batches.add("{\"root\":" + Json.quote(ws.root().toString())
                        + ",\"id\":" + Json.quote(hold.id()) + ",\"direction\":"
                        + Json.quote(hold.direction().name())
                        + ",\"reason\":" + Json.quote(hold.reason()) + ",\"approved\":" + hold.approved()
                        + (id == null ? "" : ",\"paths\":" + Json.array(hold.paths())) + "}");
            }
        }
        return "{\"batches\":[" + String.join(",", batches) + "]}";
    }

    private static String conflictsJson(Optional<RootSession> session) {
        StringBuilder sb = new StringBuilder("{\"roots\":[");
        List<RootSession> chosen = session.map(List::of).orElse(List.of());
        boolean firstRoot = true;
        for (RootSession s : chosen) {
            if (!firstRoot) {
                sb.append(',');
            }
            firstRoot = false;
            sb.append("{\"root\":")
                    .append(Json.quote(s.workspace().root().toString()))
                    .append(",\"conflicts\":[");
            boolean firstConflict = true;
            for (Conflicts.Conflict c : s.conflicts()) {
                if (!firstConflict) {
                    sb.append(',');
                }
                firstConflict = false;
                sb.append("{\"path\":").append(Json.quote(c.path().value())).append(",\"sides\":[");
                boolean firstSide = true;
                for (Conflicts.Side side : c.sides()) {
                    if (!firstSide) {
                        sb.append(',');
                    }
                    firstSide = false;
                    sb.append("{\"version\":")
                            .append(Json.quote(side.representative().id().value()))
                            .append(",\"kind\":")
                            .append(Json.quote(side.representative().kind().name()))
                            .append(",\"actor\":")
                            .append(Json.quote(
                                    side.representative().dot().actor().value()))
                            .append(",\"members\":")
                            .append(side.members())
                            .append(",\"atPath\":")
                            .append(side.presentedAtPath())
                            .append(",\"copy\":")
                            .append(side.artifactPath().map(Json::quote).orElse("null"))
                            .append(",\"description\":")
                            .append(Json.quote(side.describe()))
                            .append('}');
                }
                sb.append("]}");
            }
            sb.append("]}");
        }
        return sb.append("]}").toString();
    }

    /** Whether {@code folder} is a syncr root and whether leftover daemon secrets exist for it. */
    private String inspectRoot(String folder) {
        Path path = Path.of(folder).toAbsolutePath().normalize();
        boolean syncr = io.fginc.syncr.engine.Config.exists(path);
        io.fginc.syncr.engine.Roots.Entry located = io.fginc.syncr.engine.FolderSetup.locate(configDir, path);
        String provider = "null";
        if (syncr) {
            provider = Json.quote(io.fginc.syncr.engine.Config.load(path).providerId());
        }
        return "{\"folder\":" + Json.quote(path.toString()) + ",\"syncr\":" + syncr + ",\"providerId\":" + provider
                + ",\"hasPassphrase\":" + located.passphraseFile().isPresent() + ",\"hasCredentials\":"
                + located.credentialsFile().isPresent() + "}";
    }

    private java.nio.file.Path rootOf(Map<String, String> params) {
        return session(params)
                .orElseThrow(() -> new IllegalArgumentException("root is required"))
                .workspace()
                .root();
    }

    /** A root's rules, and what they come to on the folder as it stands right now. */
    private String ignoreJson(java.nio.file.Path root) throws IOException {
        java.nio.file.Path file = root.resolve(io.fginc.syncr.filesystem.IgnoreRules.FILE_NAME);
        boolean present = java.nio.file.Files.isRegularFile(file);
        // Reading the panel must not create the file: a folder syncing everything is a state the
        // user may have chosen, and opening a page is not a decision to change it.
        String text = present ? java.nio.file.Files.readString(file, StandardCharsets.UTF_8) : "";
        return ignoreJson(root, text, present, "");
    }

    private String ignoreJson(java.nio.file.Path root, String text, boolean present, String pending)
            throws IOException {
        IgnoreRules rules = StorePlacement.leavingOutStore(IgnoreRules.parse(text), root);
        IgnoreRules before = pending.isEmpty() ? rules : StorePlacement.leavingOutStore(IgnoreRules.load(root), root);
        var changes = IgnorePreview.compare(root, before, rules);
        var preview = changes.preview();
        return "{\"root\":" + Json.quote(root.toString()) + ",\"text\":" + Json.quote(text) + ",\"present\":"
                + present + ",\"defaults\":"
                + io.fginc.syncr.filesystem.IgnoreDefaults.TEXT.equals(text) + ",\"defaultsText\":"
                + Json.quote(io.fginc.syncr.filesystem.IgnoreDefaults.TEXT) + ",\"pending\":"
                + Json.quote(pending) + ",\"files\":" + preview.files() + ",\"bytes\":" + preview.bytes()
                + ",\"excluded\":" + preview.excluded() + ",\"named\":" + Json.array(preview.named())
                + ",\"truncated\":" + preview.truncated()
                + ",\"added\":" + changes.added().count() + ",\"includedPaths\":"
                + Json.array(changes.added().examples())
                + ",\"removed\":" + changes.removed().count() + ",\"excludedPaths\":"
                + Json.array(changes.removed().examples())
                + ",\"unreadable\":" + changes.unreadable() + "}";
    }

    /** What the rules in the box would do, on this folder, before they are anyone's rules. */
    private String previewIgnore(Map<String, String> body) throws IOException {
        java.nio.file.Path root = rootOf(body);
        String text = body.getOrDefault("text", "");
        return ignoreJson(
                root,
                text,
                java.nio.file.Files.isRegularFile(root.resolve(io.fginc.syncr.filesystem.IgnoreRules.FILE_NAME)),
                "preview");
    }

    /**
     * Writes a root's rules and applies them to the running daemon. The reload is the half that
     * is easy to leave out and impossible to notice: the scanner reads the file every pass, the
     * watcher only at its start, so a saved rule would govern what is published while the folder
     * went on being woken by the directory it excludes.
     */
    private String saveIgnore(Map<String, String> body) throws IOException {
        RootSession session = session(body).orElseThrow(() -> new IllegalArgumentException("root is required"));
        java.nio.file.Path root = session.workspace().root();
        io.fginc.syncr.filesystem.IgnoreRules.save(root, body.getOrDefault("text", ""));
        session.reloadIgnoreRules();
        return ignoreJson(root);
    }

    /** Hosts an existing syncr folder; leftover secrets are reused unless the form replaces them. */
    private String watchRoot(Map<String, String> body) throws IOException {
        Path folder = Path.of(required(body, "folder"));
        String passphrase = body.get("passphrase");
        Optional<char[]> pass =
                passphrase == null || passphrase.isBlank() ? Optional.empty() : Optional.of(passphrase.toCharArray());
        String providerId = io.fginc.syncr.engine.Config.exists(folder)
                ? io.fginc.syncr.engine.Config.load(folder).providerId()
                : "";
        io.fginc.syncr.engine.Roots.Entry entry = io.fginc.syncr.engine.FolderSetup.watch(
                configDir, folder, pass, BackendCatalog.secrets(providerId, body));
        RootSession session = daemon.addRoot(entry);
        return "{\"ok\":true,\"root\":" + Json.quote(session.workspace().root().toString()) + ",\"repository\":"
                + Json.quote(session.workspace().config().repoId().encoded()) + "}";
    }

    /**
     * The backend of a request about server trust, which must be one that pins
     * a server identity: the question means nothing for the others.
     */
    private static io.fginc.syncr.storage.spi.ServerTrust trustFor(Map<String, String> body) {
        String backend = body.containsKey("folder") ? providerOf(body.get("folder")) : required(body, "backend");
        Object factory = io.fginc.syncr.storage.spi.Providers.discover()
                .factory(backend)
                .orElseThrow(() -> new IllegalArgumentException("no backend named " + backend));
        if (factory instanceof io.fginc.syncr.storage.spi.ServerTrust trust) {
            return trust;
        }
        throw new IllegalArgumentException(backend + " does not pin a server identity");
    }

    /**
     * Where the server to ask about is named: the form being filled in, or the
     * configuration of a folder that is already a syncr root and cannot open.
     * Secrets are not read either way; a probe authenticates nothing.
     */
    private static Map<String, String> trustConfig(Map<String, String> body) {
        String folder = body.get("folder");
        if (folder != null && !folder.isBlank()) {
            Path path = Path.of(folder).toAbsolutePath().normalize();
            if (!io.fginc.syncr.engine.Config.exists(path)) {
                throw new IllegalArgumentException(path + " is not a syncr folder");
            }
            return io.fginc.syncr.engine.Config.load(path).providerConfig();
        }
        return BackendCatalog.split(required(body, "backend"), body).config();
    }

    private static String providerOf(String folder) {
        Path path = Path.of(folder).toAbsolutePath().normalize();
        if (!io.fginc.syncr.engine.Config.exists(path)) {
            throw new IllegalArgumentException(path + " is not a syncr folder");
        }
        return io.fginc.syncr.engine.Config.load(path).providerId();
    }

    private static String offerJson(io.fginc.syncr.storage.spi.ServerTrust.Offer offer) {
        StringBuilder sb = new StringBuilder("{\"host\":")
                .append(Json.quote(offer.host()))
                .append(",\"port\":")
                .append(offer.port())
                .append(",\"keyType\":")
                .append(Json.quote(offer.keyType()))
                .append(",\"fingerprint\":")
                .append(Json.quote(offer.fingerprint()))
                .append(",\"store\":")
                .append(Json.quote(offer.store().toString()))
                .append(",\"status\":")
                .append(Json.quote(offer.status().name()))
                .append(",\"alreadyTrusted\":[");
        for (int i = 0; i < offer.alreadyTrusted().size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(Json.quote(offer.alreadyTrusted().get(i)));
        }
        return sb.append("]}").toString();
    }

    private String addRoot(Map<String, String> body) throws IOException {
        String folder = required(body, "folder");
        String backend = required(body, "backend");
        String passphrase = required(body, "passphrase");
        String mode = body.getOrDefault("mode", "init");
        Optional<io.fginc.syncr.crypto.Identifier> repository = Optional.empty();
        if (mode.equals("connect")) {
            repository = Optional.of(io.fginc.syncr.crypto.Identifier.parse(required(body, "repository")));
        } else if (!mode.equals("init")) {
            throw new IllegalArgumentException("mode must be init or connect");
        }
        BackendCatalog.Split split = BackendCatalog.bind(backend, body, false, true);
        int objectSize = io.fginc.syncr.crypto.WireSize.DEFAULT;
        if (body.get("objectSize") != null && !body.get("objectSize").isBlank()) {
            objectSize = Integer.parseInt(body.get("objectSize").trim());
        }
        io.fginc.syncr.engine.FolderSetup.Result result = io.fginc.syncr.engine.FolderSetup.perform(
                configDir,
                new io.fginc.syncr.engine.FolderSetup.Request(
                        Path.of(folder),
                        backend,
                        split.config(),
                        split.secrets(),
                        passphrase.toCharArray(),
                        repository,
                        new io.fginc.syncr.crypto.WireSize(objectSize)));
        RootSession session = daemon.addRoot(result.entry());
        return "{\"ok\":true,\"root\":" + Json.quote(session.workspace().root().toString()) + ",\"repository\":"
                + Json.quote(result.repository().encoded()) + ",\"actor\":" + Json.quote(result.actor()) + "}";
    }

    private String logJson(Map<String, String> query) {
        EventLog.Page page = daemon.log()
                .page(
                        EventLog.Group.valueOf(
                                query.getOrDefault("group", "all").toUpperCase(java.util.Locale.ROOT)),
                        query.getOrDefault("root", ""),
                        query.getOrDefault("text", "").trim(),
                        Math.clamp(Integer.parseInt(query.getOrDefault("limit", "200")), 1, 2000));
        StringBuilder sb = new StringBuilder("{\"more\":").append(page.more()).append(",\"events\":[");
        boolean first = true;
        for (EventLog.Event e : page.events()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"id\":")
                    .append(e.id())
                    .append(",\"at\":")
                    .append(Json.quote(e.at().toString()))
                    .append(",\"type\":")
                    .append(Json.quote(e.type().name()))
                    .append(",\"root\":")
                    .append(Json.quote(e.root()))
                    .append(",\"path\":")
                    .append(Json.quote(e.path()))
                    .append(",\"remote\":")
                    .append(e.remote())
                    .append(",\"detail\":")
                    .append(Json.quote(e.detail()))
                    .append('}');
        }
        return sb.append("]}").toString();
    }

    private static String historyJson(RootSession s, String path) {
        StringBuilder sb =
                new StringBuilder("{\"path\":").append(Json.quote(path)).append(",\"versions\":[");
        boolean first = true;
        for (io.fginc.syncr.engine.History.Entry e : s.history(new RepositoryPath(path))) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"version\":")
                    .append(Json.quote(e.version().id().value()))
                    .append(",\"head\":")
                    .append(e.head())
                    .append(",\"atPath\":")
                    .append(e.atPath())
                    .append(",\"kind\":")
                    .append(Json.quote(e.kind().name()))
                    .append(",\"size\":")
                    .append(e.size())
                    .append(",\"actor\":")
                    .append(Json.quote(e.actor()))
                    .append(",\"sequence\":")
                    .append(e.sequence())
                    .append(",\"mtime\":")
                    .append(e.mtime().map(String::valueOf).orElse("null"))
                    .append(",\"parents\":")
                    .append(Json.array(
                            e.parents().stream().map(VersionId::value).toList()))
                    .append('}');
        }
        return sb.append("]}").toString();
    }

    private static String browseJson(RootSession s, Optional<RepositoryPath> directory) {
        io.fginc.syncr.engine.Browser.Listing listing = s.browse(directory);
        StringBuilder sb = new StringBuilder("{\"root\":")
                .append(Json.quote(s.workspace().root().toString()))
                .append(",\"path\":")
                .append(Json.quote(directory.map(RepositoryPath::value).orElse("")))
                .append(",\"localDirectory\":")
                .append(listing.localDirectory())
                .append(",\"entries\":[");
        boolean first = true;
        for (io.fginc.syncr.engine.Browser.Entry e : listing.entries()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"name\":")
                    .append(Json.quote(e.name()))
                    .append(",\"path\":")
                    .append(Json.quote(e.path().value()))
                    .append(",\"kind\":")
                    .append(Json.quote(e.kind().name()))
                    .append(",\"local\":")
                    .append(e.local())
                    .append(",\"size\":")
                    .append(e.size())
                    .append(",\"mtime\":")
                    .append(e.mtime().map(String::valueOf).orElse("null"))
                    .append(",\"state\":")
                    .append(Json.quote(e.state().name()))
                    .append(",\"versions\":")
                    .append(e.versions())
                    .append('}');
        }
        return sb.append("]}").toString();
    }

    private static String conflictReviewJson(io.fginc.syncr.engine.ConflictReview review) {
        var sb = new StringBuilder("{\"revision\":")
                .append(Json.quote(review.revision()))
                .append(",\"keep\":")
                .append(Json.quote(review.keep().value()))
                .append(",\"copy\":")
                .append(review.copy().map(p -> Json.quote(p.value())).orElse("null"))
                .append(",\"sides\":[");
        for (var side : review.sides()) {
            if (side != review.sides().getFirst()) sb.append(',');
            var v = side.version();
            sb.append("{\"version\":")
                    .append(Json.quote(v.id().value()))
                    .append(",\"actor\":")
                    .append(Json.quote(v.dot().actor().value()))
                    .append(",\"size\":")
                    .append(v.content() == null ? "null" : v.content().length())
                    .append(",\"mtime\":")
                    .append(Optional.ofNullable(v.attributes().entries().get("mtime"))
                            .map(Long::valueOf)
                            .orElse(null))
                    .append(",\"text\":")
                    .append(side.text().map(Json::quote).orElse("null"))
                    .append('}');
        }
        return sb.append("]}").toString();
    }

    private static String outcomeJson(Resolver.Outcome o) {
        return "{\"ok\":true,\"path\":" + Json.quote(o.path().value()) + ",\"resolution\":"
                + Json.quote(o.resolution().value()) + ",\"parents\":" + o.parents() + ",\"commit\":" + o.seq() + "}";
    }

    private void serveStatic(HttpExchange x, String name) throws IOException {
        serveStatic(x, name, null);
    }

    private void serveStatic(HttpExchange x, String name, String session) throws IOException {
        if (name.contains("..") || name.contains("/")) {
            text(x, 404, "not found");
            return;
        }
        try (InputStream in = WebUi.class.getResourceAsStream(name)) {
            if (in == null) {
                text(x, 404, "not found");
                return;
            }
            byte[] bytes = in.readAllBytes();
            if (session != null) {
                // A fixed alphabet (base64url), consumed immediately by dom.js. No session in
                // a URL or cookie: cookies are sent to unrelated services on other ports.
                bytes = new String(bytes, StandardCharsets.UTF_8)
                        .replace("</head>", "<meta name=\"syncr-session\" content=\"" + session + "\"></head>")
                        .getBytes(StandardCharsets.UTF_8);
            }
            String type = name.endsWith(".html")
                    ? "text/html; charset=utf-8"
                    : name.endsWith(".js")
                            ? "text/javascript; charset=utf-8"
                            : name.endsWith(".css") ? "text/css; charset=utf-8" : "application/octet-stream";
            x.getResponseHeaders().add("Content-Type", type);
            x.getResponseHeaders().add("Cache-Control", "no-store");
            x.getResponseHeaders().add("X-Content-Type-Options", "nosniff");
            x.getResponseHeaders()
                    .add("Content-Security-Policy", "default-src 'self'; img-src 'self' data:; frame-ancestors 'none'");
            x.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = x.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    private static void json(HttpExchange x, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        x.getResponseHeaders().add("Cache-Control", "no-store");
        x.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = x.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void text(HttpExchange x, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
        x.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = x.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        daemon.uiLogin(null);
        server.stop(0);
        local.clear();
        sessions.clear();
        pendingLogins.values().forEach(p -> p.authorization().token().cancel(false));
        pendingLogins.clear();
        try {
            Files.deleteIfExists(configDir.resolve(URL_FILE));
            Files.deleteIfExists(configDir.resolve(ORIGINS_FILE));
        } catch (IOException ignored) {
            // stale file; rewritten at the next start
        }
    }

    /** Minimal JSON encoding for the few shapes the API emits. */
    static final class Json {
        private Json() {}

        static String quote(String s) {
            if (s == null) {
                return "null";
            }
            StringBuilder sb = new StringBuilder("\"");
            for (char c : s.toCharArray()) {
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
            return sb.append('"').toString();
        }

        static String array(List<String> items) {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < items.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(quote(items.get(i)));
            }
            return sb.append(']').toString();
        }
    }

    /** Pairing state as the page needs it: who is waiting, and where to introduce. */
    private String peerJson() {
        List<String> lines = daemon.handle("peer-pending");
        StringBuilder pending = new StringBuilder("[");
        String pairing = null;
        boolean configured = !lines.isEmpty() && lines.getFirst().equals("OK");
        for (String line : lines.subList(Math.min(1, lines.size()), lines.size())) {
            if (line.startsWith("pairing ")) {
                pairing = line.substring("pairing ".length());
            } else if (line.startsWith("device=")) {
                Map<String, String> fields = new LinkedHashMap<>();
                for (String pair : line.split(" ")) {
                    int equals = pair.indexOf('=');
                    if (equals > 0) fields.put(pair.substring(0, equals), pair.substring(equals + 1));
                }
                if (pending.length() > 1) pending.append(',');
                pending.append("{\"device\":")
                        .append(Json.quote(fields.getOrDefault("device", "")))
                        .append(",\"actor\":")
                        .append(Json.quote(fields.getOrDefault("actor", "")))
                        .append(",\"repo\":")
                        .append(Json.quote(fields.getOrDefault("repo", "")))
                        .append('}');
            }
        }
        pending.append(']');
        return "{\"configured\":" + configured + ",\"pairing\":" + (pairing == null ? "null" : Json.quote(pairing))
                + ",\"pending\":" + pending + "}";
    }

    /**
     * What is on this network, as the nearby panel needs it (SYN-061).
     *
     * <p>Three different empty answers are three different sentences, and a panel that rendered
     * all of them as a blank list would be reporting a fault it has not got: P2P is not configured
     * at all, this device is not answering probes, or nobody answered. The flags are here so the
     * page can say which.
     */
    private String nearbyJson(Map<String, String> params, char[] passphrase) throws IOException {
        boolean configured = daemon.peerRuntime().isPresent();
        StringBuilder sb = new StringBuilder("{\"configured\":")
                .append(configured)
                .append(",\"answering\":")
                .append(daemon.answeringDiscovery())
                .append(",\"opened\":")
                .append(passphrase != null)
                .append(",\"devices\":[");
        if (configured) {
            long seconds = 3;
            String asked = params.getOrDefault("seconds", "").trim();
            if (!asked.isEmpty()) {
                try {
                    seconds = Long.parseLong(asked);
                } catch (NumberFormatException notANumber) {
                    throw new IllegalArgumentException("seconds: " + asked + " is not a number", notANumber);
                }
            }
            boolean first = true;
            for (Daemon.Nearby device : daemon.browseNearby(Duration.ofSeconds(seconds), passphrase)) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append("{\"device\":")
                        .append(Json.quote(device.device()))
                        .append(",\"label\":")
                        .append(Json.quote(device.label()))
                        .append(",\"address\":")
                        .append(Json.quote(device.address()))
                        .append(",\"pairing\":")
                        .append(device.pairing().map(Json::quote).orElse("null"))
                        .append(",\"route\":")
                        .append(Json.quote(device.route()))
                        .append(",\"offers\":[");
                for (int i = 0; i < device.offers().size(); i++) {
                    Daemon.NearbyOffer offer = device.offers().get(i);
                    if (i > 0) {
                        sb.append(',');
                    }
                    sb.append("{\"label\":")
                            .append(Json.quote(offer.label()))
                            .append(",\"invite\":")
                            .append(offer.invite().map(Json::quote).orElse("null"))
                            .append('}');
                }
                sb.append("]}");
            }
        }
        return sb.append("]}").toString();
    }

    /**
     * The same browse, with the passphrase that opens an offer. The characters are wiped as soon
     * as the seals have been tried: they came out of a form field and have no business outliving
     * the request they arrived in.
     */
    private String browseWithPassphrase(Map<String, String> body) throws IOException {
        char[] passphrase = required(body, "passphrase").toCharArray();
        try {
            return nearbyJson(body, passphrase);
        } finally {
            java.util.Arrays.fill(passphrase, '\0');
        }
    }

    /**
     * What this device is offering and for how much longer. The daemon prints one armed offer per
     * line as {@code offer <root> (<label>) for <n>s more}; the remaining time is the half that
     * matters, because an armed offer is also an open pairing window.
     */
    private String offersJson() {
        List<String> lines = daemon.handle("peer-offers");
        StringBuilder sb = new StringBuilder("{\"configured\":")
                .append(daemon.peerRuntime().isPresent())
                .append(",\"answering\":")
                .append(daemon.answeringDiscovery())
                .append(",\"offers\":[");
        java.util.regex.Pattern armed = java.util.regex.Pattern.compile("^offer (.*) \\((.*)\\) for (\\d+)s more$");
        boolean first = true;
        for (String line : lines.subList(Math.min(1, lines.size()), lines.size())) {
            java.util.regex.Matcher m = armed.matcher(line);
            if (!m.matches()) {
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"root\":")
                    .append(Json.quote(m.group(1)))
                    .append(",\"label\":")
                    .append(Json.quote(m.group(2)))
                    .append(",\"seconds\":")
                    .append(Long.parseLong(m.group(3)))
                    .append('}');
        }
        return sb.append("]}").toString();
    }

    /**
     * The directories inside one directory, so a folder can be chosen by
     * clicking rather than typed from memory. Names only: no file contents and
     * no sizes, and nothing is opened.
     *
     * <p>This reads outside any repository, which is new for this interface.
     * It is no more than the daemon already does on request — it will create a
     * root at any path it is given — and it is behind the same token; what it
     * adds is the ability to see a directory's name before naming it, which is
     * the difference between choosing a folder and guessing at one. A path it
     * cannot read is reported as empty rather than as an error, so an
     * unreadable directory in the middle of a listing does not stop the walk.
     */
    private String foldersJson(String asked) throws IOException {
        Path here = asked == null || asked.isBlank()
                ? Path.of(System.getProperty("user.home"))
                : Path.of(asked).toAbsolutePath().normalize();
        // The field this opens from usually holds a folder that does not exist
        // yet, because creating one is the point. Walking up to the nearest
        // directory that does opens the picker where that name would go,
        // rather than refusing and showing nothing.
        while (!Files.isDirectory(here)) {
            Path up = here.getParent();
            if (up == null) {
                here = Path.of(System.getProperty("user.home"));
                break;
            }
            here = up;
        }
        StringBuilder sb = new StringBuilder("{\"path\":").append(Json.quote(here.toString()));
        Path up = here.getParent();
        sb.append(",\"parent\":").append(up == null ? "null" : Json.quote(up.toString()));
        sb.append(",\"entries\":[");
        java.util.List<Path> children = new java.util.ArrayList<>();
        try (java.util.stream.Stream<Path> listing = Files.list(here)) {
            listing.filter(child -> Files.isDirectory(child)
                            && !child.getFileName().toString().startsWith("."))
                    .forEach(children::add);
        } catch (IOException | RuntimeException unreadable) {
            // A directory this user cannot list is an empty one to the picker.
            children.clear();
        }
        children.sort(java.util.Comparator.comparing(
                child -> child.getFileName().toString().toLowerCase(java.util.Locale.ROOT)));
        boolean first = true;
        for (Path child : children) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"name\":")
                    .append(Json.quote(child.getFileName().toString()))
                    .append(",\"path\":")
                    .append(Json.quote(child.toString()))
                    .append('}');
        }
        return sb.append("]}").toString();
    }

    /**
     * The address another device on this network would dial to reach here.
     *
     * <p>A site-local IPv4 on an interface that is up and is not loopback or a
     * point-to-point tunnel. Loopback is the fallback rather than the default:
     * it makes a folder that pairs with another daemon on this machine, which
     * is worth something, and it is honest about reaching nothing else.
     */
    private static String localAddress() {
        try {
            java.util.List<java.net.NetworkInterface> interfaces =
                    java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces());
            for (java.net.NetworkInterface each : interfaces) {
                if (!each.isUp() || each.isLoopback() || each.isPointToPoint() || each.isVirtual()) {
                    continue;
                }
                for (java.net.InetAddress candidate : java.util.Collections.list(each.getInetAddresses())) {
                    if (candidate instanceof java.net.Inet4Address && candidate.isSiteLocalAddress()) {
                        return candidate.getHostAddress();
                    }
                }
            }
        } catch (java.net.SocketException noInterfaces) {
            // Fall through: loopback still pairs two daemons on this machine.
        }
        return "127.0.0.1";
    }

    /**
     * A port nothing is listening on, for a person who did not want to pick
     * one. Between this and the daemon binding it something else could take
     * it, which is why the daemon's own refusal is still reported rather than
     * swallowed; the window is small and the alternative is asking everybody
     * to choose a number they have no way to choose well.
     */
    private static int freePort() throws IOException {
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    /**
     * host:port, refused here rather than after a folder exists. The daemon
     * parses it again when it binds; this only has to catch what a person
     * typed into a form.
     */
    private static void checkAddress(String address) {
        int colon = address.lastIndexOf(':');
        if (colon <= 0 || colon == address.length() - 1) {
            throw new IllegalArgumentException("an address is host:port, such as 0.0.0.0:4242");
        }
        int port;
        try {
            port = Integer.parseInt(address.substring(colon + 1));
        } catch (NumberFormatException notANumber) {
            throw new IllegalArgumentException("an address needs a port from 1 to 65535", notANumber);
        }
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException("an address needs a port from 1 to 65535");
        }
    }

    /** This installation's P2P device identity, created on first use. */
    private synchronized void deviceIdentity() throws IOException {
        Path file = io.fginc.syncr.engine.PeerConfiguration.identityFile(configDir);
        if (Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            io.fginc.syncr.engine.peer.PeerIdentity.create(file);
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException("cannot create the P2P device identity", e);
        }
    }

    /**
     * Creates a folder that syncs device to device with no storage location,
     * and hosts it here: the web interface's half of {@code syncr peer init}.
     *
     * <p>Until this existed the first device had to use a terminal before the
     * page could do anything at all — every other peer route needs a P2P
     * folder to already exist, so the interface could pair, offer and adopt
     * but never make the first one.
     *
     * <p>The daemon does the work itself rather than being asked to stand
     * aside for a command: it owns the runtime, so creating the repository and
     * hosting it are one step here, with nothing in between for a second
     * writer to reach.
     */
    private String initPeerFolder(Map<String, String> body) throws IOException {
        Path folder = Path.of(required(body, "folder"));
        char[] passphrase = required(body, "passphrase").toCharArray();
        int objectSize = io.fginc.syncr.crypto.WireSize.DEFAULT;
        String asked = body.getOrDefault("objectSize", "").trim();
        if (!asked.isEmpty()) {
            try {
                objectSize = Integer.parseInt(asked);
            } catch (NumberFormatException notANumber) {
                throw new IllegalArgumentException("objectSize: " + asked + " is not a number", notANumber);
            }
        }
        // Checked before anything is created. A folder is not undone by a
        // failure after it, so a mistyped port must not leave one behind with
        // an error for an answer.
        String address = body.getOrDefault("address", "").trim();
        // The listener belongs to the device. Changing it would invalidate previous invites.
        var existing = daemon.peerRuntime()
                .map(runtime -> runtime.configuration().listener())
                .filter(listener -> listener.enabled())
                .map(listener -> listener.address());
        if (existing.isPresent()) {
            if (!address.isEmpty() && !address.equals(existing.get())) {
                throw new IllegalArgumentException(
                        "This device already listens on " + existing.get()
                                + ". Leave the address blank or change it in Advanced, on a folder that syncs from device to device.");
            }
            address = existing.get();
        } else if (address.isEmpty()) {
            // Nobody should have to choose a port to sync their own folders.
            // This machine's own address and a free port, not 0.0.0.0: the
            // invite carries whatever is listening here, and an invite naming
            // 0.0.0.0 is one no other device can dial — the daemon refuses to
            // write it, so binding every interface would produce a folder that
            // cannot be shared at all.
            address = localAddress() + ":" + freePort();
        } else {
            checkAddress(address);
        }
        SecretPlacement.requireOutside(configDir, folder, List.of());
        StorePlacement.requireApart(configDir, folder);
        // This device's durable P2P identity, made before anything else so a
        // folder is never created against a device that cannot be reached.
        // `syncr peer init` does the same; a first run has no identity yet.
        deviceIdentity();
        io.fginc.syncr.engine.FolderSetup.Result result;
        try {
            result = io.fginc.syncr.engine.FolderSetup.performPeer(
                    configDir, folder, passphrase, new io.fginc.syncr.crypto.WireSize(objectSize));
        } finally {
            java.util.Arrays.fill(passphrase, '\0');
        }
        RootSession session = daemon.addRoot(result.entry());
        // A P2P folder on a daemon with no listening address is a folder no
        // other device can reach, and every other control in this section —
        // the invite, the pairing window, the offer — answers "P2P is not
        // configured" until one is set. Taking the address here means one
        // action produces something that works.
        java.util.List<String> said =
                existing.isPresent() ? java.util.List.of() : daemon.handle("peer-listen " + address);
        if (!said.isEmpty() && said.getFirst().startsWith("ERROR")) {
            throw new IllegalArgumentException(
                    said.getFirst().substring("ERROR".length()).trim());
        }
        String listener = Json.quote(address);
        return "{\"ok\":true,\"root\":" + Json.quote(session.workspace().root().toString()) + ",\"repository\":"
                + Json.quote(result.repository().encoded()) + ",\"actor\":" + Json.quote(result.actor())
                + ",\"listener\":" + listener + "}";
    }

    /**
     * Arms an offer for a hosted folder. A passphrase typed into the form is used in this process;
     * without one the daemon falls back to the file the root was registered with, which is the
     * ordinary case and the one that needs no secret in the request at all.
     */
    private String offerFolder(Map<String, String> body) {
        Path root = Path.of(required(body, "root"));
        String label = body.getOrDefault("label", "").trim();
        long seconds = 300;
        String asked = body.getOrDefault("seconds", "").trim();
        if (!asked.isEmpty()) {
            try {
                seconds = Long.parseLong(asked);
            } catch (NumberFormatException notANumber) {
                throw new IllegalArgumentException("seconds: " + asked + " is not a number", notANumber);
            }
        }
        String given = body.getOrDefault("passphrase", "");
        if (given.isEmpty()) {
            return reply(daemon.handle("peer-offer " + seconds + "\t" + label + "\t\t" + root));
        }
        char[] passphrase = given.toCharArray();
        try {
            return reply(daemon.offerNearby(root, label, Duration.ofSeconds(seconds), passphrase));
        } finally {
            java.util.Arrays.fill(passphrase, '\0');
        }
    }

    /**
     * Takes up a discovered offer: enrol this folder, introduce this device, and stop there. The
     * fingerprint in the answer is this device's own, and it is the value the other screen is
     * about to show — the page prints it because that comparison is the approval, and a panel that
     * hid it would turn a deliberate act into a click.
     */
    private String adopt(Map<String, String> body) throws IOException {
        char[] passphrase = required(body, "passphrase").toCharArray();
        io.fginc.syncr.engine.PeerAdoption.Introduced introduced;
        try {
            Path folder = Path.of(required(body, "folder"));
            String invite = required(body, "invite");
            String pairing = required(body, "pairing");
            io.fginc.syncr.engine.PeerInvite.decode(invite);
            checkAddress(pairing);
            SecretPlacement.requireOutside(configDir, folder, List.of());
            StorePlacement.requireApart(configDir, folder);
            deviceIdentity();
            introduced = daemon.adoptNearby(folder, invite, pairing, passphrase);
        } finally {
            java.util.Arrays.fill(passphrase, '\0');
        }
        return "{\"ok\":"
                + (introduced.outcome() == io.fginc.syncr.engine.PeerAdoption.Outcome.WAITING)
                + ",\"outcome\":"
                + Json.quote(introduced.outcome().name().toLowerCase(Locale.ROOT)) + ",\"folder\":"
                + Json.quote(introduced.folder().toString()) + ",\"device\":"
                + Json.quote(introduced.device()) + ",\"actor\":"
                + Json.quote(introduced.actor()) + ",\"peerDevice\":"
                + Json.quote(introduced.peerDevice()) + ",\"detail\":"
                + Json.quote(introduced.detail()) + "}";
    }

    /** The invite for one hosted folder, with the same symbol the terminal draws. */
    private String inviteJson(String folder) {
        List<String> reply = daemon.handle("peer-invite " + folder);
        if (reply.isEmpty() || !reply.getFirst().equals("OK") || reply.size() < 2) {
            String message =
                    reply.isEmpty() ? "no reply" : String.join(" ", reply).replaceFirst("^ERROR ", "");
            return "{\"error\":" + Json.quote(message) + "}";
        }
        String invite = reply.get(1);
        return "{\"invite\":" + Json.quote(invite) + ",\"svg\":"
                + Json.quote(io.fginc.syncr.engine.QrCode.svg(invite.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                + "}";
    }

    /**
     * A daemon reply as {ok, lines}; the page shows the lines it does not understand.
     *
     * <p>Only the status marker is dropped, never what is beside it. Most verbs answer {@code OK}
     * and then their detail, but a few say {@code OK <detail>} on the one line and a refusal puts
     * its reason there and nowhere else. Taking the whole first line away left those with a
     * failure and nothing to report about it, which reads in the page as a button that does
     * nothing at all.
     */
    private static String reply(List<String> lines) {
        if (lines.isEmpty()) {
            return "{\"ok\":false,\"lines\":[]}";
        }
        String status = lines.getFirst();
        boolean ok = status.equals("OK") || status.startsWith("OK ");
        List<String> rest = new ArrayList<>(lines.subList(1, lines.size()));
        if (!ok) {
            rest.addFirst(status.replaceFirst("^ERROR ", ""));
        } else if (status.length() > 3) {
            rest.addFirst(status.substring(3));
        }
        return "{\"ok\":" + ok + ",\"lines\":" + Json.array(rest) + "}";
    }
}
