package io.fginc.syncr.storage.dropbox;

import com.dropbox.core.DbxHost;
import com.dropbox.core.DbxRequestConfig;
import com.dropbox.core.http.StandardHttpRequestor;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** How to reach Dropbox: through the system proxy, or a stand-in {@code host:port} with its own trust store. */
record DropboxService(DbxRequestConfig config, DbxHost host) {

    static DropboxService connect(
            Optional<String> endpoint,
            Optional<Path> trustStore,
            Optional<String> trustStorePassword,
            Duration connectTimeout,
            Duration readTimeout) {
        StandardHttpRequestor.Config.Builder http = StandardHttpRequestor.Config.builder()
                .withConnectTimeout(connectTimeout.toMillis(), TimeUnit.MILLISECONDS)
                .withReadTimeout(readTimeout.toMillis(), TimeUnit.MILLISECONDS);
        proxyFor("https://" + endpoint.orElse("api.dropboxapi.com")).ifPresent(http::withProxy);
        trustStore.ifPresent(path -> http.withSslSocketFactory(sslSocketFactory(path, trustStorePassword)));
        com.dropbox.core.http.HttpRequestor requestor = new StandardHttpRequestor(http.build());
        // The SDK builds "https://<host>/..." and cannot carry a port; a test endpoint "host:port" is rewritten in.
        String hostOnly = endpoint.map(e -> e.contains(":") ? e.substring(0, e.indexOf(':')) : e)
                .orElse(null);
        if (endpoint.isPresent() && endpoint.get().contains(":")) {
            requestor = new Rewriting(requestor, "https://" + hostOnly + "/", "https://" + endpoint.get() + "/");
        }
        DbxRequestConfig config = DbxRequestConfig.newBuilder("syncr")
                .withAutoRetryEnabled(3)
                .withHttpRequestor(requestor)
                .build();
        return new DropboxService(
                config, hostOnly == null ? DbxHost.DEFAULT : new DbxHost(hostOnly, hostOnly, hostOnly, hostOnly));
    }

    /** A private CA (a corporate TLS proxy, or the test server) trusted through a PKCS12/JKS file. */
    private static javax.net.ssl.SSLSocketFactory sslSocketFactory(
            java.nio.file.Path trustStore, Optional<String> password) {
        try (InputStream in = java.nio.file.Files.newInputStream(trustStore)) {
            java.security.KeyStore ks =
                    java.security.KeyStore.getInstance(trustStore.toString().endsWith(".jks") ? "JKS" : "PKCS12");
            ks.load(in, password.map(String::toCharArray).orElse(null));
            javax.net.ssl.TrustManagerFactory tmf = javax.net.ssl.TrustManagerFactory.getInstance(
                    javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            javax.net.ssl.SSLContext context = javax.net.ssl.SSLContext.getInstance("TLS");
            context.init(null, tmf.getTrustManagers(), null);
            return context.getSocketFactory();
        } catch (IOException | java.security.GeneralSecurityException e) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION,
                    "cannot load trust store " + trustStore + ": " + e.getMessage(),
                    null,
                    e);
        }
    }

    private static Optional<Proxy> proxyFor(String endpoint) {
        try {
            for (Proxy p : ProxySelector.getDefault().select(URI.create(endpoint))) {
                if (p.type() == Proxy.Type.HTTP && p.address() instanceof InetSocketAddress) {
                    return Optional.of(p);
                }
            }
        } catch (RuntimeException ignored) {
            // no proxy configuration
        }
        return Optional.empty();
    }

    /** Rewrites a URL prefix before delegating; only used for a test endpoint with a port. */
    private static final class Rewriting extends com.dropbox.core.http.HttpRequestor {
        private final com.dropbox.core.http.HttpRequestor delegate;
        private final String from;
        private final String to;

        Rewriting(com.dropbox.core.http.HttpRequestor delegate, String from, String to) {
            this.delegate = delegate;
            this.from = from;
            this.to = to;
        }

        private String rewrite(String url) {
            return url.startsWith(from) ? to + url.substring(from.length()) : url;
        }

        @Override
        public Response doGet(String url, Iterable<Header> headers) throws IOException {
            return delegate.doGet(rewrite(url), headers);
        }

        @Override
        public Uploader startPost(String url, Iterable<Header> headers) throws IOException {
            return delegate.startPost(rewrite(url), headers);
        }

        @Override
        public Uploader startPostInStreamingMode(String url, Iterable<Header> headers) throws IOException {
            return delegate.startPostInStreamingMode(rewrite(url), headers);
        }

        @Override
        public Uploader startPut(String url, Iterable<Header> headers) throws IOException {
            return delegate.startPut(rewrite(url), headers);
        }
    }
}
