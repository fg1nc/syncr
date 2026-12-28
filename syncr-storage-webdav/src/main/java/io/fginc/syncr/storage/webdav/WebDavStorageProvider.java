package io.fginc.syncr.storage.webdav;

import io.fginc.syncr.storage.spi.Capabilities;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/** See the package documentation. Sessions share one HTTP client and remember the collections they created. */
public final class WebDavStorageProvider implements StorageProvider {

    private static final Capabilities CAPABILITIES =
            new Capabilities(false, false, false, true, false, false, false, true);
    private static final String DAV = "DAV:";
    private static final int MAX_MULTISTATUS_BYTES = 64 * 1024 * 1024;
    private static final String PROPFIND_BODY =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?><D:propfind xmlns:D=\"DAV:\"><D:prop><D:resourcetype/><D:getcontentlength/></D:prop></D:propfind>";

    private final WebDavStorageProviderFactory.Settings settings;
    private final HttpClient client;
    private final Optional<String> authorization;
    private final Set<String> knownCollections = ConcurrentHashMap.newKeySet();
    /** One lock per collection url, so that only one transfer creates it. */
    private final Map<String, Object> creating = new ConcurrentHashMap<>();

    private WebDavStorageProvider(
            WebDavStorageProviderFactory.Settings settings, HttpClient client, Optional<String> authorization) {
        this.settings = settings;
        this.client = client;
        this.authorization = authorization;
    }

    static WebDavStorageProvider open(WebDavStorageProviderFactory.Settings settings, Credentials credentials) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(settings.timeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(settings.proxy()
                        .map(p -> ProxySelector.of(new InetSocketAddress(
                                p.substring(0, p.lastIndexOf(':')),
                                Integer.parseInt(p.substring(p.lastIndexOf(':') + 1)))))
                        .orElseGet(ProxySelector::getDefault));
        settings.trustStore().ifPresent(path -> builder.sslContext(sslContext(path, credentials)));
        Optional<String> authorization = settings.user()
                .map(u -> "Basic "
                        + Base64.getEncoder()
                                .encodeToString((u + ":"
                                                + credentials
                                                        .get(WebDavStorageProviderFactory.PASSWORD)
                                                        .orElse(""))
                                        .getBytes(StandardCharsets.UTF_8)));
        WebDavStorageProvider provider = new WebDavStorageProvider(settings, builder.build(), authorization);
        provider.probe();
        return provider;
    }

    private static SSLContext sslContext(java.nio.file.Path trustStore, Credentials credentials) {
        try (InputStream in = Files.newInputStream(trustStore)) {
            KeyStore ks = KeyStore.getInstance(trustStore.toString().endsWith(".jks") ? "JKS" : "PKCS12");
            ks.load(
                    in,
                    credentials
                            .get(WebDavStorageProviderFactory.TRUST_STORE_PASSWORD)
                            .map(String::toCharArray)
                            .orElse(null));
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, tmf.getTrustManagers(), null);
            return context;
        } catch (IOException | java.security.GeneralSecurityException e) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION,
                    "cannot load trust store " + trustStore + ": " + e.getMessage(),
                    null,
                    e);
        }
    }

    /** Verifies reachability, TLS trust and credentials once, so configuration errors surface at open. */
    private void probe() {
        HttpResponse<Void> response = send(
                request(settings.url()).method("OPTIONS", HttpRequest.BodyPublishers.noBody()),
                HttpResponse.BodyHandlers.discarding(),
                "reach " + settings.url());
        int status = response.statusCode();
        if (status == 404) {
            mkcols(settings.url());
        } else if (status == 405) {
            // Some servers (Apache mod_dav on a collection) refuse OPTIONS but
            // still speak DAV; MKCOL/PROPFIND are what we need.
            knownCollections.add(settings.url().toString());
        } else if (status >= 400) {
            throw classify(status, response, "reach " + settings.url());
        }
    }

    @Override
    public Capabilities capabilities() {
        return CAPABILITIES;
    }

    /** One connection each on HTTP/1.1, and few enough for a small server's worker pool. */
    @Override
    public int parallelTransfers() {
        return 4;
    }

    private URI collection(String namespace) {
        StringBuilder sb = new StringBuilder(settings.url().toString());
        for (String segment : namespace.split("/")) {
            if (!segment.isEmpty()) {
                sb.append(encode(segment)).append('/');
            }
        }
        return URI.create(sb.toString());
    }

    private URI resource(ObjectKey key) {
        return URI.create(collection(key.namespace()).toString() + encode(key.name()));
    }

    /** Percent-encodes one path segment (RFC 3986 unreserved characters stay as they are). */
    static String encode(String segment) {
        StringBuilder sb = new StringBuilder();
        for (byte b : segment.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            boolean unreserved = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '.'
                    || c == '_'
                    || c == '~';
            if (unreserved) {
                sb.append((char) c);
            } else {
                sb.append('%').append(String.format("%02X", c));
            }
        }
        return sb.toString();
    }

    private HttpRequest.Builder request(URI uri) {
        HttpRequest.Builder b =
                HttpRequest.newBuilder(uri).timeout(settings.timeout()).header("User-Agent", "syncr");
        authorization.ifPresent(a -> b.header("Authorization", a));
        return b;
    }

    private <T> HttpResponse<T> send(HttpRequest.Builder request, HttpResponse.BodyHandler<T> handler, String what) {
        try {
            return client.send(request.build(), handler);
        } catch (SSLException e) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION,
                    "TLS: " + e.getMessage() + " (is the server's CA in " + WebDavStorageProviderFactory.TRUST_STORE
                            + "?)",
                    null,
                    e);
        } catch (IOException e) {
            if (e.getCause() instanceof SSLException ssl) {
                throw new StorageException(FailureKind.INVALID_CONFIGURATION, "TLS: " + ssl.getMessage(), null, e);
            }
            throw new StorageException(
                    FailureKind.RETRYABLE_TRANSPORT, "cannot " + what + ": " + e.getMessage(), null, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "interrupted while trying to " + what, null, e);
        }
    }

    private static StorageException classify(int status, HttpResponse<?> response, String what) {
        return switch (status) {
            case 401 ->
                new StorageException(
                        FailureKind.AUTH_REQUIRED, "authentication failed (" + status + ") trying to " + what);
            case 403 -> new StorageException(FailureKind.FORBIDDEN, "forbidden (403) trying to " + what);
            case 404, 410 -> new StorageException(FailureKind.NOT_FOUND, "not found trying to " + what);
            case 423 ->
                new StorageException(FailureKind.RETRYABLE_TRANSPORT, "resource locked (423) trying to " + what);
            case 429, 503 ->
                new StorageException(
                        FailureKind.RATE_LIMITED,
                        "server busy (" + status + ", retry after "
                                + response.headers().firstValue("Retry-After").orElse("?") + " s) trying to " + what,
                        response.headers()
                                .firstValue("Retry-After")
                                .map(WebDavStorageProvider::retryDelay)
                                .orElse(null),
                        null);
            case 507 ->
                new StorageException(FailureKind.QUOTA_EXCEEDED, "insufficient storage (507) trying to " + what);
            case 301, 302, 307, 308 ->
                new StorageException(
                        FailureKind.INVALID_CONFIGURATION,
                        "the server redirects to "
                                + response.headers().firstValue("Location").orElse("?") + "; use that url");
            default -> new StorageException(FailureKind.RETRYABLE_TRANSPORT, "HTTP " + status + " trying to " + what);
        };
    }

    /** HTTP Retry-After is either nonnegative seconds or an HTTP date. Invalid hints are ignored. */
    static java.time.Duration retryDelay(String value) {
        try {
            if (value.matches("[0-9]+")) {
                return java.time.Duration.ofSeconds(Long.parseLong(value));
            }
            java.time.Instant deadline = java.time.ZonedDateTime.parse(
                            value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant();
            java.time.Duration delay = java.time.Duration.between(java.time.Instant.now(), deadline);
            return delay.isNegative() ? java.time.Duration.ZERO : delay;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    /** Creates every collection on the way to {@code uri} (itself included); existing ones are fine. */
    private void mkcols(URI uri) {
        String base = settings.url().getRawPath();
        String path = uri.getRawPath();
        String rest = path.startsWith(base) ? path.substring(base.length()) : path;
        StringBuilder current = new StringBuilder(settings.url().toString());
        ensureCollection(URI.create(current.toString()), 0);
        for (String segment : rest.split("/")) {
            if (segment.isEmpty()) {
                continue;
            }
            current.append(segment).append('/');
            ensureCollection(URI.create(current.toString()), 0);
        }
    }

    /**
     * MKCOL, creating missing parents first when the server answers 409. The
     * walk up stops at the host root: a path prefix that is not a collection
     * (a server's DAV mount point) is a configuration problem, reported as such.
     *
     * <p>Transfers of one session that need the same new collection wait for
     * the first of them to create it, whatever the others are doing.
     */
    private void ensureCollection(URI target, int depth) {
        String key = target.toString();
        if (knownCollections.contains(key)) {
            return;
        }
        synchronized (creating.computeIfAbsent(key, k -> new Object())) {
            if (!knownCollections.contains(key)) {
                createCollection(target, key, depth);
            }
        }
    }

    private void createCollection(URI target, String key, int depth) {
        HttpResponse<Void> response = mkcol(target);
        int status = response.statusCode();
        if (status == 409 && depth < 32) {
            URI parent = parent(target);
            if (parent != null) {
                ensureCollection(parent, depth + 1);
                response = mkcol(target);
                status = response.statusCode();
            }
        }
        if (status == 403) {
            // mod_dav answers 403, not 405, to the loser when two clients create a collection at the
            // same instant. Asked again it says 405 if the collection is there, and 403 if it means it.
            response = mkcol(target);
            status = response.statusCode();
        }
        if (status == 201 || status == 405 || status == 301 || status == 302 || status < 300) {
            knownCollections.add(key); // 405: already there; a redirect on MKCOL also means it exists on some servers
            return;
        }
        if (status == 409) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION,
                    "cannot create " + target + ": a parent of the configured url is not a collection on this server");
        }
        throw classify(status, response, "create collection " + target);
    }

    private HttpResponse<Void> mkcol(URI target) {
        return send(
                request(target).method("MKCOL", HttpRequest.BodyPublishers.noBody()),
                HttpResponse.BodyHandlers.discarding(),
                "create collection " + target);
    }

    private static URI parent(URI uri) {
        String path = uri.getRawPath();
        String trimmed = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        int slash = trimmed.lastIndexOf('/');
        if (slash <= 0) {
            return null;
        }
        return URI.create(uri.getScheme() + "://" + uri.getRawAuthority() + trimmed.substring(0, slash + 1));
    }

    @Override
    public ListPage list(String namespace, Optional<String> pageToken) {
        URI dir = collection(namespace);
        HttpResponse<InputStream> response = send(
                request(dir)
                        .method("PROPFIND", HttpRequest.BodyPublishers.ofString(PROPFIND_BODY))
                        .header("Depth", "1")
                        .header("Content-Type", "application/xml; charset=utf-8"),
                HttpResponse.BodyHandlers.ofInputStream(),
                "list " + dir);
        int status = response.statusCode();
        if (status == 404) {
            drain(response);
            return new ListPage(List.of(), Optional.empty());
        }
        if (status != 207) {
            drain(response);
            throw classify(status, response, "list " + dir);
        }
        List<String> names = new ArrayList<>();
        List<String> children = new ArrayList<>();
        parseMultistatus(response, dir, names, children);
        Collections.sort(names);
        Collections.sort(children);
        int start = pageToken.map(Integer::parseInt).orElse(0);
        int end = Math.min(names.size(), start + settings.pageSize());
        Optional<String> next = end < names.size() ? Optional.of(Integer.toString(end)) : Optional.empty();
        return new ListPage(names.subList(start, end), start == 0 ? children : List.of(), next);
    }

    private static void drain(HttpResponse<InputStream> response) {
        try (InputStream in = response.body()) {
            in.transferTo(OutputStream.nullOutputStream());
        } catch (IOException ignored) {
            // the connection is dropped; nothing to keep
        }
    }

    /** Each entry's own status decides: a 207 can carry per-resource failures. */
    private void parseMultistatus(
            HttpResponse<InputStream> response, URI dir, List<String> names, List<String> children) {
        byte[] body;
        try (InputStream in = response.body()) {
            body = in.readNBytes(MAX_MULTISTATUS_BYTES + 1);
        } catch (IOException e) {
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot read listing of " + dir, null, e);
        }
        if (body.length > MAX_MULTISTATUS_BYTES) {
            throw new StorageException(
                    FailureKind.INTEGRITY_FAILURE,
                    "listing of " + dir + " exceeds " + MAX_MULTISTATUS_BYTES + " bytes");
        }
        Document doc;
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            doc = f.newDocumentBuilder().parse(new java.io.ByteArrayInputStream(body));
        } catch (Exception e) {
            throw new StorageException(
                    FailureKind.INTEGRITY_FAILURE,
                    "unreadable multistatus from " + dir + ": " + e.getMessage(),
                    null,
                    e);
        }
        String dirPath = stripTrailingSlash(dir.getPath());
        NodeList responses = doc.getElementsByTagNameNS(DAV, "response");
        for (int i = 0; i < responses.getLength(); i++) {
            Element r = (Element) responses.item(i);
            String href = text(r, "href");
            if (href == null) {
                continue;
            }
            String path = href.startsWith("http") ? URI.create(href).getPath() : href;
            path = URLDecoder.decode(stripTrailingSlash(path).replace("+", "%2B"), StandardCharsets.UTF_8);
            if (!path.startsWith(dirPath + "/")) {
                continue; // the collection itself, or something outside it
            }
            String name = path.substring(dirPath.length() + 1);
            if (name.isEmpty() || name.contains("/")) {
                continue;
            }
            boolean ok = false;
            boolean collection = false;
            NodeList propstats = r.getElementsByTagNameNS(DAV, "propstat");
            for (int j = 0; j < propstats.getLength(); j++) {
                Element ps = (Element) propstats.item(j);
                String st = text(ps, "status");
                if (st != null && !st.contains(" 200 ")) {
                    continue;
                }
                ok = true;
                if (ps.getElementsByTagNameNS(DAV, "collection").getLength() > 0) {
                    collection = true;
                }
            }
            String responseStatus = directText(r, "status");
            if (responseStatus != null && !responseStatus.contains(" 200 ")) {
                continue; // this entry failed; it is not listed, never deleted
            }
            if (!ok && propstats.getLength() > 0) {
                continue;
            }
            if (name.startsWith(".")) {
                continue;
            }
            if (collection) {
                children.add(name);
            } else {
                names.add(name);
            }
        }
    }

    private static String stripTrailingSlash(String s) {
        return s.endsWith("/") && s.length() > 1 ? s.substring(0, s.length() - 1) : s;
    }

    private static String text(Element parent, String local) {
        NodeList list = parent.getElementsByTagNameNS(DAV, local);
        return list.getLength() == 0 ? null : list.item(0).getTextContent().trim();
    }

    /** Only a direct child, so a response-level status is not confused with a propstat status. */
    private static String directText(Element parent, String local) {
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && DAV.equals(e.getNamespaceURI()) && local.equals(e.getLocalName())) {
                return e.getTextContent().trim();
            }
        }
        return null;
    }

    @Override
    public long get(ObjectKey key, OutputStream destination, long maxLength) {
        URI uri = resource(key);
        HttpResponse<InputStream> response =
                send(request(uri).GET(), HttpResponse.BodyHandlers.ofInputStream(), "read " + key);
        int status = response.statusCode();
        if (status != 200) {
            drain(response);
            throw classify(status, response, "read " + key);
        }
        Optional<Long> declared = response.headers().firstValueAsLong("Content-Length").stream()
                .boxed()
                .findFirst();
        if (declared.isPresent() && declared.get() > maxLength) {
            drain(response);
            throw new StorageException(
                    FailureKind.INTEGRITY_FAILURE,
                    key + " is " + declared.get() + " bytes, caller accepts " + maxLength);
        }
        try (InputStream in = response.body()) {
            byte[] buf = new byte[64 * 1024];
            long copied = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                copied += n;
                if (copied > maxLength) {
                    throw new StorageException(FailureKind.INTEGRITY_FAILURE, key + " exceeds " + maxLength + " bytes");
                }
                destination.write(buf, 0, n);
            }
            if (declared.isPresent() && copied != declared.get()) {
                throw new StorageException(
                        FailureKind.RETRYABLE_TRANSPORT,
                        key + ": connection closed after " + copied + " of " + declared.get() + " bytes");
            }
            return copied;
        } catch (IOException e) {
            throw new StorageException(
                    FailureKind.RETRYABLE_TRANSPORT, "cannot read " + key + ": " + e.getMessage(), null, e);
        }
    }

    @Override
    public PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
        URI uri = resource(key);
        Optional<Long> existing = head(uri, key);
        if (existing.isPresent()) {
            return reconcile(key, uri, source, length, existing.get());
        }
        mkcols(collection(key.namespace()));
        int status = upload(uri, source, length, true, key);
        if (status == 412) {
            Optional<Long> raced = head(uri, key);
            if (raced.isPresent()) {
                return reconcile(key, uri, source, length, raced.get());
            }
            throw new StorageException(
                    FailureKind.RETRYABLE_TRANSPORT, key + ": precondition failed but nothing there; retry");
        }
        if (status == 409) {
            // A parent collection appeared missing: create them and try once more.
            knownCollections.clear();
            mkcols(collection(key.namespace()));
            status = upload(uri, source, length, true, key);
        }
        return status < 300 ? PutOutcome.CONFIRMED : PutOutcome.UNKNOWN;
    }

    /** The name is taken: identical bytes are a retry, a shorter prefix is an interrupted upload to finish, anything else is refused. */
    private PutOutcome reconcile(ObjectKey key, URI uri, ReplayableSource source, long length, long existingLength) {
        Comparison c = compare(uri, key, source, length, existingLength);
        return switch (c) {
            case SAME -> PutOutcome.CONFIRMED;
            case PREFIX -> upload(uri, source, length, false, key) < 300 ? PutOutcome.CONFIRMED : PutOutcome.UNKNOWN;
            case DIFFERENT ->
                throw new StorageException(FailureKind.INTEGRITY_FAILURE, "different bytes under existing " + key);
        };
    }

    private enum Comparison {
        SAME,
        PREFIX,
        DIFFERENT
    }

    private Comparison compare(URI uri, ObjectKey key, ReplayableSource source, long length, long existingLength) {
        if (existingLength > length) {
            return Comparison.DIFFERENT;
        }
        HttpResponse<InputStream> response =
                send(request(uri).GET(), HttpResponse.BodyHandlers.ofInputStream(), "read " + key);
        if (response.statusCode() != 200) {
            drain(response);
            throw classify(response.statusCode(), response, "read " + key);
        }
        try (InputStream a = response.body();
                InputStream b = source.open()) {
            byte[] bufA = new byte[8192];
            byte[] bufB = new byte[8192];
            long seen = 0;
            while (true) {
                int na = a.readNBytes(bufA, 0, bufA.length);
                int nb = b.readNBytes(bufB, 0, Math.min(bufB.length, na == 0 ? 1 : na));
                if (na == 0) {
                    return seen == length
                            ? Comparison.SAME
                            : (nb > 0 || seen < length ? Comparison.PREFIX : Comparison.SAME);
                }
                if (nb < na || !Arrays.equals(bufA, 0, na, bufB, 0, na)) {
                    return Comparison.DIFFERENT;
                }
                seen += na;
            }
        } catch (IOException e) {
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot compare " + key, null, e);
        }
    }

    private Optional<Long> head(URI uri, ObjectKey key) {
        HttpResponse<Void> response = send(
                request(uri).method("HEAD", HttpRequest.BodyPublishers.noBody()),
                HttpResponse.BodyHandlers.discarding(),
                "check " + key);
        int status = response.statusCode();
        if (status == 404 || status == 410) {
            return Optional.empty();
        }
        if (status >= 400) {
            throw classify(status, response, "check " + key);
        }
        return Optional.of(response.headers().firstValueAsLong("Content-Length").orElse(-1L));
    }

    /** One PUT with the declared length; a source that does not match its declaration aborts the request. */
    private int upload(URI uri, ReplayableSource source, long length, boolean createOnly, ObjectKey key) {
        boolean[] mismatch = {false};
        HttpRequest.BodyPublisher body;
        if (length == 0) {
            try (InputStream in = source.open()) {
                if (in.read() != -1) {
                    throw new StorageException(
                            FailureKind.INTEGRITY_FAILURE, key + ": source is not empty as declared");
                }
            } catch (IOException e) {
                throw new StorageException(
                        FailureKind.RETRYABLE_TRANSPORT, "cannot read the source of " + key, null, e);
            }
            body = HttpRequest.BodyPublishers.noBody();
        } else {
            body = HttpRequest.BodyPublishers.fromPublisher(
                    HttpRequest.BodyPublishers.ofInputStream(() -> {
                        try {
                            return new CountingInputStream(source.open(), length, mismatch);
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }),
                    length);
        }
        HttpRequest.Builder b = request(uri).PUT(body).header("Content-Type", "application/octet-stream");
        if (createOnly) {
            b.header("If-None-Match", "*");
        }
        HttpResponse<Void> response;
        try {
            response = client.send(b.build(), HttpResponse.BodyHandlers.discarding());
        } catch (IOException | RuntimeException e) {
            if (mismatch[0]) {
                throw new StorageException(
                        FailureKind.INTEGRITY_FAILURE,
                        key + ": source does not have the declared " + length + " bytes");
            }
            if (e instanceof SSLException || e.getCause() instanceof SSLException) {
                throw new StorageException(FailureKind.INVALID_CONFIGURATION, "TLS: " + e.getMessage(), null, e);
            }
            throw new StorageException(
                    FailureKind.RETRYABLE_TRANSPORT, "cannot write " + key + ": " + e.getMessage(), null, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "interrupted writing " + key, null, e);
        }
        if (mismatch[0]) {
            throw new StorageException(
                    FailureKind.INTEGRITY_FAILURE, key + ": source does not have the declared " + length + " bytes");
        }
        int status = response.statusCode();
        if (status == 412 || status == 409 || status < 300) {
            return status;
        }
        throw classify(status, response, "write " + key);
    }

    /** Feeds exactly {@code length} bytes; a shorter or longer source flips {@code mismatch} and fails the stream. */
    private static final class CountingInputStream extends InputStream {
        private final InputStream in;
        private final long length;
        private final boolean[] mismatch;
        private long count;

        CountingInputStream(InputStream in, long length, boolean[] mismatch) {
            this.in = in;
            this.length = length;
            this.mismatch = mismatch;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n <= 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (count == length) {
                if (in.read() != -1) {
                    mismatch[0] = true;
                    throw new IOException("source longer than declared");
                }
                return -1;
            }
            int n = in.read(b, off, (int) Math.min(len, length - count));
            if (n < 0) {
                mismatch[0] = true;
                throw new IOException("source shorter than declared");
            }
            count += n;
            return n;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    private static final String PROPFIND_TOKEN_BODY =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?><D:propfind xmlns:D=\"DAV:\"><D:prop><D:getetag/><D:getlastmodified/></D:prop></D:propfind>";

    /** The collection's ETag, or its last-modified date; servers move both when a direct member is added. */
    @Override
    public Optional<String> changeToken(String namespace) {
        URI dir = collection(namespace);
        HttpResponse<InputStream> response = send(
                request(dir)
                        .method("PROPFIND", HttpRequest.BodyPublishers.ofString(PROPFIND_TOKEN_BODY))
                        .header("Depth", "0")
                        .header("Content-Type", "application/xml; charset=utf-8"),
                HttpResponse.BodyHandlers.ofInputStream(),
                "probe " + dir);
        int status = response.statusCode();
        if (status == 404) {
            drain(response);
            return Optional.empty(); // not there yet; whether the server can tell is only known once it exists
        }
        if (status != 207) {
            drain(response);
            throw classify(status, response, "probe " + dir);
        }
        byte[] body;
        try (InputStream in = response.body()) {
            body = in.readNBytes(1024 * 1024);
        } catch (IOException e) {
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot probe " + dir, null, e);
        }
        Document doc = parse(body, dir);
        NodeList responses = doc.getElementsByTagNameNS(DAV, "response");
        if (responses.getLength() == 0) {
            return Optional.empty();
        }
        Element r = (Element) responses.item(0);
        String etag = text(r, "getetag");
        String modified = text(r, "getlastmodified");
        if (etag != null && !etag.isBlank()) {
            return Optional.of("etag:" + etag);
        }
        if (modified != null && !modified.isBlank()) {
            return Optional.of("modified:" + modified);
        }
        return Optional.empty();
    }

    private static Document parse(byte[] body, URI dir) {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            return f.newDocumentBuilder().parse(new java.io.ByteArrayInputStream(body));
        } catch (Exception e) {
            throw new StorageException(
                    FailureKind.INTEGRITY_FAILURE,
                    "unreadable multistatus from " + dir + ": " + e.getMessage(),
                    null,
                    e);
        }
    }

    @Override
    public void delete(ObjectKey key) {
        URI uri = resource(key);
        HttpResponse<Void> response =
                send(request(uri).DELETE(), HttpResponse.BodyHandlers.discarding(), "delete " + key);
        int status = response.statusCode();
        if (status >= 400 && status != 404 && status != 410) {
            throw classify(status, response, "delete " + key);
        }
    }

    @Override
    public void close() {
        client.close();
    }
}
