package io.fginc.syncr.storage.webdav;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Nextcloud and Apache httpd mod_dav as started by {@code docker/compose.yaml}.
 * Live tests stay off {@code ./gradlew build} unless {@code SYNCR_LIVE_WEBDAV=1}.
 */
public final class LiveWebDavServers {

    public static final String USER = "syncr";
    public static final String PASSWORD = "syncr-test";
    public static final String ENV = "SYNCR_LIVE_WEBDAV";

    public enum Server {
        NEXTCLOUD("SYNCR_WEBDAV_NEXTCLOUD_URL", "http://127.0.0.1:8080/remote.php/dav/files/syncr"),
        APACHE("SYNCR_WEBDAV_APACHE_URL", "http://127.0.0.1:8081/dav");

        final String env;
        final String fallback;

        Server(String env, String fallback) {
            this.env = env;
            this.fallback = fallback;
        }
    }

    private static final AtomicInteger REPOS = new AtomicInteger();
    private static final String RUN_ID = java.util.UUID.randomUUID().toString();

    private LiveWebDavServers() {}

    public static boolean enabled() {
        return "1".equals(System.getenv(ENV));
    }

    public static String baseUrl(Server server) {
        String configured = System.getenv(server.env);
        return configured == null || configured.isBlank() ? server.fallback : configured;
    }

    /** A CLI {@code --location}: {@code http://syncr@host/path/repo}. */
    public static String location(Server server, String repo) {
        URI uri = URI.create(baseUrl(server));
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        if (!path.endsWith("/")) {
            path = path + "/";
        }
        return uri.getScheme() + "://" + USER + "@" + uri.getRawAuthority() + path + repo;
    }

    public static String uniqueRepo(String prefix) {
        return prefix + "-" + RUN_ID + "-" + REPOS.incrementAndGet();
    }

    public static StorageProvider open(Server server, String repo) {
        return new WebDavStorageProviderFactory()
                .open(
                        Map.of(
                                WebDavStorageProviderFactory.URL,
                                collection(server, repo),
                                WebDavStorageProviderFactory.USER,
                                USER,
                                WebDavStorageProviderFactory.ALLOW_HTTP,
                                "true",
                                WebDavStorageProviderFactory.PAGE_SIZE,
                                "4"),
                        Credentials.of(Map.of(WebDavStorageProviderFactory.PASSWORD, PASSWORD)));
    }

    public static void waitUntilReady(Server server) {
        URI url = URI.create(baseUrl(server).endsWith("/") ? baseUrl(server) : baseUrl(server) + "/");
        Instant deadline = Instant.now().plus(Duration.ofMinutes(4));
        Exception last = null;
        while (Instant.now().isBefore(deadline)) {
            try {
                try (HttpClient client = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(3))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build()) {
                    if (server == Server.NEXTCLOUD) {
                        HttpResponse<String> status = client.send(
                                HttpRequest.newBuilder(origin(url).resolve("/status.php"))
                                        .timeout(Duration.ofSeconds(5))
                                        .GET()
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
                        if (status.statusCode() != 200 || !status.body().contains("\"installed\":true")) {
                            throw new IllegalStateException(
                                    "nextcloud not installed yet: " + status.statusCode() + " " + status.body());
                        }
                    }
                    String auth = "Basic "
                            + Base64.getEncoder()
                                    .encodeToString((USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
                    HttpResponse<Void> options = client.send(
                            HttpRequest.newBuilder(url)
                                    .timeout(Duration.ofSeconds(5))
                                    .header("Authorization", auth)
                                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                                    .build(),
                            HttpResponse.BodyHandlers.discarding());
                    int code = options.statusCode();
                    if (code < 400 || code == 404 || code == 405) {
                        return;
                    }
                    if (code == 401 || code == 403) {
                        throw new IllegalStateException(server + " rejected credentials (" + code + ")");
                    }
                    last = new IllegalStateException(server + " OPTIONS " + code);
                }
            } catch (IOException | InterruptedException | RuntimeException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted waiting for " + server, e);
                }
                last = e;
            }
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted waiting for " + server, e);
            }
        }
        throw new IllegalStateException("timed out waiting for " + server + " at " + url, last);
    }

    private static String collection(Server server, String repo) {
        String base = baseUrl(server);
        return (base.endsWith("/") ? base : base + "/") + repo;
    }

    private static URI origin(URI url) {
        return URI.create(url.getScheme() + "://" + url.getRawAuthority());
    }
}
