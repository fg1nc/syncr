package io.fginc.syncr.storage.online;

import static io.fginc.syncr.storage.spi.FailureKind.*;

import io.fginc.syncr.storage.spi.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** HTTP stores with immutable objects. Only provider code chooses the destination of authenticated requests. */
abstract class OnlineFileStore implements StorageProvider {
    static final int MAX_OBJECT = 64 * 1024 * 1024;
    static final int MAX_METADATA = 4 * 1024 * 1024;
    private final HttpClient client =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    static String required(Credentials credentials, String field) {
        return credentials
                .get(field)
                .filter(v -> !v.isBlank())
                .orElseThrow(() -> new StorageException(AUTH_REQUIRED, "missing " + field));
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("*", "%2A")
                .replace("%7E", "~");
    }

    static StorageException invalid() {
        return new StorageException(INVALID_CONFIGURATION, "invalid storage location or region");
    }

    static StorageException corrupt() {
        return new StorageException(INTEGRITY_FAILURE, "invalid provider response or conflicting object bytes");
    }

    static StorageException transport() {
        return new StorageException(RETRYABLE_TRANSPORT, "storage transfer interrupted");
    }

    record Reply(int status, byte[] body, Optional<String> location) {
        byte[] checked() {
            if (status >= 200 && status < 300) return body;
            FailureKind kind = switch (status) {
                case 401 -> AUTH_REQUIRED;
                case 403 -> FORBIDDEN;
                case 404 -> NOT_FOUND;
                case 429 -> RATE_LIMITED;
                case 507 -> QUOTA_EXCEEDED;
                case 408, 409, 425 -> RETRYABLE_TRANSPORT;
                default -> status >= 500 ? RETRYABLE_TRANSPORT : INVALID_CONFIGURATION;
            };
            throw new StorageException(kind, "storage HTTP " + status);
        }
    }

    Reply send(HttpRequest.Builder request, long limit) {
        try {
            var response = client.send(
                    request.timeout(Duration.ofSeconds(120)).build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var in = response.body()) {
                int status = response.statusCode();
                return new Reply(
                        status,
                        read(in, status >= 200 && status < 300 ? limit : MAX_METADATA),
                        response.headers().firstValue("Location"));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw transport();
        } catch (IOException e) {
            throw transport();
        }
    }

    private static byte[] read(InputStream in, long limit) throws IOException {
        int max = (int) Math.min(MAX_OBJECT, limit);
        if (limit < 0) throw corrupt();
        byte[] bytes = in.readNBytes(max + 1);
        if (bytes.length > max) throw corrupt();
        return bytes;
    }

    abstract byte[] download(ObjectKey key, long limit);

    abstract boolean create(ObjectKey key, byte[] bytes);

    @Override
    public final long get(ObjectKey key, OutputStream destination, long limit) {
        byte[] bytes = download(key, limit);
        try {
            destination.write(bytes);
            return bytes.length;
        } catch (IOException e) {
            throw transport();
        }
    }

    @Override
    public final PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
        if (length > MAX_OBJECT) throw new StorageException(UNSUPPORTED, "online objects are limited to 64 MiB");
        byte[] data;
        try (var in = source.open()) {
            data = read(in, length);
            if (data.length != length) throw corrupt();
        } catch (IOException e) {
            throw transport();
        }
        try {
            if (!create(key, data) && !Arrays.equals(data, download(key, length))) throw corrupt();
            return PutOutcome.CONFIRMED;
        } catch (StorageException e) {
            if (e.kind() == RETRYABLE_TRANSPORT || e.kind() == NOT_FOUND) return PutOutcome.UNKNOWN;
            throw e;
        }
    }

    static ListPage page(String prefix, List<String> paths, String next) {
        var names = new LinkedHashSet<String>();
        var children = new LinkedHashSet<String>();
        for (String path : paths) {
            if (!path.startsWith(prefix)) continue;
            String tail = path.substring(prefix.length());
            int slash = tail.indexOf('/');
            String segment = slash < 0 ? tail : tail.substring(0, slash);
            try {
                new ObjectKey("entry", segment);
                (slash < 0 ? names : children).add(segment);
            } catch (IllegalArgumentException ignored) {
                // Ignore unrelated files and directory markers.
            }
        }
        return new ListPage(List.copyOf(names), List.copyOf(children), Optional.ofNullable(next));
    }

    @Override
    public Capabilities capabilities() {
        return Capabilities.minimum();
    }

    @Override
    public void close() {
        client.close();
    }
}
