package io.fginc.syncr.storage.dropbox;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * Enough of the Dropbox HTTP API for the SDK, over HTTPS with a keytool
 * certificate (the SDK only speaks https): OAuth refresh and the exchange of
 * a code from {@link #authorize}, list_folder with
 * cursors and continue, get_latest_cursor, longpoll, get_metadata,
 * create_folder_v2, delete_v2, upload (mode add) and download. A global
 * change generation drives cursors and long polling. Switches: a status
 * to answer once (429 with Retry-After, 401), and a refresh token to
 * refuse.
 */
public final class FakeDropbox implements AutoCloseable {

    public static final String APP_KEY = "app-key-1";
    public static final String REFRESH_TOKEN = "refresh-1";
    public static final String STORE_PASSWORD = "changeit";

    public final Map<String, byte[]> files = new ConcurrentHashMap<>();
    public final java.util.Set<String> folders = ConcurrentHashMap.newKeySet();
    public final AtomicLong generation = new AtomicLong();
    public final AtomicInteger failNext = new AtomicInteger();
    public final AtomicInteger refreshes = new AtomicInteger();
    public final AtomicInteger longpolls = new AtomicInteger();
    public volatile boolean refuseRefresh;
    private final Map<String, Map<String, String>> grants = new ConcurrentHashMap<>();
    private final AtomicInteger tokens = new AtomicInteger();
    private volatile String accessToken = "none";
    private final java.util.Set<String> issuedAccessTokens = ConcurrentHashMap.newKeySet();

    private final HttpsServer server;
    private final Path keystore;

    private FakeDropbox(HttpsServer server, Path keystore) {
        this.server = server;
        this.keystore = keystore;
        folders.add("");
    }

    public static FakeDropbox start(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path keystore = dir.resolve("dropbox.p12");
        Process kt = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "keytool")
                                .toString(),
                        "-genkeypair",
                        "-alias",
                        "dbx",
                        "-keyalg",
                        "EC",
                        "-groupname",
                        "secp256r1",
                        "-dname",
                        "CN=127.0.0.1",
                        "-ext",
                        "SAN=ip:127.0.0.1",
                        "-validity",
                        "2",
                        "-storetype",
                        "PKCS12",
                        "-keystore",
                        keystore.toString(),
                        "-storepass",
                        STORE_PASSWORD,
                        "-keypass",
                        STORE_PASSWORD)
                .redirectErrorStream(true)
                .start();
        String out = new String(kt.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (kt.waitFor() != 0) {
            throw new IOException("keytool failed: " + out);
        }
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            ks.load(in, STORE_PASSWORD.toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, STORE_PASSWORD.toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);
        HttpsServer server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16);
        server.setHttpsConfigurator(new HttpsConfigurator(context));
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "fake-dropbox");
            t.setDaemon(true);
            return t;
        }));
        FakeDropbox fake = new FakeDropbox(server, keystore);
        server.createContext("/", fake::handle);
        server.start();
        return fake;
    }

    /** {@code host:port}, what the provider's {@code endpoint} takes. */
    public String endpoint() {
        return "127.0.0.1:" + server.getAddress().getPort();
    }

    public Path keystore() {
        return keystore;
    }

    /** Provider configuration for a repository folder. */
    public Map<String, String> config(String root) {
        Map<String, String> m = new java.util.HashMap<>();
        m.put(DropboxStorageProviderFactory.ROOT, root);
        m.put(DropboxStorageProviderFactory.APP_KEY, APP_KEY);
        m.put(DropboxStorageProviderFactory.ENDPOINT, endpoint());
        m.put(DropboxStorageProviderFactory.TRUST_STORE, keystore.toString());
        return m;
    }

    private void handle(HttpExchange x) throws IOException {
        // Past its limit of idle connections the JDK server closes one it has just answered on, unannounced,
        // and an upload sent on it is lost. Announced, the client opens a new connection instead.
        x.getResponseHeaders().set("Connection", "close");
        try {
            String path = x.getRequestURI().getPath();
            if (path.equals("/oauth2/token")) {
                token(x);
                return;
            }
            String auth = x.getRequestHeaders().getFirst("Authorization");
            boolean anonymous = path.equals("/2/files/list_folder/longpoll"); // the notify host takes no token
            if (!anonymous
                    && (auth == null
                            || !auth.startsWith("Bearer ")
                            || !issuedAccessTokens.contains(auth.substring("Bearer ".length())))) {
                json(
                        x,
                        401,
                        "{\"error_summary\":\"invalid_access_token/...\",\"error\":{\".tag\":\"invalid_access_token\"}}");
                return;
            }
            int fail = failNext.getAndSet(0);
            if (fail == 429) {
                x.getResponseHeaders().add("Retry-After", "1");
                json(
                        x,
                        429,
                        "{\"error_summary\":\"too_many_requests/...\",\"error\":{\"reason\":{\".tag\":\"too_many_requests\"},\"retry_after\":1}}");
                return;
            }
            if (fail != 0) {
                json(x, fail, "{\"error_summary\":\"other/...\",\"error\":{\".tag\":\"other\"}}");
                return;
            }
            switch (path) {
                case "/2/files/list_folder" -> listFolder(x, Json.parse(body(x)), false);
                case "/2/files/list_folder/continue" -> listFolder(x, Json.parse(body(x)), true);
                case "/2/files/list_folder/get_latest_cursor" -> {
                    Map<String, Object> arg = Json.parse(body(x));
                    String p = key((String) arg.get("path"));
                    if (!folders.contains(p)) {
                        json(x, 409, notFound("path"));
                        return;
                    }
                    json(
                            x,
                            200,
                            "{\"cursor\":"
                                    + Json.quote(cursor(
                                            p,
                                            Boolean.TRUE.equals(arg.get("recursive")),
                                            Integer.MAX_VALUE,
                                            generation.get()))
                                    + "}");
                }
                case "/2/files/list_folder/longpoll" -> longpoll(x, Json.parse(body(x)));
                case "/2/files/get_metadata" -> {
                    String p = key((String) Json.parse(body(x)).get("path"));
                    if (files.containsKey(p)) {
                        json(x, 200, fileJson(p));
                    } else if (folders.contains(p) && !p.isEmpty()) {
                        json(x, 200, folderJson(p));
                    } else {
                        json(x, 409, notFound("path"));
                    }
                }
                case "/2/files/create_folder_v2" -> {
                    String p = key((String) Json.parse(body(x)).get("path"));
                    if (folders.contains(p) || files.containsKey(p)) {
                        json(
                                x,
                                409,
                                "{\"error_summary\":\"path/conflict/folder/...\",\"error\":{\".tag\":\"path\",\"path\":{\".tag\":\"conflict\",\"conflict\":{\".tag\":\"folder\"}}}}");
                        return;
                    }
                    mkdirs(p);
                    json(x, 200, "{\"metadata\":" + folderJson(p) + "}");
                }
                case "/2/files/delete_v2" -> {
                    String p = key((String) Json.parse(body(x)).get("path"));
                    byte[] removed = files.remove(p);
                    if (removed == null) {
                        json(x, 409, notFound("path_lookup"));
                        return;
                    }
                    generation.incrementAndGet();
                    json(
                            x,
                            200,
                            "{\"metadata\":{\".tag\":\"file\",\"name\":" + Json.quote(name(p)) + ",\"path_lower\":"
                                    + Json.quote("/" + p) + ",\"path_display\":" + Json.quote("/" + p)
                                    + ",\"id\":\"id:deleted\",\"client_modified\":\"2026-01-01T00:00:00Z\",\"server_modified\":\"2026-01-01T00:00:00Z\",\"rev\":\"0123456789abcdef\",\"size\":"
                                    + removed.length + "}}");
                }
                case "/2/files/upload" -> upload(x);
                case "/2/files/download" -> download(x);
                default -> json(x, 404, "{\"error_summary\":\"unknown\"}");
            }
        } finally {
            x.close();
        }
    }

    /** What the person's click on Allow gives: a code good once, for the address the app opened. */
    public String authorize(String url) {
        Map<String, String> asked = form(java.net.URI.create(url).getRawQuery());
        String code = "code-" + tokens.incrementAndGet();
        grants.put(code, asked);
        return code;
    }

    /** The parameters of an address or of a posted form. */
    public static Map<String, String> form(String encoded) {
        Map<String, String> form = new LinkedHashMap<>();
        for (String pair : encoded.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                form.put(
                        URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return form;
    }

    private static String challenge(String verifier) {
        try {
            return java.util.Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(java.security.MessageDigest.getInstance("SHA-256")
                            .digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void exchange(HttpExchange x, Map<String, String> form) throws IOException {
        Map<String, String> asked = grants.remove(form.getOrDefault("code", ""));
        if (asked == null
                || !asked.get("client_id").equals(form.get("client_id"))
                || !java.util.Objects.equals(asked.get("redirect_uri"), form.get("redirect_uri"))
                || !challenge(form.getOrDefault("code_verifier", "")).equals(asked.get("code_challenge"))) {
            json(x, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"code doesn't exist or has expired\"}");
            return;
        }
        json(
                x,
                200,
                "{\"access_token\":\"unused\",\"token_type\":\"bearer\",\"expires_in\":14400,\"refresh_token\":"
                        + Json.quote(REFRESH_TOKEN)
                        + ",\"uid\":\"1\",\"account_id\":\"dbid:1\",\"scope\":\"files.content.read\"}");
    }

    private void token(HttpExchange x) throws IOException {
        Map<String, String> form = form(body(x));
        if ("authorization_code".equals(form.get("grant_type"))) {
            exchange(x, form);
            return;
        }
        refreshes.incrementAndGet();
        if (refuseRefresh
                || !REFRESH_TOKEN.equals(form.get("refresh_token"))
                || !APP_KEY.equals(form.get("client_id"))) {
            json(x, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"refresh token is invalid or revoked\"}");
            return;
        }
        accessToken = "access-" + tokens.incrementAndGet();
        issuedAccessTokens.add(accessToken);
        json(
                x,
                200,
                "{\"access_token\":" + Json.quote(accessToken) + ",\"token_type\":\"bearer\",\"expires_in\":14400}");
    }

    /** Cursors are {@code path|recursive|offset|generation}; a listing's entries are stable within one generation. */
    private static String cursor(String path, boolean recursive, int offset, long generation) {
        return path + "|" + recursive + "|" + offset + "|" + generation;
    }

    private void listFolder(HttpExchange x, Map<String, Object> arg, boolean isContinue) throws IOException {
        String p;
        boolean recursive;
        int offset;
        int limit;
        if (isContinue) {
            String[] c = ((String) arg.get("cursor")).split("\\|", -1);
            p = c[0];
            recursive = Boolean.parseBoolean(c[1]);
            offset = Integer.parseInt(c[2]);
            limit = 2000;
        } else {
            p = key((String) arg.get("path"));
            recursive = Boolean.TRUE.equals(arg.get("recursive"));
            offset = 0;
            limit = arg.get("limit") instanceof Number n ? n.intValue() : 2000;
            if (!folders.contains(p)) {
                json(x, 409, notFound("path"));
                return;
            }
        }
        List<String> entries = entries(p, recursive);
        int end = Math.min(entries.size(), offset + limit);
        StringBuilder sb = new StringBuilder("{\"entries\":[");
        for (int i = offset; i < end; i++) {
            if (i > offset) {
                sb.append(',');
            }
            sb.append(entries.get(i));
        }
        boolean more = end < entries.size();
        sb.append("],\"cursor\":")
                .append(Json.quote(cursor(p, recursive, end, generation.get())))
                .append(",\"has_more\":")
                .append(more)
                .append('}');
        json(x, 200, sb.toString());
    }

    private List<String> entries(String p, boolean recursive) {
        String prefix = p.isEmpty() ? "" : p + "/";
        TreeMap<String, String> out = new TreeMap<>();
        for (String f : folders) {
            if (!f.isEmpty()
                    && f.startsWith(prefix)
                    && (recursive || !f.substring(prefix.length()).contains("/"))) {
                out.put(f, folderJson(f));
            }
        }
        for (String f : files.keySet()) {
            if (f.startsWith(prefix)
                    && (recursive || !f.substring(prefix.length()).contains("/"))) {
                out.put(f, fileJson(f));
            }
        }
        return new ArrayList<>(out.values());
    }

    private void longpoll(HttpExchange x, Map<String, Object> arg) throws IOException {
        longpolls.incrementAndGet();
        String[] c = ((String) arg.get("cursor")).split("\\|", -1);
        long since = Long.parseLong(c[3]);
        long timeout = arg.get("timeout") instanceof Number n ? n.longValue() : 30;
        long deadline = System.currentTimeMillis() + Math.min(timeout, 5) * 1000; // tests never wait the real minimum
        while (generation.get() == since && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        json(x, 200, "{\"changes\":" + (generation.get() != since) + "}");
    }

    private void upload(HttpExchange x) throws IOException {
        Map<String, Object> arg = Json.parse(x.getRequestHeaders().getFirst("Dropbox-API-Arg"));
        String p = key((String) arg.get("path"));
        Object mode = arg.get("mode");
        String tag = mode instanceof Map<?, ?> m ? String.valueOf(m.get(".tag")) : String.valueOf(mode);
        byte[] bytes;
        try (InputStream in = x.getRequestBody()) {
            bytes = in.readAllBytes();
        }
        String declared = x.getRequestHeaders().getFirst("Content-Length");
        if (declared != null && Long.parseLong(declared) != bytes.length) {
            return; // the connection died mid-body: nothing stored
        }
        if (folders.contains(p)) {
            json(
                    x,
                    409,
                    "{\"error_summary\":\"path/conflict/folder/...\",\"error\":{\".tag\":\"path\",\"reason\":{\".tag\":\"conflict\",\"conflict\":{\".tag\":\"folder\"}},\"upload_session_id\":\"x\"}}");
            return;
        }
        int slash = p.lastIndexOf('/');
        mkdirs(slash < 0 ? "" : p.substring(0, slash));
        // Mode "add" decides the conflict and stores in one step, as the service documents it.
        if (tag.equals("overwrite")) {
            files.put(p, bytes);
        } else if (files.putIfAbsent(p, bytes) != null) {
            json(
                    x,
                    409,
                    "{\"error_summary\":\"path/conflict/file/...\",\"error\":{\".tag\":\"path\",\"reason\":{\".tag\":\"conflict\",\"conflict\":{\".tag\":\"file\"}},\"upload_session_id\":\"x\"}}");
            return;
        }
        generation.incrementAndGet();
        json(x, 200, fileJson(p));
    }

    private void download(HttpExchange x) throws IOException {
        Map<String, Object> arg = Json.parse(x.getRequestHeaders().getFirst("Dropbox-API-Arg"));
        String p = key((String) arg.get("path"));
        byte[] bytes = files.get(p);
        if (bytes == null) {
            json(x, 409, notFound("path"));
            return;
        }
        x.getResponseHeaders().add("Dropbox-API-Result", fileJson(p));
        x.getResponseHeaders().add("Content-Type", "application/octet-stream");
        x.sendResponseHeaders(200, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream out = x.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    private void mkdirs(String p) {
        StringBuilder current = new StringBuilder();
        for (String segment : p.split("/")) {
            if (segment.isEmpty()) {
                continue;
            }
            if (current.length() > 0) {
                current.append('/');
            }
            current.append(segment);
            if (folders.add(current.toString())) {
                generation.incrementAndGet();
            }
        }
    }

    private static String key(String path) {
        String k = path == null ? "" : path.replaceAll("^/+", "").replaceAll("/+$", "");
        return k.toLowerCase(java.util.Locale.ROOT);
    }

    private static String name(String key) {
        int slash = key.lastIndexOf('/');
        return slash < 0 ? key : key.substring(slash + 1);
    }

    private String fileJson(String p) {
        byte[] bytes = files.get(p);
        return "{\".tag\":\"file\",\"name\":" + Json.quote(name(p)) + ",\"path_lower\":" + Json.quote("/" + p)
                + ",\"path_display\":" + Json.quote("/" + p)
                + ",\"id\":" + Json.quote("id:" + Integer.toHexString(p.hashCode()))
                + ",\"client_modified\":\"2026-01-01T00:00:00Z\",\"server_modified\":\"2026-01-01T00:00:00Z\",\"rev\":\"0123456789abcdef\",\"size\":"
                + (bytes == null ? 0 : bytes.length) + ",\"is_downloadable\":true}";
    }

    private static String folderJson(String p) {
        return "{\".tag\":\"folder\",\"name\":" + Json.quote(name(p)) + ",\"path_lower\":" + Json.quote("/" + p)
                + ",\"path_display\":" + Json.quote("/" + p) + ",\"id\":"
                + Json.quote("id:" + Integer.toHexString(p.hashCode())) + "}";
    }

    private static String notFound(String tag) {
        return "{\"error_summary\":\"" + tag + "/not_found/...\",\"error\":{\".tag\":\"" + tag + "\",\"" + tag
                + "\":{\".tag\":\"not_found\"}}}";
    }

    private static String body(HttpExchange x) throws IOException {
        try (InputStream in = x.getRequestBody()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void json(HttpExchange x, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", "application/json");
        x.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = x.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }

    /** A small JSON reader for the flat and lightly nested objects the SDK sends. */
    static final class Json {
        private final String s;
        private int i;

        private Json(String s) {
            this.s = s == null ? "{}" : s;
        }

        static Map<String, Object> parse(String text) {
            Json j = new Json(text);
            j.ws();
            Object v = j.value();
            return v instanceof Map<?, ?> m ? castMap(m) : Map.of();
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> castMap(Map<?, ?> m) {
            return (Map<String, Object>) m;
        }

        private Object value() {
            ws();
            char c = s.charAt(i);
            if (c == '{') {
                i++;
                Map<String, Object> m = new LinkedHashMap<>();
                ws();
                if (s.charAt(i) == '}') {
                    i++;
                    return m;
                }
                while (true) {
                    ws();
                    String k = string();
                    ws();
                    i++; // :
                    m.put(k, value());
                    ws();
                    if (s.charAt(i) == ',') {
                        i++;
                        continue;
                    }
                    i++; // }
                    return m;
                }
            }
            if (c == '[') {
                i++;
                List<Object> l = new ArrayList<>();
                ws();
                if (s.charAt(i) == ']') {
                    i++;
                    return l;
                }
                while (true) {
                    l.add(value());
                    ws();
                    if (s.charAt(i) == ',') {
                        i++;
                        continue;
                    }
                    i++;
                    return l;
                }
            }
            if (c == '"') {
                return string();
            }
            if (s.startsWith("true", i)) {
                i += 4;
                return Boolean.TRUE;
            }
            if (s.startsWith("false", i)) {
                i += 5;
                return Boolean.FALSE;
            }
            if (s.startsWith("null", i)) {
                i += 4;
                return null;
            }
            int start = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
                i++;
            }
            String num = s.substring(start, i);
            return num.contains(".") || num.contains("e") || num.contains("E")
                    ? Double.parseDouble(num)
                    : Long.parseLong(num);
        }

        private String string() {
            StringBuilder sb = new StringBuilder();
            i++; // opening quote
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    char e = s.charAt(i++);
                    switch (e) {
                        case 'n' -> sb.append('\n');
                        case 't' -> sb.append('\t');
                        case 'r' -> sb.append('\r');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'u' -> {
                            sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                        }
                        default -> sb.append(e);
                    }
                } else {
                    sb.append(c);
                }
            }
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }

        static String quote(String v) {
            StringBuilder sb = new StringBuilder("\"");
            for (char c : v.toCharArray()) {
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\n' -> sb.append("\\n");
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
    }
}
