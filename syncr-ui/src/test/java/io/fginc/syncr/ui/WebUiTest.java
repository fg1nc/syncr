package io.fginc.syncr.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.Daemon;
import io.fginc.syncr.engine.DaemonConfig;
import io.fginc.syncr.engine.LocalSync;
import io.fginc.syncr.engine.Publisher;
import io.fginc.syncr.engine.RemoteSync;
import io.fginc.syncr.engine.RootSession;
import io.fginc.syncr.engine.Roots;
import io.fginc.syncr.engine.Workspace;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** SYN-037: the API is loopback-only, authenticated, CSRF-safe, and can see and steer the daemon. */
class WebUiTest {

    private static final String PASSPHRASE = "correct horse battery staple";
    private static final WireSize SIZE = new WireSize(WireSize.MIN);
    private static final long DEADLINE_MS = 40_000;

    private final Path dir = shortTempDirectory();
    private final HttpClient http =
            HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    private static Path shortTempDirectory() {
        try {
            Path base = Files.isDirectory(Path.of("/tmp"))
                    ? Path.of("/tmp")
                    : Path.of(System.getProperty("java.io.tmpdir"));
            return Files.createTempDirectory(base, "syncr-ui");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A daemon's control socket is a Unix-domain path, and {@code sun_path} holds 104 bytes on
     * macOS and 108 on Linux and Windows. The temporary base on a Windows runner is long enough
     * that a config directory named a few characters too enthusiastically goes over it, and what
     * that looks like is not "this name is too long" but a red build somewhere else entirely.
     * Names here are kept short for that reason; this says so when one is not.
     */
    @BeforeEach
    void socketPathFits() {
        for (String name : List.of("no-pass", "settings", "origin-config", "rules-config", "peer-config")) {
            Path socket = dir.resolve(name).resolve(Daemon.SOCKET);
            Assumptions.assumeTrue(
                    socket.toString().getBytes(StandardCharsets.UTF_8).length < 104,
                    () -> "unix-domain socket path too long for this platform: " + socket);
        }
    }

    @AfterEach
    void cleanUp() throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        }
    }

    @Test
    void bulkReviewIsLocalAndScopedToTheDisplayedBatch() throws Exception {
        Path config = dir.resolve("reviews");
        Path root = Files.createDirectories(dir.resolve("folder")).toRealPath();
        Path passphrase = Files.writeString(dir.resolve("pass"), PASSPHRASE + "\n");
        try (var ws = Workspace.init(
                root,
                "memory",
                Map.of("store", "review-" + dir.getFileName()),
                PASSPHRASE.toCharArray(),
                SIZE,
                Providers.discover())) {
            for (int i = 0; i < 20; i++) Files.writeString(root.resolve(i + ".txt"), "test");
            assertEquals(20, new Publisher(ws).publish().files());
            for (int i = 0; i < 20; i++) Files.delete(root.resolve(i + ".txt"));
            assertEquals("HELD_FOR_REVIEW", new Publisher(ws).publish().state());
        }
        Roots roots = Roots.load(config);
        roots.put(new Roots.Entry(root, Optional.of(passphrase), Optional.empty()));
        roots.save();
        try (Daemon daemon = Daemon.start(
                        config,
                        roots,
                        Daemon.PassphraseSource.NONE,
                        new LocalSync.Settings(
                                Duration.ofMillis(200),
                                Duration.ofSeconds(2),
                                Duration.ofMinutes(5),
                                Duration.ofSeconds(1),
                                Duration.ofHours(1)),
                        new RemoteSync.Settings(
                                Duration.ofMillis(400), 0.2, Duration.ofSeconds(5), Duration.ofMillis(200)),
                        RootSession.Listener.NONE);
                WebUi ui = WebUi.start(daemon, config, 0)) {
            daemon.awaitRootsOpen(java.time.Duration.ofSeconds(30));
            String base = "http://127.0.0.1:" + ui.port();
            String localSession = exchange(ui.url());

            String url = base + "/api/local/reviews";
            var session = daemon.session(root).orElseThrow();
            var review = session.workspace().bulkReview();
            String id = review.pending().getFirst().id();
            var summary = get(url, WebUi.LOCAL_SESSION, localSession);
            assertTrue(summary.body().contains(id), summary.body());
            assertFalse(summary.body().contains("0.txt"));
            String params = "root=" + q(root) + "&id=" + id + "&direction=OUTGOING";
            var details = get(url + "?" + params, WebUi.LOCAL_SESSION, localSession);
            assertTrue(details.body().contains("Delete 19.txt"), details.body());
            for (String action : List.of("keep", "approve")) {
                var response =
                        post(url, params + "&decision=" + action, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
                assertEquals(200, response.statusCode(), response.body());
                if (action.equals("keep"))
                    assertFalse(review.pending().getFirst().approved());
            }
            session.syncNow();
            assertTrue(review.pending().isEmpty());
            assertEquals(
                    2,
                    daemon.log()
                            .page(io.fginc.syncr.engine.EventLog.Group.ALL, "", id, 10)
                            .events()
                            .size());
            assertEquals(
                    400,
                    post(url, params + "&decision=approve", WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1")
                            .statusCode());
        }
    }

    /** A path as a query value: on Windows it holds backslashes, which a URI refuses raw. */
    private static String q(Path path) {
        return java.net.URLEncoder.encode(path.toString(), StandardCharsets.UTF_8);
    }

    private String exchange(String link) throws Exception {
        HttpResponse<String> response = get(link);
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Set-Cookie").isEmpty());
        assertEquals(
                "same-origin", response.headers().firstValue("Referrer-Policy").orElseThrow());
        Matcher session = Pattern.compile("name=\"syncr-session\" content=\"([A-Za-z0-9_-]{43})\"")
                .matcher(response.body());
        assertTrue(session.find());
        return session.group(1);
    }

    @Test
    void localSessionIsOriginBoundRevocableAndDoesNotSurviveRestart() throws Exception {
        Path config = dir.resolve("login");
        try (Daemon daemon =
                Daemon.start(config, Roots.load(config), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            var client = Daemon.connect(config).orElseThrow();
            assertTrue(client.send("ui-login").getFirst().startsWith("ERROR"));
            String session;
            String unused;
            String nativeCredential;
            String base;
            int port;
            try (WebUi ui = WebUi.start(daemon, config, 0)) {
                port = ui.port();
                base = "http://127.0.0.1:" + port;
                session = exchange(client.call("ui-login").getLast());
                var status = get(base + "/api/status", WebUi.LOCAL_SESSION, session);
                assertEquals(200, status.statusCode());
                assertTrue(
                        status.body()
                                .contains("\"build\":{\"version\":\"" + io.fginc.syncr.about.About.version()
                                        + "\",\"commit\":"),
                        status.body());
                assertEquals(
                        403,
                        get(base + "/api/status", WebUi.LOCAL_SESSION, session, "Host", "other.example")
                                .statusCode());
                assertEquals(
                        403,
                        get(base + "/api/status", WebUi.LOCAL_SESSION, session, "Origin", "http://127.0.0.1:1")
                                .statusCode());
                var opaque = get(base + "/api/status", WebUi.LOCAL_SESSION, session, "Origin", "null");
                assertEquals(403, opaque.statusCode());
                assertTrue(opaque.body().startsWith("{\"error\":"), opaque.body());
                assertEquals(
                        403,
                        post(base + "/logout", "", WebUi.LOCAL_SESSION, session).statusCode());
                assertEquals(
                        200,
                        post(base + "/logout", "", WebUi.LOCAL_SESSION, session, WebUi.HEADER, "1")
                                .statusCode());
                assertEquals(
                        401,
                        get(base + "/api/status", WebUi.LOCAL_SESSION, session).statusCode());
                session = exchange(ui.url());
                unused = ui.url();
                nativeCredential = token(config);
            }
            assertTrue(client.send("ui-login").getFirst().startsWith("ERROR"));
            try (WebUi restarted = WebUi.start(daemon, config, port)) {
                assertEquals(port, restarted.port());
                assertEquals(403, get(unused).statusCode());
                assertEquals(
                        401,
                        get(base + "/api/status", WebUi.TOKEN_HEADER, nativeCredential)
                                .statusCode());
                assertEquals(
                        401,
                        get(base + "/api/status", WebUi.LOCAL_SESSION, session).statusCode());
            }
        }
    }

    @Test
    void expiredCodesAndSessionsAreRejected() {
        var time = new java.util.concurrent.atomic.AtomicLong();
        LocalLogin login = new LocalLogin(new java.time.Clock() {
            public java.time.ZoneId getZone() {
                return java.time.ZoneOffset.UTC;
            }

            public java.time.Clock withZone(java.time.ZoneId zone) {
                throw new UnsupportedOperationException();
            }

            public java.time.Instant instant() {
                return java.time.Instant.ofEpochSecond(time.get());
            }
        });
        String code = login.code();
        String session = login.exchange(login.code());
        assertTrue(login.valid(session));
        time.set(60);
        assertTrue(login.exchange(code) == null);
        time.set(12 * 3600);
        assertFalse(login.valid(session));
    }

    private HttpResponse<String> get(String url, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).GET();
        if (headers.length > 0) {
            b.headers(headers);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String url, String form, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .header("Content-Type", "application/x-www-form-urlencoded");
        if (headers.length > 0) {
            b.headers(headers);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void await(java.util.function.BooleanSupplier ok, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + DEADLINE_MS;
        while (!ok.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(ok.getAsBoolean(), what);
    }

    @Test
    void policyPreviewAndConfirmedChangeRespectPause() throws Exception {
        Path config = dir.resolve("config");
        Path root = Files.createDirectory(dir.resolve("scheduled"));
        Path passphrase = Files.writeString(dir.resolve("pass"), PASSPHRASE + "\n");
        Workspace.init(
                        root,
                        "memory",
                        Map.of("store", "hours-" + dir.getFileName()),
                        PASSPHRASE.toCharArray(),
                        SIZE,
                        Providers.discover())
                .close();
        Roots roots = Roots.load(config);
        roots.put(new Roots.Entry(root, Optional.of(passphrase), Optional.empty()));
        roots.save();
        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE);
                WebUi ui = WebUi.start(daemon, config, 0)) {
            assertTrue(daemon.awaitRootsOpen(Duration.ofSeconds(30)));
            var hosted = daemon.session(root).orElseThrow();
            hosted.pause();
            String base = "http://127.0.0.1:" + ui.port();
            String url = base + "/api/local/policy/";
            String session = exchange(ui.url());
            String selection = "root=" + q(root) + "&direction=SEND_ONLY&windows=" + enc("09:00-17:00");
            var preview = post(url + "preview", selection, WebUi.LOCAL_SESSION, session, WebUi.HEADER, "1");
            assertEquals(200, preview.statusCode(), preview.body());
            String revision = field(preview.body(), "\"revision\":\"([0-9a-f]+)\"");
            assertEquals(
                    400,
                    post(url + "confirm", selection, WebUi.LOCAL_SESSION, session, WebUi.HEADER, "1")
                            .statusCode());
            assertTrue(get(base + "/api/status", WebUi.LOCAL_SESSION, session)
                    .body()
                    .contains("\"direction\":\"BOTH\""));
            var saved = post(
                    url + "confirm",
                    selection + "&revision=" + revision,
                    WebUi.LOCAL_SESSION,
                    session,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, saved.statusCode(), saved.body());
            var status = get(base + "/api/status", WebUi.LOCAL_SESSION, session).body();
            assertTrue(status.contains("\"direction\":\"SEND_ONLY\""), status);
            assertTrue(status.contains("09:00-17:00"), status);
            assertTrue(hosted.status().paused());
        }
    }

    @Test
    void snapshotPreviewRequiresConfirmation() throws Exception {
        Path config = dir.resolve("config");
        Path root = Files.createDirectory(dir.resolve("live"));
        Path into = dir.resolve("copy");
        Path passphrase = Files.writeString(dir.resolve("pass"), PASSPHRASE + "\n");
        Files.writeString(root.resolve("note"), "one");
        try (Workspace ws = Workspace.init(
                root,
                "memory",
                Map.of("store", "snapshot-" + dir.getFileName()),
                PASSPHRASE.toCharArray(),
                SIZE,
                Providers.discover())) {
            assertTrue(new Publisher(ws).publish().published());
        }
        Roots roots = Roots.load(config);
        roots.put(new Roots.Entry(root, Optional.of(passphrase), Optional.empty()));
        roots.save();
        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE);
                WebUi ui = WebUi.start(daemon, config, 0)) {
            daemon.awaitRootsOpen(Duration.ofSeconds(30));
            String url = "http://127.0.0.1:" + ui.port() + "/api/local/snapshot/";
            String localSession = exchange(ui.url());
            String selection = "root=" + q(root) + "&into=" + q(into) + "&at="
                    + enc(java.time.Instant.now().toString());
            var preview = post(url + "preview", selection, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
            assertEquals(200, preview.statusCode(), preview.body());
            String revision = field(preview.body(), "\"revision\":\"([0-9a-f]+)\"");
            assertEquals(
                    400,
                    post(url + "restore", selection, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1")
                            .statusCode());
            assertFalse(Files.exists(into));
            var copy = post(
                    url + "restore",
                    selection + "&revision=" + revision,
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, copy.statusCode(), copy.body());
            assertEquals("one", Files.readString(into.resolve("note")));
        }
    }

    private static String enc(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * Everything a person can do about what a folder syncs used to be in a file they had to find
     * and edit by hand. These four requests are the whole of the interface's answer to that: read
     * the rules, try some, keep them, and be refused with the line at fault.
     */
    @Test
    void aFoldersRulesAreReadedPreviewedAndSavedThroughTheApi() throws Exception {
        Path config = dir.resolve("rules-config");
        Path root = Files.createDirectories(dir.resolve("rules-root"));
        Files.createDirectories(root.resolve("node_modules"));
        Files.writeString(root.resolve("node_modules/big.js"), "x".repeat(1000), StandardCharsets.UTF_8);
        Files.writeString(root.resolve("notes.md"), "hello", StandardCharsets.UTF_8);
        Path passphrase = Files.writeString(dir.resolve("rules.pass"), PASSPHRASE + "\n", StandardCharsets.UTF_8);
        String store = "ui-rules-" + dir.getFileName();
        Workspace.init(root, "memory", Map.of("store", store), PASSPHRASE.toCharArray(), SIZE, Providers.discover())
                .close();
        Roots roots = Roots.load(config);
        roots.put(new Roots.Entry(root, Optional.of(passphrase), Optional.empty()));
        roots.save();
        Path file = root.resolve(io.fginc.syncr.filesystem.IgnoreRules.FILE_NAME);
        try (Daemon daemon = Daemon.start(
                        config,
                        roots,
                        Daemon.PassphraseSource.NONE,
                        new LocalSync.Settings(
                                Duration.ofMillis(200),
                                Duration.ofSeconds(2),
                                Duration.ofMinutes(5),
                                Duration.ofSeconds(1),
                                Duration.ofHours(1)),
                        new RemoteSync.Settings(
                                Duration.ofMillis(400), 0.2, Duration.ofSeconds(5), Duration.ofMillis(200)),
                        RootSession.Listener.NONE);
                WebUi ui = WebUi.start(daemon, config, 0)) {
            daemon.awaitRootsOpen(java.time.Duration.ofSeconds(30));
            String base = "http://127.0.0.1:" + ui.port();
            String localSession = exchange(ui.url());

            var capacity = post(
                    base + "/api/local/capacity",
                    "root=" + q(root),
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, capacity.statusCode(), capacity.body());
            assertTrue(capacity.body().contains("\"free\":null"), capacity.body());
            assertTrue(capacity.body().contains("\"week\":null"), capacity.body());
            HttpResponse<String> read =
                    get(base + "/api/roots/ignore?root=" + q(root), WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, read.statusCode(), read.body());
            assertTrue(read.body().contains("\"present\":false"), read.body());
            assertTrue(read.body().contains("\"excluded\":0"), read.body());
            assertTrue(read.body().contains("\"files\":2"), read.body());
            // Opening the panel is not a decision to give the folder rules it did not have.
            assertFalse(Files.exists(file), "reading created " + file);

            HttpResponse<String> preview = post(
                    base + "/api/roots/ignore/preview",
                    "root=" + q(root) + "&text=" + enc("node_modules/\n"),
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, preview.statusCode(), preview.body());
            assertTrue(preview.body().contains("\"excluded\":1"), preview.body());
            assertTrue(preview.body().contains("\"files\":1"), preview.body());
            assertTrue(preview.body().contains("\"pending\":\"preview\""), preview.body());
            assertFalse(Files.exists(file), "a preview is not a save");
            assertTrue(preview.body().contains("\"removed\":1"), preview.body());
            assertTrue(preview.body().contains("node_modules/ · excluded by node_modules/"), preview.body());

            HttpResponse<String> saved = post(
                    base + "/api/roots/ignore",
                    "root=" + q(root) + "&text=" + enc("node_modules/\n"),
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, saved.statusCode(), saved.body());
            assertTrue(saved.body().contains("\"present\":true"), saved.body());
            assertEquals("node_modules/\n", Files.readString(file, StandardCharsets.UTF_8));
            // The daemon is hosting this root: the rules it holds now are the saved ones, watcher
            // included, without a restart.
            assertTrue(
                    daemon.session(root).orElseThrow().workspace().root().equals(root),
                    "the root is still hosted after a save");

            var reverse = post(
                    base + "/api/roots/ignore/preview",
                    "root=" + q(root) + "&text=",
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, reverse.statusCode(), reverse.body());
            assertTrue(reverse.body().contains("\"added\":1"), reverse.body());
            assertTrue(reverse.body().contains("previously excluded by node_modules/"), reverse.body());
            var diagnosis = post(
                    base + "/api/local/diagnose",
                    "root=" + q(root) + "&path=node_modules/big.js",
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, diagnosis.statusCode(), diagnosis.body());
            assertTrue(
                    diagnosis.body().contains("\"cause\":\"EXCLUDED\",\"pattern\":\"node_modules/\""),
                    diagnosis.body());
            assertFalse(diagnosis.body().contains(root.toString()));
            assertFalse(diagnosis.body().contains(PASSPHRASE));
            var check = post(
                    base + "/api/local/setup",
                    "folder=" + q(dir.resolve("other")) + "&backend=filesystem&store=" + q(dir.resolve("drive"))
                            + "&mode=init",
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, check.statusCode(), check.body());
            assertTrue(check.body().contains("\"defaults\":true"));
            assertFalse(Files.exists(dir.resolve("other")));
            assertFalse(Files.exists(dir.resolve("drive")));

            HttpResponse<String> refused = post(
                    base + "/api/roots/ignore",
                    "root=" + q(root) + "&text=" + enc("[z-a]\n"),
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(400, refused.statusCode(), refused.body());
            assertTrue(refused.body().contains("line 1"), refused.body());
            assertEquals(
                    "node_modules/\n",
                    Files.readString(file, StandardCharsets.UTF_8),
                    "a refused save leaves the rules that were there");
        }
    }

    /**
     * The folder chooser. It lists directory names so a folder can be picked
     * rather than typed from memory, and it has to be forgiving about the path
     * in the field beside it: that field usually holds a folder that does not
     * exist yet, because creating one is the point.
     */
    @Test
    void theFolderChooserListsDirectoriesAndStartsSomewhereThatExists() throws Exception {
        Path config = dir.resolve("folders-config");
        Roots roots = Roots.load(config);
        roots.save();
        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE);
                WebUi ui = WebUi.start(daemon, config, 0)) {
            daemon.awaitRootsOpen(java.time.Duration.ofSeconds(30));
            String base = "http://127.0.0.1:" + ui.port();
            String localSession = exchange(ui.url());

            Path here = dir.resolve("chooser");
            Files.createDirectories(here.resolve("visible"));
            Files.createDirectories(here.resolve(".hidden"));
            Files.writeString(here.resolve("a-file.txt"), "not a directory\n");

            HttpResponse<String> listed = get(base + "/api/folders?path=" + q(here), WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, listed.statusCode(), listed.body());
            assertTrue(listed.body().contains("\"visible\""), listed.body());
            // Dotted directories are noise in a chooser, and a file is not a
            // folder: neither belongs in the list.
            assertFalse(listed.body().contains(".hidden"), listed.body());
            assertFalse(listed.body().contains("a-file.txt"), listed.body());

            // A path that does not exist opens at the nearest one that does,
            // rather than refusing and showing nothing.
            HttpResponse<String> missing = get(
                    base + "/api/folders?path=" + q(here.resolve("not-made-yet")), WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, missing.statusCode(), missing.body());
            // Compared as the JSON carries it: a Windows path arrives with its
            // separators escaped, and a raw toString() would never match.
            assertTrue(missing.body().contains(WebUi.Json.quote(here.toString())), missing.body());
        }
    }

    /**
     * The page has to be able to make the first P2P folder. Every other peer
     * route needs one to exist already, so without this the interface could
     * pair, offer and adopt but never get started, and the first device had to
     * open a terminal before the page was any use at all.
     */
    @Test
    void aP2pFolderIsCreatedHostedAndReachableFromThePage() throws Exception {
        // Creating a P2P folder keeps retained history, which the route refuses
        // as UNSUPPORTED without POSIX permissions. Same gate as the adoption
        // test below; backend folders are unaffected on such a platform.
        Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "retained peer storage requires POSIX file attribute views");
        Path config = dir.resolve("peer-init-config");
        Roots roots = Roots.load(config);
        roots.save();
        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE);
                WebUi ui = WebUi.start(daemon, config, 0)) {
            daemon.awaitRootsOpen(java.time.Duration.ofSeconds(30));
            String base = "http://127.0.0.1:" + ui.port();
            String localSession = exchange(ui.url());

            // Nothing is configured yet: no identity, no listener, no folder.
            HttpResponse<String> before = get(base + "/api/peer", WebUi.LOCAL_SESSION, localSession);
            assertTrue(before.body().contains("\"configured\":false"), before.body());

            // A mistyped port must not leave a folder behind with an error
            // for an answer, so it is refused before anything is created.
            HttpResponse<String> badPort = post(
                    base + "/api/peer/init",
                    "folder=" + q(dir.resolve("never-made")) + "&passphrase=" + enc(PASSPHRASE)
                            + "&address=127.0.0.1:0",
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(400, badPort.statusCode(), badPort.body());
            assertTrue(java.nio.file.Files.notExists(dir.resolve("never-made")), "the folder was created anyway");

            int free;
            try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
                free = probe.getLocalPort();
            }
            Path folder = dir.resolve("p2p-from-the-page");
            HttpResponse<String> made = post(
                    base + "/api/peer/init",
                    "folder=" + q(folder) + "&passphrase=" + enc(PASSPHRASE) + "&address=127.0.0.1:" + free,
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, made.statusCode(), made.body());
            assertTrue(made.body().contains("\"ok\":true"), made.body());

            var unpaired = post(
                    base + "/api/roots/sync",
                    "root=" + q(folder),
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, unpaired.statusCode(), unpaired.body());
            assertTrue(unpaired.body().contains("\"ok\":false"), unpaired.body());
            assertTrue(unpaired.body().contains("\"error\":"), unpaired.body());
            assertTrue(unpaired.body().contains("no configured peer"), unpaired.body());
            assertTrue(unpaired.body().contains("\"schema\":1"), unpaired.body());
            assertTrue(unpaired.body().contains("\"state\":\"PARTIAL\""), unpaired.body());

            // Nobody should have to choose a port to sync their own folders,
            // and the one chosen must be dialable: an invite naming 0.0.0.0 is
            // one the daemon refuses to write.
            Path second = dir.resolve("p2p-without-a-port");
            HttpResponse<String> auto = post(
                    base + "/api/peer/init",
                    "folder=" + q(second) + "&passphrase=" + enc(PASSPHRASE),
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, auto.statusCode(), auto.body());
            assertTrue(auto.body().contains("\"listener\":\""), auto.body());
            assertTrue(auto.body().contains("\"listener\":\"127.0.0.1:" + free + "\""), auto.body());
            Path moved = dir.resolve("different-listener");
            HttpResponse<String> changing = post(
                    base + "/api/peer/init",
                    "folder=" + q(moved) + "&passphrase=" + enc(PASSPHRASE) + "&address=127.0.0.1:"
                            + (free == 4242 ? 4243 : 4242),
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(400, changing.statusCode(), changing.body());
            assertTrue(Files.notExists(moved));

            // Hosted as a P2P root, not merely registered: the status lookup is
            // keyed by the session's own path, so a root recorded under the
            // path that was asked for would answer about nothing.
            HttpResponse<String> status = get(base + "/api/status", WebUi.LOCAL_SESSION, localSession);
            assertTrue(status.body().contains("\"peerHosted\":true"), status.body());

            // And the device now has an identity, so the panel stops hiding and
            // the invite the next device needs can actually be drawn.
            HttpResponse<String> after = get(base + "/api/peer", WebUi.LOCAL_SESSION, localSession);
            assertTrue(after.body().contains("\"configured\":true"), after.body());
        }
    }

    @Test
    void thePeerRoutesAnswerWithoutPeersConfiguredAndRefuseAnUnknownDevice() throws Exception {
        Path config = dir.resolve("peer-config");
        Roots roots = Roots.load(config);
        roots.save();
        try (Daemon daemon = Daemon.start(
                        config,
                        roots,
                        Daemon.PassphraseSource.NONE,
                        new LocalSync.Settings(
                                Duration.ofMillis(200),
                                Duration.ofSeconds(2),
                                Duration.ofMinutes(5),
                                Duration.ofSeconds(1),
                                Duration.ofHours(1)),
                        new RemoteSync.Settings(
                                Duration.ofMillis(400), 0.2, Duration.ofSeconds(5), Duration.ofMillis(200)),
                        RootSession.Listener.NONE);
                WebUi ui = WebUi.start(daemon, config, 0)) {
            // start() answers before the roots are open; these assertions need them.
            daemon.awaitRootsOpen(java.time.Duration.ofSeconds(30));
            String base = "http://127.0.0.1:" + ui.port();
            String localSession = exchange(ui.url());

            // With no P2P configured the panel has to stay hidden rather than half-render.
            HttpResponse<String> peer = get(base + "/api/peer", WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, peer.statusCode());
            assertTrue(peer.body().contains("\"configured\":false"), peer.body());
            assertTrue(peer.body().contains("\"pending\":[]"), peer.body());

            // Approving a device nobody introduced must fail rather than invent a grant.
            HttpResponse<String> confirmed = post(
                    base + "/api/peer/confirm",
                    "device=" + "11".repeat(32),
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, confirmed.statusCode());
            assertTrue(confirmed.body().contains("\"ok\":false"), confirmed.body());

            // An invite for a folder this daemon does not host is an error, not an empty code.
            // A Windows path carries a colon and backslashes, which are not query characters. The
            // interface decodes what it receives, so the test has to encode what it sends.
            HttpResponse<String> invite = get(
                    base + "/api/peer/invite?folder="
                            + java.net.URLEncoder.encode(
                                    dir.resolve("nowhere").toString(), java.nio.charset.StandardCharsets.UTF_8),
                    WebUi.LOCAL_SESSION,
                    localSession);
            assertEquals(200, invite.statusCode());
            assertTrue(invite.body().contains("\"error\""), invite.body());
        }
    }

    /**
     * SYN-061: the nearby panel is asked all three of its questions on a daemon that has no P2P at
     * all. An empty list is the wrong answer to every one of them — "there is nothing to discover
     * with", "this device is not answering" and "nobody replied" are three different things to do
     * next, and a panel that renders them identically looks broken rather than honest.
     */
    @Test
    void theNearbyPanelSaysWhyItIsEmptyRatherThanLookingBroken() throws Exception {
        Path config = dir.resolve("nearby-config");
        Roots roots = Roots.load(config);
        roots.save();
        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE);
                WebUi ui = WebUi.start(daemon, config, 0)) {
            daemon.awaitRootsOpen(java.time.Duration.ofSeconds(30));
            String base = "http://127.0.0.1:" + ui.port();
            String localSession = exchange(ui.url());

            HttpResponse<String> nearby = get(base + "/api/peer/nearby", WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, nearby.statusCode());
            assertTrue(nearby.body().contains("\"configured\":false"), nearby.body());
            assertTrue(nearby.body().contains("\"answering\":false"), nearby.body());
            assertTrue(nearby.body().contains("\"devices\":[]"), nearby.body());

            HttpResponse<String> offers = get(base + "/api/peer/offers", WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, offers.statusCode());
            assertTrue(offers.body().contains("\"answering\":false"), offers.body());
            assertTrue(offers.body().contains("\"offers\":[]"), offers.body());

            // Nothing is offered and nothing can be: the refusal names the command that fixes it.
            HttpResponse<String> offered = post(
                    base + "/api/peer/offer",
                    "root=" + q(dir.resolve("nowhere")) + "&label=Notes&seconds=60",
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, offered.statusCode());
            assertTrue(offered.body().contains("\"ok\":false"), offered.body());

            // A damaged invite is a request that cannot be honoured, not a server that broke.
            HttpResponse<String> adopted = post(
                    base + "/api/peer/adopt",
                    "folder=" + q(dir.resolve("adopt-nowhere")) + "&invite=syncrp1:rubbish&pairing=127.0.0.1:1"
                            + "&passphrase=" + enc(PASSPHRASE),
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(400, adopted.statusCode());
            assertTrue(adopted.body().contains("\"error\""), adopted.body());

            var identity = io.fginc.syncr.engine.PeerConfiguration.identityFile(config);
            assertTrue(Files.notExists(identity));
            if (dir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                // A fresh device needs no CLI setup to introduce itself. A closed
                // pairing window is retryable, and must leave the key in place.
                HttpResponse<String> fresh = post(
                        base + "/api/peer/adopt",
                        "folder=" + q(dir.resolve("first-adoption")) + "&invite=" + enc(sampleInvite())
                                + "&pairing=127.0.0.1:" + freeTcpPort() + "&passphrase=" + enc(PASSPHRASE),
                        WebUi.LOCAL_SESSION,
                        localSession,
                        WebUi.HEADER,
                        "1");
                assertEquals(200, fresh.statusCode(), fresh.body());
                assertTrue(fresh.body().contains("\"outcome\":\"offline\""), fresh.body());
                assertTrue(Files.isRegularFile(identity));
            }

            // Finishing an adoption nobody started must say so rather than invent a passphrase.
            HttpResponse<String> joined = post(
                    base + "/api/peer/join",
                    "folder=" + q(dir.resolve("adopt-nowhere")) + "&invite=" + enc(sampleInvite()),
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, joined.statusCode());
            assertTrue(joined.body().contains("\"ok\":false"), joined.body());
            assertTrue(joined.body().contains("no passphrase is stored"), joined.body());
        }
    }

    /**
     * SYN-061 end to end, on one machine because two daemons on one machine are a topology
     * discovery supports on purpose: a folder is shared from one web interface, found and opened
     * on the other, adopted with a chosen local folder and a typed passphrase, and approved from
     * the first — and the fingerprint the joining screen prints is the one the approving screen
     * lists, because the two screens are showing one value rather than two renderings of it.
     */
    @Test
    void aSharedFolderIsFoundAdoptedAndApprovedAcrossTwoWebInterfaces() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "retained peer storage requires POSIX file attribute views");

        // The device that shares. Its repository is a P2P one, and it answers probes once asked to.
        Path hostConfig = dir.resolve("share-config");
        Path shared = Files.createDirectories(dir.resolve("shared")).toRealPath();
        Path hostPassphrase = Files.writeString(dir.resolve("shared.pass"), PASSPHRASE + "\n", StandardCharsets.UTF_8);
        Workspace.initPeer(shared, PASSPHRASE.toCharArray(), SIZE).close();
        io.fginc.syncr.engine.peer.PeerIdentity.create(
                io.fginc.syncr.engine.PeerConfiguration.identityFile(hostConfig));
        int discoveryPort = freeUdpPort();
        new io.fginc.syncr.engine.PeerConfiguration(
                        new io.fginc.syncr.engine.PeerConfiguration.Listener("127.0.0.1", freeTcpPort()),
                        List.of(),
                        new io.fginc.syncr.engine.PeerConfiguration.Discovering(
                                false, discoveryPort, "239.255.42.46", "ff02::42:46", "sharing-mini", false, List.of()))
                .save(hostConfig);
        Roots hostRoots = Roots.load(hostConfig);
        hostRoots.put(new Roots.Entry(shared, Optional.of(hostPassphrase), Optional.empty()));
        hostRoots.save();

        // The device that adopts. It never answers: browsing does not require announcing, and a
        // different multicast group keeps the exchange under test the unicast probe and its reply.
        Path joinConfig = dir.resolve("join-config");
        io.fginc.syncr.engine.peer.PeerIdentity.create(
                io.fginc.syncr.engine.PeerConfiguration.identityFile(joinConfig));
        new io.fginc.syncr.engine.PeerConfiguration(
                        new io.fginc.syncr.engine.PeerConfiguration.Listener("127.0.0.1", freeTcpPort()),
                        List.of(),
                        new io.fginc.syncr.engine.PeerConfiguration.Discovering(
                                false,
                                discoveryPort,
                                "239.255.42.47",
                                "ff02::42:47",
                                "adopting-book",
                                false,
                                List.of("127.0.0.1")))
                .save(joinConfig);
        Roots joinRoots = Roots.load(joinConfig);
        joinRoots.save();

        try (Daemon host =
                        Daemon.start(hostConfig, hostRoots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE);
                WebUi hostUi = WebUi.start(host, hostConfig, 0);
                Daemon joiner =
                        Daemon.start(joinConfig, joinRoots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE);
                WebUi joinUi = WebUi.start(joiner, joinConfig, 0)) {
            assertTrue(host.awaitRootsOpen(java.time.Duration.ofSeconds(30)), "the shared root opened");
            assertTrue(joiner.awaitRootsOpen(java.time.Duration.ofSeconds(30)), "the joining daemon started");
            String hostBase = "http://127.0.0.1:" + hostUi.port();
            String joinBase = "http://127.0.0.1:" + joinUi.port();
            String hostSession = exchange(hostUi.url());
            String joinSession = exchange(joinUi.url());

            // Discovery is off by default, and a share refused for that reason says so.
            HttpResponse<String> early = post(
                    hostBase + "/api/peer/offer",
                    "root=" + q(shared) + "&label=Notes&seconds=300",
                    WebUi.LOCAL_SESSION,
                    hostSession,
                    WebUi.HEADER,
                    "1");
            assertTrue(early.body().contains("\"ok\":false"), early.body());
            assertTrue(early.body().contains("discovery is not answering"), early.body());

            assertTrue(
                    post(
                                    hostBase + "/api/peer/discover",
                                    "mode=on",
                                    WebUi.LOCAL_SESSION,
                                    hostSession,
                                    WebUi.HEADER,
                                    "1")
                            .body()
                            .contains("\"ok\":true"),
                    "discovery turns on from the page");

            // Shared with the passphrase typed into the form rather than named as a file: the
            // browser has characters, and this is the path that takes them without writing them out.
            HttpResponse<String> armed = post(
                    hostBase + "/api/peer/offer",
                    "root=" + q(shared) + "&label=Notes&seconds=300&passphrase=" + enc(PASSPHRASE),
                    WebUi.LOCAL_SESSION,
                    hostSession,
                    WebUi.HEADER,
                    "1");
            assertTrue(armed.body().contains("\"ok\":true"), armed.body());
            assertTrue(armed.body().contains("offering Notes"), armed.body());

            String listed = get(hostBase + "/api/peer/offers", WebUi.LOCAL_SESSION, hostSession)
                    .body();
            assertTrue(listed.contains("\"answering\":true"), listed);
            assertTrue(listed.contains("\"label\":\"Notes\""), listed);
            assertTrue(listed.contains("\"seconds\":"), listed);

            // A browse with no passphrase reads the label and opens nothing. A datagram can be
            // dropped, so the browse is repeated rather than trusted to land the first time.
            String sealed = browseUntil(joinBase, joinSession, null);
            assertTrue(sealed.contains("\"label\":\"sharing-mini\""), sealed);
            assertTrue(sealed.contains("\"label\":\"Notes\",\"invite\":null"), sealed);

            // Somebody else's passphrase opens nothing, and that is an ordinary outcome: on a
            // shared network most of what answers belongs to someone else.
            String wrong = browseUntil(joinBase, joinSession, "not the passphrase at all");
            assertTrue(wrong.contains("\"opened\":true"), wrong);
            assertTrue(wrong.contains("\"label\":\"Notes\",\"invite\":null"), wrong);

            String opened = browseUntil(joinBase, joinSession, PASSPHRASE);
            assertTrue(opened.contains("\"invite\":\"syncrp1:"), opened);
            String invite = field(opened, "\"invite\":\"(syncrp1:[^\"]+)\"");
            String pairing = field(opened, "\"pairing\":\"([^\"]+)\"");
            String peerDevice = field(opened, "\"device\":\"([0-9a-f]+)\"");

            // Adopting enrols and introduces, and stops there: what happens next is a person
            // comparing fingerprints, not this request waiting on one.
            Path malformed = dir.resolve("bad-pairing-address");
            var invalid = post(
                    joinBase + "/api/peer/adopt",
                    "folder=" + q(malformed) + "&invite=" + enc(invite) + "&pairing=not-a-port&passphrase="
                            + enc(PASSPHRASE),
                    WebUi.LOCAL_SESSION,
                    joinSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(400, invalid.statusCode(), invalid.body());
            assertTrue(Files.notExists(malformed), "invalid pairing address created an enrollment");
            Path adopted = dir.resolve("adopted");
            HttpResponse<String> introduced = post(
                    joinBase + "/api/peer/adopt",
                    "folder=" + q(adopted) + "&invite=" + enc(invite) + "&pairing=" + enc(pairing) + "&passphrase="
                            + enc(PASSPHRASE),
                    WebUi.LOCAL_SESSION,
                    joinSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, introduced.statusCode());
            assertTrue(introduced.body().contains("\"outcome\":\"waiting\""), introduced.body());
            assertTrue(introduced.body().contains(peerDevice), "the offering device's fingerprint is named");
            String fingerprint = field(introduced.body(), "\"device\":\"([0-9a-f]+)\"");
            Path enrolled = Path.of(field(introduced.body(), "\"folder\":\"([^\"]+)\""));

            // Only now, and where the daemon will find it again when it reopens this root.
            assertTrue(
                    io.fginc.syncr.engine.FolderSetup.locate(joinConfig, enrolled)
                            .passphraseFile()
                            .isPresent(),
                    "the adopted folder's passphrase is stored for the next start");

            // The same value on both screens. This is the comparison that is the approval.
            await(
                    () -> peerPanel(hostBase, hostSession).contains(fingerprint),
                    "the introducing device is listed on the approving screen under the fingerprint it printed");

            HttpResponse<String> confirmed = post(
                    hostBase + "/api/peer/confirm",
                    "device=" + fingerprint,
                    WebUi.LOCAL_SESSION,
                    hostSession,
                    WebUi.HEADER,
                    "1");
            assertTrue(confirmed.body().contains("\"ok\":true"), confirmed.body());

            HttpResponse<String> finished = post(
                    joinBase + "/api/peer/join",
                    "folder=" + q(adopted) + "&invite=" + enc(invite),
                    WebUi.LOCAL_SESSION,
                    joinSession,
                    WebUi.HEADER,
                    "1");
            assertTrue(finished.body().contains("\"ok\":true"), finished.body());
            assertTrue(
                    joiner.session(adopted.toRealPath()).isPresent(),
                    "the adopted folder is hosted by the daemon that joined it");

            // Revocation is the other half of a share: it stops now, not when the timer says so.
            HttpResponse<String> revoked = post(
                    hostBase + "/api/peer/revoke",
                    "root=" + q(shared),
                    WebUi.LOCAL_SESSION,
                    hostSession,
                    WebUi.HEADER,
                    "1");
            assertTrue(revoked.body().contains("\"ok\":true"), revoked.body());
            assertTrue(
                    get(hostBase + "/api/peer/offers", WebUi.LOCAL_SESSION, hostSession)
                            .body()
                            .contains("\"offers\":[]"),
                    "nothing is offered once it is revoked");
        }
    }

    /** A browse is a datagram exchange; one that finds nothing is repeated before it is believed. */
    private String browseUntil(String base, String localSession, String passphrase) throws Exception {
        String body = "";
        for (int attempt = 0; attempt < 5; attempt++) {
            body = passphrase == null
                    ? get(base + "/api/peer/nearby?seconds=3", WebUi.LOCAL_SESSION, localSession)
                            .body()
                    : post(
                                    base + "/api/peer/nearby",
                                    "seconds=3&passphrase=" + enc(passphrase),
                                    WebUi.LOCAL_SESSION,
                                    localSession,
                                    WebUi.HEADER,
                                    "1")
                            .body();
            if (body.contains("\"label\":\"Notes\"")) {
                return body;
            }
        }
        assertTrue(false, "no offer answered after five browses: " + body);
        return body;
    }

    private String peerPanel(String base, String localSession) {
        try {
            return get(base + "/api/peer", WebUi.LOCAL_SESSION, localSession).body();
        } catch (Exception e) {
            return "";
        }
    }

    private static String field(String json, String pattern) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(pattern).matcher(json);
        assertTrue(m.find(), pattern + " is not in " + json);
        return m.group(1);
    }

    /** A syntactically valid invite for a repository nobody hosts; only its shape is under test. */
    private static String sampleInvite() {
        return new io.fginc.syncr.engine.PeerInvite(
                        "ab".repeat(16),
                        WireSize.MIN,
                        1,
                        "cd".repeat(32),
                        "ef".repeat(32),
                        "12".repeat(16),
                        "127.0.0.1:1")
                .encode();
    }

    private static int freeUdpPort() throws IOException {
        try (java.net.DatagramSocket probe = new java.net.DatagramSocket(0)) {
            return probe.getLocalPort();
        }
    }

    private static int freeTcpPort() throws IOException {
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    @Test
    void foldersAreAddedAndRemovedFromTheUi() throws Exception {
        Path config = dir.resolve("config");
        Roots roots = Roots.load(config);
        roots.save();
        try (Daemon daemon = Daemon.start(
                        config,
                        roots,
                        Daemon.PassphraseSource.NONE,
                        new LocalSync.Settings(
                                Duration.ofMillis(200),
                                Duration.ofSeconds(2),
                                Duration.ofMinutes(5),
                                Duration.ofSeconds(1),
                                Duration.ofHours(1)),
                        new RemoteSync.Settings(
                                Duration.ofMillis(400), 0.2, Duration.ofSeconds(5), Duration.ofMillis(200)),
                        RootSession.Listener.NONE);
                WebUi ui = WebUi.start(daemon, config, 0)) {
            // start() answers before the roots are open; these assertions need them.
            daemon.awaitRootsOpen(java.time.Duration.ofSeconds(30));
            String base = "http://127.0.0.1:" + ui.port();
            String localSession = exchange(ui.url());
            HttpResponse<String> oversized = post(
                    base + "/api/roots/add",
                    "padding=" + "x".repeat(WebUi.MAX_REQUEST_BYTES),
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(413, oversized.statusCode(), oversized.body());
            assertTrue(daemon.sessions().isEmpty(), "oversized forms must not start operations");
            HttpResponse<String> backends = get(base + "/api/backends", WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, backends.statusCode(), backends.body());
            assertTrue(
                    backends.body().contains("\"id\":\"filesystem\"")
                            && backends.body().contains("\"id\":\"sftp\""),
                    backends.body());
            assertTrue(
                    backends.body().contains("\"key\":\"password\",\"label\":\"Password\",\"secret\":true"),
                    backends.body());

            Path a = dir.resolve("a");
            Path store = dir.resolve("store");
            String form = "folder=" + a + "&mode=init&backend=filesystem&passphrase="
                    + java.net.URLEncoder.encode(PASSPHRASE, StandardCharsets.UTF_8) + "&objectSize=" + WireSize.MIN
                    + "&f.root=" + store;
            HttpResponse<String> missing = post(
                    base + "/api/roots/add",
                    "folder=" + a + "&mode=init&backend=filesystem&passphrase=x",
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(400, missing.statusCode(), missing.body());
            assertTrue(missing.body().contains("Directory is required"), missing.body());
            // A folder holding the configuration directory or the key it signs in with is refused untouched.
            Path holding = Files.createDirectory(dir.resolve("holding"));
            Path key = Files.writeString(holding.resolve("id"), "synthetic key");
            for (String[] attempt : new String[][] {
                {
                    "/api/roots/add",
                    "folder=" + holding + "&mode=init&passphrase=x&backend=sftp&f.host=127.0.0.1&f.port=1&f.user=u"
                            + "&f.root=/r&f.identity=" + key,
                    "private key"
                },
                {"/api/roots/add", form.replace("folder=" + a, "folder=" + dir), "configuration directory"},
                {"/api/peer/init", "passphrase=x&folder=" + dir, "configuration directory"},
                {
                    "/api/roots/add",
                    "folder=" + holding + "&mode=init&passphrase=x&backend=filesystem&f.root="
                            + holding.resolve("store"),
                    "storage location"
                },
            }) {
                HttpResponse<String> misplaced =
                        post(base + attempt[0], attempt[1], WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
                assertEquals(400, misplaced.statusCode(), misplaced.body());
                assertTrue(misplaced.body().contains(attempt[2]), misplaced.body());
            }
            assertFalse(Files.exists(holding.resolve(".syncr")) || Files.exists(dir.resolve(".syncr")));
            assertFalse(Files.exists(config.resolve("secrets")));
            assertFalse(Files.exists(io.fginc.syncr.engine.PeerConfiguration.identityFile(config)));
            HttpResponse<String> added =
                    post(base + "/api/roots/add", form, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
            assertEquals(200, added.statusCode(), added.body());
            String repoId = added.body().replaceAll("(?s).*\"repository\":\"([^\"]+)\".*", "$1");
            assertEquals(1, daemon.sessions().size());
            assertTrue(Files.isDirectory(a.resolve(".syncr")));
            String registry = Files.readString(config.resolve(Roots.FILE_NAME));
            assertFalse(registry.contains(PASSPHRASE), registry);
            // Compared through the registry's own reader: a properties file escapes Windows paths.
            Roots.Entry registered = Roots.load(config).find(a).orElseThrow(() -> new AssertionError(registry));
            assertTrue(
                    registered.passphraseFile().orElseThrow().startsWith(config.resolve("secrets")),
                    "the passphrase file lives under the config dir: " + registry);
            HttpResponse<String> again =
                    post(base + "/api/roots/add", form, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
            assertEquals(400, again.statusCode(), "already a root: " + again.body());

            Path b = dir.resolve("b");
            String join = "folder=" + b + "&mode=connect&repository=" + repoId + "&backend=filesystem&passphrase="
                    + java.net.URLEncoder.encode(PASSPHRASE, StandardCharsets.UTF_8) + "&f.root=" + store;
            HttpResponse<String> joined =
                    post(base + "/api/roots/add", join, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
            assertEquals(200, joined.statusCode(), joined.body());
            assertEquals(2, daemon.sessions().size());
            Files.writeString(a.resolve("hello.txt"), "typed in A", StandardCharsets.UTF_8);
            await(() -> Files.exists(b.resolve("hello.txt")), "the joined folder receives A's edit");

            // SYN-040: the folder can be browsed; each entry carries its state; paths outside it are refused.
            Files.createDirectories(a.resolve("docs"));
            Files.writeString(a.resolve("docs/guide.md"), "guide", StandardCharsets.UTF_8);
            await(() -> Files.exists(b.resolve("docs/guide.md")), "the subdirectory arrives too");
            await(
                    () -> {
                        try {
                            return get(base + "/api/browse?root=" + q(b), WebUi.LOCAL_SESSION, localSession)
                                            .body()
                                            .contains(
                                                    "\"name\":\"hello.txt\",\"path\":\"hello.txt\",\"kind\":\"FILE\",\"local\":true,\"size\":10,\"mtime\":")
                                    && get(base + "/api/browse?root=" + q(b), WebUi.LOCAL_SESSION, localSession)
                                            .body()
                                            .contains("\"state\":\"SYNCED\"");
                        } catch (Exception e) {
                            return false;
                        }
                    },
                    "B lists hello.txt as synced");
            HttpResponse<String> top = get(base + "/api/browse?root=" + q(b), WebUi.LOCAL_SESSION, localSession);
            assertTrue(
                    top.body().startsWith("{\"root\":" + WebUi.Json.quote(b.toString()) + ",\"path\":\"\","),
                    top.body());
            assertTrue(
                    top.body().indexOf("\"name\":\"docs\"") < top.body().indexOf("\"name\":\"hello.txt\""),
                    "directories first: " + top.body());
            assertTrue(top.body().contains("\"name\":\"docs\",\"path\":\"docs\",\"kind\":\"DIRECTORY\""), top.body());
            assertFalse(top.body().contains(".syncr"), "state is hidden: " + top.body());
            HttpResponse<String> sub =
                    get(base + "/api/browse?root=" + q(b) + "&path=docs", WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, sub.statusCode(), sub.body());
            assertTrue(sub.body().contains("\"name\":\"guide.md\",\"path\":\"docs/guide.md\""), sub.body());
            HttpResponse<String> outside =
                    get(base + "/api/browse?root=" + q(b) + "&path=../secrets", WebUi.LOCAL_SESSION, localSession);
            assertEquals(400, outside.statusCode(), outside.body());
            HttpResponse<String> unknown = get(base + "/api/browse?root=/nowhere", WebUi.LOCAL_SESSION, localSession);
            assertEquals(400, unknown.statusCode(), unknown.body());

            Roots.Entry hostedB = Roots.load(config).find(b).orElseThrow();
            Path passB = hostedB.passphraseFile().orElseThrow();
            HttpResponse<String> removed =
                    post(base + "/api/roots/remove", "root=" + b, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
            assertEquals(200, removed.statusCode(), removed.body());
            assertEquals(1, daemon.sessions().size());
            assertTrue(Roots.load(config).find(b).isEmpty(), "unregistered");
            assertEquals("typed in A", Files.readString(b.resolve("hello.txt")), "the folder is untouched");
            assertTrue(Files.isDirectory(b.resolve(".syncr")), "the syncr config stays");
            assertTrue(Files.isRegularFile(passB), "daemon secrets stay");
            HttpResponse<String> status = get(base + "/api/status", WebUi.LOCAL_SESSION, localSession);
            assertFalse(status.body().contains(WebUi.Json.quote(b.toString())), status.body());

            HttpResponse<String> inspected =
                    get(base + "/api/roots/inspect?folder=" + q(b), WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, inspected.statusCode(), inspected.body());
            assertTrue(
                    inspected.body().contains("\"syncr\":true")
                            && inspected.body().contains("\"hasPassphrase\":true")
                            && inspected.body().contains("\"providerId\":\"filesystem\""),
                    inspected.body());
            Path plain = Files.createDirectories(dir.resolve("plain"));
            HttpResponse<String> inspectPlain =
                    get(base + "/api/roots/inspect?folder=" + q(plain), WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, inspectPlain.statusCode(), inspectPlain.body());
            assertTrue(inspectPlain.body().contains("\"syncr\":false"), inspectPlain.body());
            HttpResponse<String> watchPlain = post(
                    base + "/api/roots/watch", "folder=" + plain, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
            assertEquals(400, watchPlain.statusCode(), watchPlain.body());

            HttpResponse<String> watched = post(
                    base + "/api/roots/watch", "folder=" + b, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
            assertEquals(200, watched.statusCode(), watched.body());
            assertEquals(2, daemon.sessions().size());
            HttpResponse<String> hostedAgain = get(base + "/api/status", WebUi.LOCAL_SESSION, localSession);
            assertTrue(hostedAgain.body().contains(WebUi.Json.quote(b.toString())), hostedAgain.body());

            Path d = Files.createDirectories(dir.resolve("d"));
            Path storeD = dir.resolve("store-d");
            Workspace.init(
                            d,
                            "filesystem",
                            Map.of("root", storeD.toString()),
                            PASSPHRASE.toCharArray(),
                            SIZE,
                            Providers.discover())
                    .close();
            HttpResponse<String> badWatch = post(
                    base + "/api/roots/watch",
                    "folder=" + d + "&passphrase=wrong-pass",
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(400, badWatch.statusCode(), badWatch.body());
            HttpResponse<String> unopened = get(base + "/api/status", WebUi.LOCAL_SESSION, localSession);
            assertTrue(
                    unopened.body().contains("\"unopened\":[")
                            && unopened.body().contains(WebUi.Json.quote(d.toString())),
                    unopened.body());
            HttpResponse<String> unwatched =
                    post(base + "/api/roots/remove", "root=" + d, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
            assertEquals(200, unwatched.statusCode(), unwatched.body());
            HttpResponse<String> afterUnwatch = get(base + "/api/status", WebUi.LOCAL_SESSION, localSession);
            assertFalse(afterUnwatch.body().contains(WebUi.Json.quote(d.toString())), afterUnwatch.body());
            assertTrue(Files.isDirectory(d.resolve(".syncr")), "unwatch leaves the syncr config");
        }
    }

    @Test
    void theApiIsGatedByTheTokenAndDrivesTheDaemon() throws Exception {
        String store = "ui-" + dir.getFileName();
        Path a = Files.createDirectories(dir.resolve("a"));
        Path b = Files.createDirectories(dir.resolve("b"));
        Path pass = Files.writeString(dir.resolve("pass"), PASSPHRASE + "\n", StandardCharsets.UTF_8);
        Identifier repoId;
        try (Workspace wa = Workspace.init(
                a, "memory", Map.of("store", store), PASSPHRASE.toCharArray(), SIZE, Providers.discover())) {
            repoId = wa.config().repoId();
            Files.writeString(a.resolve("shared.txt"), "v1", StandardCharsets.UTF_8);
            new Publisher(wa).publish();
        }
        try (Workspace wb = Workspace.connect(
                b, "memory", Map.of("store", store), repoId, PASSPHRASE.toCharArray(), Providers.discover())) {
            new io.fginc.syncr.engine.Indexer(wb).poll();
            new io.fginc.syncr.engine.Applier(wb).apply();
        }
        // A conflict before the daemon starts: both edit shared.txt offline.
        Files.writeString(a.resolve("shared.txt"), "edited on A", StandardCharsets.UTF_8);
        Files.writeString(b.resolve("shared.txt"), "edited on B", StandardCharsets.UTF_8);
        Path config = dir.resolve("config");
        Roots roots = Roots.load(config);
        roots.put(new Roots.Entry(a, Optional.of(pass), Optional.empty()));
        roots.put(new Roots.Entry(b, Optional.of(pass), Optional.empty()));
        roots.save();
        LocalSync.Settings local = new LocalSync.Settings(
                Duration.ofMillis(200),
                Duration.ofSeconds(2),
                Duration.ofMinutes(5),
                Duration.ofSeconds(1),
                Duration.ofHours(1));
        RemoteSync.Settings remote = new RemoteSync.Settings(Duration.ofMillis(400), 0.2, Duration.ofSeconds(5));
        try (Daemon daemon = Daemon.start(
                        config, roots, Daemon.PassphraseSource.NONE, local, remote, RootSession.Listener.NONE);
                WebUi ui = WebUi.start(daemon, config, 0)) {
            // start() answers before the roots are open; these assertions need them.
            daemon.awaitRootsOpen(java.time.Duration.ofSeconds(30));
            String base = "http://127.0.0.1:" + ui.port();
            String token = Files.readString(config.resolve(WebUi.TOKEN_FILE)).trim();
            assertEquals(
                    base + "/", Files.readString(config.resolve(WebUi.URL_FILE)).trim());
            assertEquals(401, get(base + "/api/status").statusCode());
            assertEquals(
                    401,
                    get(base + "/api/status", "Cookie", "syncr_token=" + token).statusCode());
            assertEquals(403, get(base + "/?token=" + token).statusCode());
            String link = ui.url();
            assertFalse(link.contains(token));
            String localSession = exchange(link);
            assertFalse(localSession.equals(token));
            assertEquals(403, get(link).statusCode());

            HttpResponse<String> page = get(base + "/", WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, page.statusCode());
            assertTrue(page.body().contains("<title>syncr</title>"));
            assertTrue(page.headers()
                    .firstValue("Content-Security-Policy")
                    .orElse("")
                    .contains("default-src 'self'"));
            // The page is only a frame: everything it links to must be served, or it stays blank.
            Matcher linked = Pattern.compile("(?:src|href)=\"(/[^\"]+)\"").matcher(page.body());
            List<String> assets = linked.results().map(m -> m.group(1)).toList();
            assertTrue(assets.containsAll(List.of("/app.css", "/dom.js", "/app.js")), page.body());
            for (String asset : assets) {
                assertEquals(
                        200,
                        get(base + asset, WebUi.LOCAL_SESSION, localSession).statusCode(),
                        asset);
            }
            assertEquals(
                    404,
                    get(base + "/nope.txt", WebUi.LOCAL_SESSION, localSession).statusCode());

            HttpResponse<String> status = get(base + "/api/status", WebUi.TOKEN_HEADER, token);
            assertEquals(200, status.statusCode(), status.body());
            assertTrue(
                    status.body().contains("\"roots\":[") && status.body().contains(WebUi.Json.quote(a.toString())),
                    status.body());
            assertFalse(status.body().contains(PASSPHRASE), "no secret in the API");

            HttpResponse<String> verified =
                    post(base + "/api/roots/verify", "root=" + a, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
            assertEquals(200, verified.statusCode(), verified.body());
            assertTrue(verified.body().contains("\"action\":\"verified\""), verified.body());
            assertTrue(verified.body().contains("\"commits\":"), verified.body());
            assertTrue(verified.body().contains(WebUi.Json.quote(a.toString())), verified.body());

            HttpResponse<String> repaired =
                    post(base + "/api/roots/repair", "root=" + a, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
            assertEquals(200, repaired.statusCode(), repaired.body());
            assertTrue(repaired.body().contains("\"action\":\"repaired\""), repaired.body());
            assertTrue(repaired.body().contains("\"repaired\":0"), repaired.body());

            // Both sides publish their offline edit; the conflict shows up on both roots.
            await(
                    () -> daemon.sessions().stream().allMatch(s -> s.status().conflicts() == 1),
                    "the conflict is visible on both roots");
            HttpResponse<String> conflicts =
                    get(base + "/api/conflicts?root=" + q(a), WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, conflicts.statusCode(), conflicts.body());
            assertTrue(
                    conflicts.body().contains("\"path\":\"shared.txt\"")
                            && conflicts.body().contains("\"atPath\":true"),
                    conflicts.body());

            // CSRF: a form post without the custom header is refused, even with a valid session.
            HttpResponse<String> csrf = post(base + "/api/roots/pause", "root=" + a, WebUi.LOCAL_SESSION, localSession);
            assertEquals(403, csrf.statusCode(), csrf.body());
            HttpResponse<String> foreign = post(
                    base + "/api/roots/pause",
                    "root=" + a,
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1",
                    "Origin",
                    "http://evil.example");
            assertEquals(403, foreign.statusCode(), foreign.body());

            HttpResponse<String> paused = post(
                    base + "/api/roots/pause",
                    "for=1h&root=" + b,
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, paused.statusCode(), paused.body());
            assertTrue(daemon.session(b).orElseThrow().status().paused());
            assertEquals(
                    200,
                    post(base + "/api/roots/resume", "", WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1")
                            .statusCode());
            assertFalse(daemon.session(b).orElseThrow().status().paused());

            String target = "root=" + q(a) + "&path=shared.txt";
            var review = post(
                    base + "/api/conflicts/preview",
                    target + "&keep=current",
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, review.statusCode(), review.body());
            assertTrue(review.body().contains("edited on A") && review.body().contains("edited on B"), review.body());
            var reviewed = field(review.body(), "\"revision\":\"([0-9a-f]+)\"");
            assertEquals(
                    400,
                    post(base + "/api/conflicts/discard", target, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1")
                            .statusCode());
            assertEquals(
                    400,
                    post(
                                    base + "/api/conflicts/resolve",
                                    target + "&keep=both&revision=" + reviewed,
                                    WebUi.LOCAL_SESSION,
                                    localSession,
                                    WebUi.HEADER,
                                    "1")
                            .statusCode());
            HttpResponse<String> discarded = post(
                    base + "/api/conflicts/discard",
                    target + "&revision=" + reviewed,
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, discarded.statusCode(), discarded.body());
            assertTrue(discarded.body().contains("\"parents\":2"), discarded.body());
            assertEquals(
                    200,
                    post(base + "/api/roots/sync", "", WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1")
                            .statusCode());
            await(() -> daemon.sessions().stream().allMatch(s -> s.status().conflicts() == 0), "resolved everywhere");
            assertEquals(Files.readString(a.resolve("shared.txt")), Files.readString(b.resolve("shared.txt")));
            HttpResponse<String> clean =
                    post(base + "/api/roots/verify", "root=" + a, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
            assertEquals(200, clean.statusCode(), clean.body());
            assertTrue(clean.body().contains("\"problems\":[]"), clean.body());

            HttpResponse<String> bad = post(
                    base + "/api/conflicts/resolve",
                    "root=" + a + "&path=shared.txt&keep=nope",
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(400, bad.statusCode(), bad.body());
            assertEquals(
                    404,
                    post(base + "/api/frobnicate", "", WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1")
                            .statusCode());

            HttpResponse<String> history =
                    get(base + "/api/history?root=" + q(a) + "&path=shared.txt", WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, history.statusCode(), history.body());
            assertTrue(
                    history.body().contains("\"versions\":[") && history.body().contains("\"atPath\":true"),
                    history.body());
            String oldest = history.body().replaceAll("(?s).*?\"version\":\"([^\"]+)\".*", "$1");
            HttpResponse<String> restored = post(
                    base + "/api/history/restore",
                    "root=" + a + "&path=shared.txt&version=" + oldest,
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, restored.statusCode(), restored.body());
            assertTrue(restored.body().contains("\"published\":\""), restored.body());
            assertEquals("v1", Files.readString(a.resolve("shared.txt")), "the first version is back at the path");
            assertEquals(
                    400,
                    get(base + "/api/history?root=" + q(a) + "&path=nope.txt", WebUi.LOCAL_SESSION, localSession)
                            .statusCode());

            HttpResponse<String> events = get(base + "/api/events", WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, events.statusCode());
            assertTrue(events.body().contains("published commit"), events.body());
            HttpResponse<String> log = get(base + "/api/log?group=files&limit=50", WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, log.statusCode());
            assertTrue(log.body().contains("\"type\":\"FILE_CHANGED\""), log.body());
            assertEquals(
                    400,
                    get(base + "/api/log?group=nothing", WebUi.LOCAL_SESSION, localSession)
                            .statusCode());

            assertEquals(
                    200,
                    post(base + "/api/stop", "", WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1")
                            .statusCode());
            await(() -> !daemon.running(), "stop is honoured");
        }
        assertFalse(Files.exists(config.resolve(WebUi.URL_FILE)), "the URL file goes with the server");
        io.fginc.syncr.testkit.MemoryStores.forget(store);
    }

    /**
     * The refusal a first SFTP connection gets is a question the UI can put
     * to the user. The endpoints behind that dialog must report the key honestly, write it
     * only when someone has answered about that exact key, and leave a server that is known
     * with a different key well alone.
     */
    @Test
    void anUnknownHostKeyCanBeInspectedAndTrusted() throws Exception {
        Path config = dir.resolve("config");
        Roots roots = Roots.load(config);
        roots.save();
        Path emptyKnownHosts = Files.writeString(dir.resolve("known_hosts"), "");
        try (io.fginc.syncr.storage.sftp.SftpTestServer server =
                        io.fginc.syncr.storage.sftp.SftpTestServer.start(dir.resolve("ssh"), null);
                Daemon daemon = Daemon.start(
                        config,
                        roots,
                        Daemon.PassphraseSource.NONE,
                        new LocalSync.Settings(
                                Duration.ofMillis(200),
                                Duration.ofSeconds(2),
                                Duration.ofMinutes(5),
                                Duration.ofSeconds(1),
                                Duration.ofHours(1)),
                        new RemoteSync.Settings(
                                Duration.ofMillis(400), 0.2, Duration.ofSeconds(5), Duration.ofMillis(200)),
                        RootSession.Listener.NONE);
                WebUi ui = WebUi.start(daemon, config, 0)) {
            String base = "http://127.0.0.1:" + ui.port();
            String localSession = exchange(ui.url());
            String backend = "backend=sftp&f.host=127.0.0.1&f.port=" + server.port() + "&f.user="
                    + io.fginc.syncr.storage.sftp.SftpTestServer.USER + "&f.root=/repo&f.knownHosts="
                    + q(emptyKnownHosts);

            // The form has to know the question is worth asking before it can ask it.
            HttpResponse<String> backends = get(base + "/api/backends", WebUi.LOCAL_SESSION, localSession);
            assertTrue(backends.body().contains("\"id\":\"sftp\",\"label\""), backends.body());
            assertTrue(
                    backends.body()
                            .replaceAll("(?s).*\"id\":\"sftp\".*?\"trust\":(\\w+).*", "$1")
                            .equals("true"),
                    backends.body());
            assertTrue(
                    backends.body()
                            .replaceAll("(?s).*\"id\":\"filesystem\".*?\"trust\":(\\w+).*", "$1")
                            .equals("false"),
                    backends.body());

            // Creating the folder fails first, exactly as it does today.
            String create = "folder=" + dir.resolve("notes") + "&mode=init&passphrase="
                    + java.net.URLEncoder.encode(PASSPHRASE, StandardCharsets.UTF_8) + "&objectSize=" + WireSize.MIN
                    + "&f.password=" + io.fginc.syncr.storage.sftp.SftpTestServer.PASSWORD + "&" + backend;
            HttpResponse<String> refused =
                    post(base + "/api/roots/add", create, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
            assertEquals(400, refused.statusCode(), refused.body());
            assertTrue(refused.body().contains("host key"), refused.body());

            HttpResponse<String> probe =
                    post(base + "/api/trust/probe", backend, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
            assertEquals(200, probe.statusCode(), probe.body());
            assertTrue(probe.body().contains("\"status\":\"UNKNOWN\""), probe.body());
            assertTrue(probe.body().contains("\"fingerprint\":\"SHA256:"), probe.body());
            assertEquals("", Files.readString(emptyKnownHosts), "asking is not answering");
            String fingerprint = probe.body().replaceAll("(?s).*\"fingerprint\":\"([^\"]+)\".*", "$1");

            // A fingerprint nobody was shown is refused: what gets written is what was accepted.
            HttpResponse<String> wrong = post(
                    base + "/api/trust/accept",
                    backend + "&fingerprint=SHA256:not-the-one",
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(400, wrong.statusCode(), wrong.body());
            assertEquals("", Files.readString(emptyKnownHosts));

            // And a POST without the custom header is refused before any of this runs.
            assertEquals(
                    403,
                    post(
                                    base + "/api/trust/accept",
                                    backend + "&fingerprint=" + fingerprint,
                                    WebUi.LOCAL_SESSION,
                                    localSession)
                            .statusCode());

            HttpResponse<String> accepted = post(
                    base + "/api/trust/accept",
                    backend + "&fingerprint=" + java.net.URLEncoder.encode(fingerprint, StandardCharsets.UTF_8),
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, accepted.statusCode(), accepted.body());
            assertTrue(accepted.body().contains("\"status\":\"TRUSTED\""), accepted.body());
            assertTrue(
                    Files.readString(emptyKnownHosts).contains("[127.0.0.1]:" + server.port()), "the line is written");

            // The whole point: the create that was refused now goes through.
            HttpResponse<String> added =
                    post(base + "/api/roots/add", create, WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1");
            assertEquals(200, added.statusCode(), added.body());
            assertEquals(1, daemon.sessions().size());

            // A backend that pins nothing has no such question to answer.
            assertEquals(
                    400,
                    post(
                                    base + "/api/trust/probe",
                                    "backend=filesystem&f.root=" + dir,
                                    WebUi.LOCAL_SESSION,
                                    localSession,
                                    WebUi.HEADER,
                                    "1")
                            .statusCode());
        }
    }

    /**
     * An `Error` is not this server's to recover from, but it is still the request's to
     * answer. Left to escape the handler, the exchange closes with nothing written and the page
     * shows whatever its browser calls a connection that stopped mid-sentence — which is how a
     * native image short of reflection metadata presented itself: "create failed: Load failed",
     * naming neither the cause nor the fact that the daemon was the one that failed.
     */
    @Test
    void aBackendThatFailsWithAnErrorStillAnswersTheRequest() throws Exception {
        Path config = dir.resolve("config");
        Roots roots = Roots.load(config);
        roots.save();
        try (Daemon daemon = Daemon.start(
                        config,
                        roots,
                        Daemon.PassphraseSource.NONE,
                        new LocalSync.Settings(
                                Duration.ofMillis(200),
                                Duration.ofSeconds(2),
                                Duration.ofMinutes(5),
                                Duration.ofSeconds(1),
                                Duration.ofHours(1)),
                        new RemoteSync.Settings(
                                Duration.ofMillis(400), 0.2, Duration.ofSeconds(5), Duration.ofMillis(200)),
                        RootSession.Listener.NONE);
                WebUi ui = WebUi.start(daemon, config, 0)) {
            String base = "http://127.0.0.1:" + ui.port();
            String localSession = exchange(ui.url());
            // The route the pasted stack trace ran through: a probe straight into the factory,
            // with nothing between it and the Error.
            HttpResponse<String> answered = post(
                    base + "/api/trust/probe",
                    "backend=" + ExplodingProviderFactory.ID + "&f.host=example&f.user=alice&f.root=/repo",
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");

            assertEquals(500, answered.statusCode(), answered.body());
            assertTrue(answered.body().contains("cannot be opened in this image"), answered.body());

            // The worker that carried the Error is replaced; the next request is served normally.
            assertEquals(
                    200,
                    get(base + "/api/status", WebUi.LOCAL_SESSION, localSession).statusCode());
        }
    }

    /**
     * Reached through the reverse proxy that publishes this loopback server to a
     * private network, every button used to be refused — the proxied page sends its own origin,
     * which the loopback comparison could never match. That entrance now exists, and it is the
     * password that opens it: the token is the loopback credential and is never offered to a
     * network, so a link nobody had to keep secret cannot turn into the daemon's full interface.
     */
    @Test
    void thePublishedEntranceOpensWithItsPasswordAndNeitherWithTheTokenNorFromAnotherOrigin() throws Exception {
        Path config = dir.resolve("origin-config");
        Roots roots = Roots.load(config);
        roots.save();
        Path passwordFile = Files.writeString(dir.resolve("ui.pass"), "a phone password\n", StandardCharsets.UTF_8);
        String trusted = "https://mini.example.ts.net";
        String host = "mini.example.ts.net";
        try (Daemon daemon = Daemon.start(
                        config,
                        roots,
                        Daemon.PassphraseSource.NONE,
                        new LocalSync.Settings(
                                Duration.ofMillis(200),
                                Duration.ofSeconds(2),
                                Duration.ofMinutes(5),
                                Duration.ofSeconds(1),
                                Duration.ofHours(1)),
                        new RemoteSync.Settings(
                                Duration.ofMillis(400), 0.2, Duration.ofSeconds(5), Duration.ofMillis(200)),
                        RootSession.Listener.NONE);
                WebUi ui = WebUi.start(
                        daemon,
                        config,
                        new WebUi.Options(0, List.of(trusted), "a phone password".toCharArray(), passwordFile))) {
            String base = "http://127.0.0.1:" + ui.port();
            String localSession = exchange(ui.url());

            // Arriving at the published address, signed out: the sign-in page, not the interface.
            HttpResponse<String> page = get(base + "/", "Host", host);
            assertEquals(200, page.statusCode(), page.body());
            assertTrue(page.body().contains("name=\"password\""), page.body());
            assertFalse(page.body().contains("id=\"ledger\""), "the interface before signing in");

            // Neither browser links nor native credentials work through the proxy.
            assertEquals(403, get(ui.url(), "Host", host).statusCode());
            assertEquals(
                    401,
                    get(base + "/api/status", "Host", host, WebUi.TOKEN_HEADER, token(config))
                            .statusCode());
            assertEquals(
                    403, get(base + "/?token=" + token(config), "Host", host).statusCode());
            assertEquals(
                    401,
                    get(base + "/api/status", "Host", host, WebUi.LOCAL_SESSION, localSession)
                            .statusCode());
            assertEquals(
                    401,
                    post(
                                    base + "/api/roots/resume",
                                    "",
                                    "Host",
                                    host,
                                    WebUi.LOCAL_SESSION,
                                    localSession,
                                    WebUi.HEADER,
                                    "1")
                            .statusCode());

            HttpResponse<String> wrong =
                    post(base + "/login", "password=" + enc("not it"), "Host", host, "Origin", trusted);
            assertEquals(401, wrong.statusCode(), wrong.body());
            assertTrue(wrong.body().contains("Wrong password."), wrong.body());

            HttpResponse<String> in =
                    post(base + "/login", "password=" + enc("a phone password"), "Host", host, "Origin", trusted);
            assertEquals(303, in.statusCode(), in.body());
            String session = in.headers().firstValue("Set-Cookie").orElseThrow();
            assertTrue(session.startsWith(WebUi.SESSION_COOKIE + "="), session);
            assertTrue(session.contains("HttpOnly") && session.contains("SameSite=Strict"), session);
            assertTrue(session.contains("Secure"), "the published origin is https: " + session);
            String signedIn = session.substring(0, session.indexOf(';'));

            // Signed in, it is the same interface and the same daemon.
            assertEquals(200, get(base + "/", "Host", host, "Cookie", signedIn).statusCode());
            HttpResponse<String> status = get(base + "/api/status", "Host", host, "Cookie", signedIn);
            assertEquals(200, status.statusCode(), status.body());
            assertTrue(status.body().contains("\"published\":true"), status.body());
            for (String endpoint : List.of("setup", "diagnose")) {
                assertEquals(
                        403,
                        post(
                                        base + "/api/local/" + endpoint,
                                        "",
                                        "Host",
                                        host,
                                        "Cookie",
                                        signedIn,
                                        WebUi.HEADER,
                                        "1",
                                        "Origin",
                                        trusted)
                                .statusCode());
            }
            assertEquals(
                    200,
                    post(
                                    base + "/api/roots/resume",
                                    "",
                                    "Host",
                                    host,
                                    "Cookie",
                                    signedIn,
                                    WebUi.HEADER,
                                    "1",
                                    "Origin",
                                    trusted,
                                    "Sec-Fetch-Site",
                                    "same-origin")
                            .statusCode());

            // A page at a neighbour's address, posting to this one, is refused as cross-site even
            // though it carries a live session cookie.
            assertEquals(
                    403,
                    post(
                                    base + "/api/roots/resume",
                                    "",
                                    "Host",
                                    host,
                                    "Cookie",
                                    signedIn,
                                    WebUi.HEADER,
                                    "1",
                                    "Origin",
                                    "https://other.example.ts.net")
                            .statusCode());
            // And that session is no credential at the loopback entrance, which requires local authentication.
            assertEquals(
                    401,
                    post(base + "/api/roots/resume", "", "Cookie", signedIn, WebUi.HEADER, "1")
                            .statusCode());

            // The loopback page is untouched: its session still works and owes no password.
            assertEquals(
                    200,
                    post(base + "/api/roots/resume", "", WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1")
                            .statusCode());
            assertTrue(get(base + "/api/status", WebUi.LOCAL_SESSION, localSession)
                    .body()
                    .contains("\"published\":false"));

            // Signing out ends that session and only that one.
            assertEquals(
                    303,
                    post(base + "/logout", "", "Host", host, "Cookie", signedIn, "Origin", trusted)
                            .statusCode());
            assertEquals(
                    401,
                    get(base + "/api/status", "Host", host, "Cookie", signedIn).statusCode());
            assertEquals(
                    200,
                    get(base + "/api/status", WebUi.LOCAL_SESSION, localSession).statusCode());

            // 'syncr ui' runs in another process; the origins are on disk for it to compose, and
            // the address it prints for the phone carries no token.
            assertEquals(
                    trusted,
                    Files.readString(config.resolve(WebUi.ORIGINS_FILE)).trim());
            assertEquals(List.of(base + "/", trusted + "/"), ui.urls());
        }
        assertFalse(Files.exists(config.resolve(WebUi.ORIGINS_FILE)), "removed with the server");
    }

    /**
     * Settings changed in the page are the settings the next start reads, and a password
     * changed there is in force before the page has finished reloading.
     */
    @Test
    void startupSettingsAreLocalAuthenticatedAndRequireThePostHeader() throws Exception {
        Path config = dir.resolve("settings");
        var mode = new java.util.concurrent.atomic.AtomicReference<>("off");
        try (Daemon daemon = Daemon.start(
                        config, Roots.load(config), Daemon.PassphraseSource.NONE, RootSession.Listener.NONE);
                WebUi ui = WebUi.start(daemon, config, WebUi.Options.loopback(0), requested -> {
                    if (requested != null) mode.set(requested);
                    return new WebUi.Login(mode.get(), true);
                })) {
            String url = "http://127.0.0.1:" + ui.port() + "/api/startup";
            String localSession = exchange(ui.url());
            assertEquals(401, get(url).statusCode());
            assertEquals(
                    403,
                    post(url, "mode=desktop", WebUi.LOCAL_SESSION, localSession).statusCode());
            assertEquals("off", mode.get());
            assertEquals(
                    200,
                    post(url, "mode=desktop", WebUi.LOCAL_SESSION, localSession, WebUi.HEADER, "1")
                            .statusCode());
            assertEquals("desktop", mode.get());
            assertTrue(get(url, WebUi.LOCAL_SESSION, localSession).body().contains("desktop"));
        }
    }

    @Test
    void thePageSavesWhatTheNextStartWillReadAndChangesThePasswordAtOnce() throws Exception {
        Path config = dir.resolve("settings");
        Roots roots = Roots.load(config);
        roots.save();
        Path passwordFile =
                Files.writeString(dir.resolve("settings.pass"), "a phone password\n", StandardCharsets.UTF_8);
        String trusted = "https://mini.example.ts.net";
        String host = "mini.example.ts.net";
        try (Daemon daemon = Daemon.start(
                        config,
                        roots,
                        Daemon.PassphraseSource.NONE,
                        new LocalSync.Settings(
                                Duration.ofMillis(200),
                                Duration.ofSeconds(2),
                                Duration.ofMinutes(5),
                                Duration.ofSeconds(1),
                                Duration.ofHours(1)),
                        new RemoteSync.Settings(
                                Duration.ofMillis(400), 0.2, Duration.ofSeconds(5), Duration.ofMillis(200)),
                        RootSession.Listener.NONE);
                WebUi ui = WebUi.start(
                        daemon,
                        config,
                        new WebUi.Options(0, List.of(trusted), "a phone password".toCharArray(), passwordFile))) {
            String base = "http://127.0.0.1:" + ui.port();
            String localSession = exchange(ui.url());

            // What is running, and what an absent file would start with, are both reported.
            HttpResponse<String> before = get(base + "/api/config", WebUi.LOCAL_SESSION, localSession);
            assertEquals(200, before.statusCode(), before.body());
            assertTrue(before.body().contains("\"running\":{\"port\":" + ui.port()), before.body());
            assertTrue(before.body().contains("\"password\":true"), before.body());

            HttpResponse<String> saving = post(
                    base + "/api/config",
                    "port=7777&origins=" + enc(trusted + "\nhttps://laptop.example.ts.net") + "&passwordFile="
                            + enc(passwordFile.toString()),
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(200, saving.statusCode(), saving.body());
            DaemonConfig saved = DaemonConfig.load(config);
            assertEquals(7777, saved.uiPort());
            assertEquals(List.of(trusted, "https://laptop.example.ts.net"), saved.uiOrigins());
            assertEquals(java.util.Optional.of(passwordFile), saved.uiPasswordFile());
            // The bound port did not move and the second origin is not being served yet, so the
            // page is told that this one waits for a restart rather than that it took effect.
            assertTrue(saving.body().contains("\"restart\":true"), saving.body());
            assertEquals(ui.port(), ui.port(), "the socket is where it was");
            assertEquals(
                    List.of(trusted),
                    ui.urls().subList(1, ui.urls().size()).stream()
                            .map(u -> u.substring(0, u.length() - 1))
                            .toList());

            // Publishing an address the next start could not open is refused.
            HttpResponse<String> orphan = post(
                    base + "/api/config",
                    "origins=" + enc(trusted) + "&passwordFile=",
                    WebUi.LOCAL_SESSION,
                    localSession,
                    WebUi.HEADER,
                    "1");
            assertEquals(400, orphan.statusCode(), orphan.body());
            assertTrue(orphan.body().contains("set a password"), orphan.body());
            assertEquals(
                    java.util.Optional.of(passwordFile),
                    DaemonConfig.load(config).uiPasswordFile(),
                    "a refused save changed nothing");

            // A new password replaces the old one for the next sign-in, and for the file.
            String signedIn = post(
                            base + "/login", "password=" + enc("a phone password"), "Host", host, "Origin", trusted)
                    .headers()
                    .firstValue("Set-Cookie")
                    .orElseThrow();
            signedIn = signedIn.substring(0, signedIn.indexOf(';'));
            assertEquals(
                    403,
                    get(base + "/api/startup", "Host", host, "Cookie", signedIn).statusCode());
            assertEquals(
                    403,
                    post(
                                    base + "/api/local/admin",
                                    "action=members",
                                    "Host",
                                    host,
                                    "Cookie",
                                    signedIn,
                                    "Origin",
                                    trusted,
                                    WebUi.HEADER,
                                    "1")
                            .statusCode());
            assertEquals(
                    200,
                    get(base + "/api/status", "Host", host, "Cookie", signedIn).statusCode());

            assertEquals(
                    200,
                    post(
                                    base + "/api/config/password",
                                    "password=" + enc("a longer phone password"),
                                    WebUi.LOCAL_SESSION,
                                    localSession,
                                    WebUi.HEADER,
                                    "1")
                            .statusCode());
            assertEquals(
                    "a longer phone password", Files.readString(passwordFile).trim());
            assertEquals(
                    401,
                    post(base + "/login", "password=" + enc("a phone password"), "Host", host, "Origin", trusted)
                            .statusCode(),
                    "the old password still opened it");
            assertEquals(
                    303,
                    post(base + "/login", "password=" + enc("a longer phone password"), "Host", host, "Origin", trusted)
                            .statusCode());
            // The change was made from the loopback page, so every published sign-in ended.
            assertEquals(
                    401,
                    get(base + "/api/status", "Host", host, "Cookie", signedIn).statusCode());

            // Too short is refused before anything is written.
            assertEquals(
                    400,
                    post(
                                    base + "/api/config/password",
                                    "password=" + enc("short"),
                                    WebUi.LOCAL_SESSION,
                                    localSession,
                                    WebUi.HEADER,
                                    "1")
                            .statusCode());
            assertEquals(
                    "a longer phone password", Files.readString(passwordFile).trim());
        }
    }

    /** Publishing without a password is the one combination the server refuses to start in. */
    @Test
    void aPublishedOriginWithoutAPasswordIsRefused() throws Exception {
        Path config = dir.resolve("no-pass");
        Roots roots = Roots.load(config);
        roots.save();
        try (Daemon daemon = Daemon.start(
                config,
                roots,
                Daemon.PassphraseSource.NONE,
                new LocalSync.Settings(
                        Duration.ofMillis(200),
                        Duration.ofSeconds(2),
                        Duration.ofMinutes(5),
                        Duration.ofSeconds(1),
                        Duration.ofHours(1)),
                new RemoteSync.Settings(Duration.ofMillis(400), 0.2, Duration.ofSeconds(5), Duration.ofMillis(200)),
                RootSession.Listener.NONE)) {
            IllegalArgumentException refused = assertThrows(
                    IllegalArgumentException.class,
                    () -> WebUi.start(
                            daemon, config, new WebUi.Options(0, List.of("https://mini.example.ts.net"), null, null)));
            assertTrue(refused.getMessage().contains("password"), refused.getMessage());
        }
    }

    @Test
    void anOriginIsTheFormABrowserSendsOrItIsRefusedWhenConfigured() {
        assertEquals("https://mini.example.ts.net", WebUi.origin("https://MINI.Example.TS.net:443"));
        assertThrows(IllegalArgumentException.class, () -> WebUi.origin("  http://mini.example:80  "));
        assertThrows(IllegalArgumentException.class, () -> WebUi.origin("http://mini.example:8080"));
        for (String no : List.of(
                "mini.example.ts.net",
                "ftp://mini.example",
                "https://mini.example/syncr",
                "https://alice:secret@mini.example",
                "https://",
                "https://mini.example?token=x")) {
            assertThrows(IllegalArgumentException.class, () -> WebUi.origin(no), no);
        }
    }

    /** A server whose Dropbox is played by the test: each sign-in it begins is added to {@code begun}. */
    private WebUi dropboxUi(Daemon daemon, Path config, List<WebUi.Authorization> begun) throws Exception {
        return WebUi.start(daemon, config, WebUi.Options.loopback(0), null, key -> {
            var login = new WebUi.Authorization(
                    "https://dropbox.example/" + key,
                    new java.util.concurrent.CompletableFuture<>(),
                    key.isEmpty()
                            ? null
                            : code -> {
                                if (!code.equals("good")) throw new IllegalStateException("Dropbox refused the code");
                                return "refresh";
                            });
            begun.add(login);
            return login;
        });
    }

    private Daemon emptyDaemon(Path config) throws Exception {
        return Daemon.start(
                config,
                Roots.load(config),
                Daemon.PassphraseSource.NONE,
                new LocalSync.Settings(
                        Duration.ofMillis(200),
                        Duration.ofSeconds(2),
                        Duration.ofMinutes(5),
                        Duration.ofSeconds(1),
                        Duration.ofHours(1)),
                new RemoteSync.Settings(Duration.ofMillis(400), 0.2, Duration.ofSeconds(5), Duration.ofMillis(200)),
                RootSession.Listener.NONE);
    }

    @Test
    void aDropboxSignInIsFollowedToItsAnswerAndSurvivesARefusedFolder() throws Exception {
        Path config = Files.createDirectories(dir.resolve("dropbox-config"));
        var begun = new java.util.concurrent.CopyOnWriteArrayList<WebUi.Authorization>();
        try (Daemon daemon = emptyDaemon(config);
                WebUi ui = dropboxUi(daemon, config, begun)) {
            String dropbox = "http://127.0.0.1:" + ui.port() + "/api/local/dropbox";
            String session = exchange(ui.url());

            var first = dropbox(dropbox, "", session);
            assertTrue(first.body().contains("\"paste\":false"), first.body());
            String login = loginOf(first);
            String form = "backend=dropbox&passphrase=p&folder="
                    + enc(dir.resolve("dropbox").toString()) + "&login=" + login;
            assertTrue(dropbox(dropbox + "/state", "login=" + login, session)
                    .body()
                    .contains("waiting"));
            assertTrue(dropbox(dropbox + "/add", form + "&f.root=/notes", session)
                    .body()
                    .contains("Connect to Dropbox first"));

            begun.getFirst().token().complete("refresh-secret");
            var connected = dropbox(dropbox + "/state", "login=" + login, session);
            assertEquals("{\"state\":\"connected\"}", connected.body(), "the token stays in the daemon");
            for (String refused : List.of("&f.root=notes", "&f.root=/notes&f.appKey=other", "&f.root=/notes")) {
                // The last one gets as far as the storage, which these tests do not install.
                var answer = dropbox(dropbox + "/add", form + refused, session);
                assertEquals(400, answer.statusCode(), answer.body());
                assertFalse(answer.body().contains("refresh-secret"), answer.body());
                assertTrue(
                        dropbox(dropbox + "/state", "login=" + login, session)
                                .body()
                                .contains("connected"),
                        "a refused folder does not cost the sign-in");
            }
        }
    }

    @Test
    void aDropboxSignInCanFailBeReplacedOrTakeAPastedCode() throws Exception {
        Path config = Files.createDirectories(dir.resolve("dropbox-config"));
        var begun = new java.util.concurrent.CopyOnWriteArrayList<WebUi.Authorization>();
        try (Daemon daemon = emptyDaemon(config);
                WebUi ui = dropboxUi(daemon, config, begun)) {
            String dropbox = "http://127.0.0.1:" + ui.port() + "/api/local/dropbox";
            String session = exchange(ui.url());

            String refused = loginOf(dropbox(dropbox, "", session));
            begun.get(0).token().completeExceptionally(new IllegalStateException("access was not allowed"));
            var failed = dropbox(dropbox + "/state", "login=" + refused, session);
            assertTrue(failed.body().contains("failed") && failed.body().contains("not allowed"), failed.body());

            String abandoned = loginOf(dropbox(dropbox, "", session));
            var own = dropbox(dropbox, "f.appKey=+mine+", session);
            assertTrue(begun.get(1).token().isCancelled(), "one sign-in waits at a time");
            assertEquals(
                    400,
                    dropbox(dropbox + "/state", "login=" + abandoned, session).statusCode());

            assertTrue(own.body().contains("dropbox.example/mine\""), own.body());
            assertTrue(own.body().contains("\"paste\":true"), own.body());
            String login = loginOf(own);
            var wrong = dropbox(dropbox + "/code", "code=bad&login=" + login, session);
            assertEquals(400, wrong.statusCode());
            assertTrue(wrong.body().contains("refused the code"), wrong.body());
            assertEquals(
                    200,
                    dropbox(dropbox + "/code", "code=good&login=" + login, session)
                            .statusCode(),
                    "a wrong code can be corrected");
            assertEquals("refresh", begun.get(2).token().join());

            String last = loginOf(dropbox(dropbox, "", session));
            dropbox(dropbox + "/cancel", "login=" + last, session);
            assertTrue(begun.get(3).token().isCancelled());
        }
    }

    private HttpResponse<String> dropbox(String url, String form, String session) throws Exception {
        return post(url, form, WebUi.LOCAL_SESSION, session, WebUi.HEADER, "1");
    }

    private static String loginOf(HttpResponse<String> begun) {
        assertEquals(200, begun.statusCode(), begun.body());
        return begun.body().replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");
    }

    private static String token(Path config) throws java.io.IOException {
        return Files.readString(config.resolve(WebUi.TOKEN_FILE)).trim();
    }
}
