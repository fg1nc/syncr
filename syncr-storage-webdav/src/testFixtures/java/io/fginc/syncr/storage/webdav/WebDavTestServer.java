package io.fginc.syncr.storage.webdav;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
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
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * A small in-process WebDAV server for the tests: OPTIONS, PROPFIND (Depth 0
 * and 1), HEAD, GET, PUT with {@code If-None-Match: *}, MKCOL, DELETE, basic
 * auth, and switches for faults: a status to answer once, a redirect prefix,
 * a truncated store of the next PUT, and a per-resource 403 in listings.
 */
public final class WebDavTestServer implements AutoCloseable {

    public static final String USER = "dav";
    public static final String PASSWORD = "correct-horse";

    public final Map<String, byte[]> files = new ConcurrentHashMap<>();
    public final Set<String> collections = ConcurrentHashMap.newKeySet();
    public final AtomicInteger failNext = new AtomicInteger(0);
    public volatile String retryAfter = "7";
    public final AtomicReference<String> redirectFrom = new AtomicReference<>();
    public volatile boolean truncateNextPut;
    public volatile String forbiddenInListing;
    /** The next MKCOL whose path ends with this loses to another client: the collection appears, the answer is 403. */
    public final AtomicReference<String> loseRaceFor = new AtomicReference<>();

    public final AtomicInteger requests = new AtomicInteger();

    private final HttpServer server;
    private final boolean https;
    private final String prefix;

    private WebDavTestServer(HttpServer server, boolean https, String prefix) {
        this.server = server;
        this.https = https;
        this.prefix = prefix;
        collections.add("");
    }

    public static WebDavTestServer start() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16);
        return configure(server, false, "/dav");
    }

    /** HTTPS with a self-signed certificate made by keytool; {@code keystore} also serves as the trust store. */
    public static WebDavTestServer startTls(Path keystore, String storePassword) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            ks.load(in, storePassword.toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, storePassword.toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);
        HttpsServer server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 16);
        server.setHttpsConfigurator(new HttpsConfigurator(context));
        return configure(server, true, "/dav");
    }

    private static WebDavTestServer configure(HttpServer server, boolean https, String prefix) {
        WebDavTestServer dav = new WebDavTestServer(server, https, prefix);
        server.createContext("/", dav::handle);
        // One client's upload can wait for another client's request, so requests must overlap.
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "webdav-test-server");
            t.setDaemon(true);
            return t;
        }));
        server.start();
        return dav;
    }

    public String url() {
        return (https ? "https" : "http") + "://127.0.0.1:"
                + server.getAddress().getPort() + prefix;
    }

    private void handle(HttpExchange x) throws IOException {
        try {
            requests.incrementAndGet();
            String auth = x.getRequestHeaders().getFirst("Authorization");
            String expected = "Basic "
                    + Base64.getEncoder().encodeToString((USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
            if (!expected.equals(auth)) {
                x.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"dav\"");
                reply(x, 401, "");
                return;
            }
            int fail = failNext.getAndSet(0);
            if (fail != 0) {
                if (fail == 429 || fail == 503) {
                    x.getResponseHeaders().add("Retry-After", retryAfter);
                }
                reply(x, fail, "");
                return;
            }
            String rawPath = x.getRequestURI().getRawPath();
            String from = redirectFrom.get();
            if (from != null && rawPath.startsWith(from)) {
                x.getResponseHeaders().add("Location", url() + "/moved" + rawPath.substring(from.length()));
                reply(x, 301, "");
                return;
            }
            if (!rawPath.startsWith(prefix)) {
                reply(x, 404, "");
                return;
            }
            String path = URLDecoder.decode(rawPath.substring(prefix.length()), StandardCharsets.UTF_8);
            String key = path.replaceAll("^/+", "").replaceAll("/+$", "");
            switch (x.getRequestMethod()) {
                case "OPTIONS" -> {
                    x.getResponseHeaders().add("DAV", "1");
                    reply(x, collections.contains(key) || files.containsKey(key) ? 200 : 404, "");
                }
                case "PROPFIND" -> propfind(x, key);
                case "HEAD" -> {
                    byte[] f = files.get(key);
                    if (f == null && !collections.contains(key)) {
                        reply(x, 404, "");
                    } else {
                        x.getResponseHeaders().add("Content-Length", Integer.toString(f == null ? 0 : f.length));
                        x.sendResponseHeaders(200, -1);
                    }
                }
                case "GET" -> {
                    byte[] f = files.get(key);
                    if (f == null) {
                        reply(x, 404, "");
                    } else {
                        x.sendResponseHeaders(200, f.length == 0 ? -1 : f.length);
                        try (OutputStream out = x.getResponseBody()) {
                            out.write(f);
                        }
                    }
                }
                case "PUT" -> put(x, key);
                case "MKCOL" -> {
                    String contested = loseRaceFor.get();
                    if (contested != null && key.endsWith(contested) && loseRaceFor.compareAndSet(contested, null)) {
                        collections.add(key);
                        reply(x, 403, "");
                    } else if (collections.contains(key) || files.containsKey(key)) {
                        reply(x, 405, "");
                    } else if (key.contains("/") && !collections.contains(key.substring(0, key.lastIndexOf('/')))) {
                        reply(x, 409, "");
                    } else {
                        collections.add(key);
                        reply(x, 201, "");
                    }
                }
                case "DELETE" -> reply(x, files.remove(key) != null || collections.remove(key) ? 204 : 404, "");
                default -> reply(x, 405, "");
            }
        } finally {
            x.close();
        }
    }

    private void put(HttpExchange x, String key) throws IOException {
        int slash = key.lastIndexOf('/');
        String parent = slash < 0 ? "" : key.substring(0, slash);
        if (!collections.contains(parent)) {
            reply(x, 409, "");
            return;
        }
        if ("*".equals(x.getRequestHeaders().getFirst("If-None-Match")) && files.containsKey(key)) {
            reply(x, 412, "");
            return;
        }
        long declared = Long.parseLong(x.getRequestHeaders().getFirst("Content-Length"));
        byte[] body;
        try (InputStream in = x.getRequestBody()) {
            body = in.readNBytes((int) declared);
        } catch (IOException e) {
            return; // the client aborted: nothing stored
        }
        if (body.length != declared) {
            return; // short body: the connection died; nothing stored
        }
        if (truncateNextPut) {
            truncateNextPut = false;
            body = java.util.Arrays.copyOf(body, body.length / 2);
        }
        files.put(key, body);
        reply(x, 201, "");
    }

    private void propfind(HttpExchange x, String key) throws IOException {
        if (!collections.contains(key) && !files.containsKey(key)) {
            reply(x, 404, "");
            return;
        }
        String depth = x.getRequestHeaders().getFirst("Depth");
        StringBuilder sb =
                new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">");
        entry(sb, key, collections.contains(key), collections.contains(key) ? 0 : files.get(key).length, false);
        if ("1".equals(depth) && collections.contains(key)) {
            String p = key.isEmpty() ? "" : key + "/";
            for (String c : collections) {
                if (!c.isEmpty() && c.startsWith(p) && !c.substring(p.length()).contains("/")) {
                    entry(sb, c, true, 0, c.equals(forbiddenInListing));
                }
            }
            for (Map.Entry<String, byte[]> f : files.entrySet()) {
                if (f.getKey().startsWith(p)
                        && !f.getKey().substring(p.length()).contains("/")) {
                    entry(sb, f.getKey(), false, f.getValue().length, f.getKey().equals(forbiddenInListing));
                }
            }
        }
        sb.append("</D:multistatus>");
        byte[] body = sb.toString().getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", "application/xml; charset=utf-8");
        x.sendResponseHeaders(207, body.length);
        try (OutputStream out = x.getResponseBody()) {
            out.write(body);
        }
    }

    private void entry(StringBuilder sb, String key, boolean collection, long length, boolean forbidden) {
        StringBuilder href = new StringBuilder(prefix);
        for (String segment : key.split("/")) {
            if (!segment.isEmpty()) {
                href.append('/').append(WebDavStorageProvider.encode(segment));
            }
        }
        if (collection) {
            href.append('/');
        }
        sb.append("<D:response><D:href>").append(href).append("</D:href>");
        if (forbidden) {
            sb.append("<D:status>HTTP/1.1 403 Forbidden</D:status></D:response>");
            return;
        }
        sb.append("<D:propstat><D:prop><D:resourcetype>")
                .append(collection ? "<D:collection/>" : "")
                .append("</D:resourcetype><D:getcontentlength>")
                .append(length)
                .append("</D:getcontentlength><D:getetag>\"")
                .append(etag(key, collection))
                .append("\"</D:getetag></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>");
    }

    /** Like Apache mod_dav: a collection's ETag moves whenever a direct member is added or removed. */
    private String etag(String key, boolean collection) {
        if (!collection) {
            return Integer.toHexString(java.util.Arrays.hashCode(files.get(key)));
        }
        String p = key.isEmpty() ? "" : key + "/";
        StringBuilder members = new StringBuilder();
        for (String f : new java.util.TreeSet<>(files.keySet())) {
            if (f.startsWith(p) && !f.substring(p.length()).contains("/")) {
                members.append(f).append(':').append(files.get(f).length).append(';');
            }
        }
        for (String c : new java.util.TreeSet<>(collections)) {
            if (!c.isEmpty() && c.startsWith(p) && !c.substring(p.length()).contains("/")) {
                members.append(c).append("/;");
            }
        }
        return Integer.toHexString(members.toString().hashCode());
    }

    private static void reply(HttpExchange x, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream out = x.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
