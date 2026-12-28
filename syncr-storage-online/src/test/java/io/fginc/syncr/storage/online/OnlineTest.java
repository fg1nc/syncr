package io.fginc.syncr.storage.online;

import static java.nio.charset.StandardCharsets.*;

import com.sun.net.httpserver.*;
import io.fginc.syncr.storage.spi.*;
import io.fginc.syncr.testkit.ProviderConformance;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.util.*;
import org.junit.jupiter.api.AfterEach;

/** Re-route actual HTTP requests to a loopback fixture. Production endpoints are not configurable. */
abstract class OnlineTest extends ProviderConformance {
    final Map<String, byte[]> data = new TreeMap<>();
    private HttpServer server;

    @Override
    protected StorageProvider open() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    exchange.getResponseHeaders().set("Connection", "close");
                    handle(exchange);
                }
            });
            server.start();
            return openPeer();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    abstract void handle(HttpExchange exchange) throws IOException;

    HttpRequest.Builder local(HttpRequest.Builder builder) {
        URI uri = builder.build().uri();
        return builder.uri(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + uri.getRawPath()
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery())));
    }

    void reply(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    void get(HttpExchange exchange, String key) throws IOException {
        reply(exchange, data.containsKey(key) ? 200 : 404, data.getOrDefault(key, new byte[0]));
    }

    Map<String, String> params(HttpExchange exchange) {
        var result = new HashMap<String, String>();
        for (String pair : exchange.getRequestURI().getRawQuery().split("&")) {
            String[] parts = pair.split("=", 2);
            result.put(parts[0], URLDecoder.decode(parts[1], UTF_8));
        }
        return result;
    }
}

class S3Test extends OnlineTest {
    @org.junit.jupiter.api.Test
    void conditionalPutMatchesIndependentSigV4Vector() {
        var request = ((S3Store) provider())
                .request("objects/a b+*~", "", "test".getBytes(UTF_8), java.time.Instant.parse("2025-01-01T00:00:00Z"))
                .build();
        org.junit.jupiter.api.Assertions.assertEquals(
                "AWS4-HMAC-SHA256 Credential=example/20250101/us-east-1/s3/aws4_request, SignedHeaders=host;if-none-match;x-amz-content-sha256;x-amz-date, Signature=9864b574014a9cae5ddad4cc0fcc5dad0b5a99d97fa94355334f40a767d92384",
                request.headers().firstValue("Authorization").orElseThrow());
    }

    @Override
    protected StorageProvider openPeer() {
        return new S3Store(
                "test-bucket/repo", Credentials.of(Map.of("accessKeyId", "example", "secretAccessKey", "test"))) {
            @Override
            Reply send(HttpRequest.Builder request, long limit) {
                return super.send(local(request), limit);
            }
        };
    }

    @Override
    void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (!exchange.getRequestHeaders().getFirst("Authorization").startsWith("AWS4-HMAC-SHA256 Credential=example/"))
            throw new IOException();
        if (path.equals("/test-bucket")) {
            var params = params(exchange);
            int start = Integer.parseInt(params.getOrDefault("continuation-token", "0"));
            var keys = data.keySet().stream()
                    .filter(k -> k.startsWith(params.get("prefix")))
                    .toList();
            var xml = new StringBuilder("<ListBucketResult>");
            for (String key : keys.stream().skip(start).limit(10).toList())
                xml.append("<Contents><Key>").append(key).append("</Key></Contents>");
            if (keys.size() > start + 10)
                xml.append("<IsTruncated>true</IsTruncated><NextContinuationToken>")
                        .append(start + 10)
                        .append("</NextContinuationToken>");
            reply(exchange, 200, xml.append("</ListBucketResult>").toString().getBytes(UTF_8));
            return;
        }
        String key = path.substring("/test-bucket/".length());
        if (exchange.getRequestMethod().equals("PUT")) {
            if (!"*".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) throw new IOException();
            reply(
                    exchange,
                    data.putIfAbsent(key, exchange.getRequestBody().readAllBytes()) == null ? 200 : 412,
                    new byte[0]);
        } else get(exchange, key);
    }
}

class DriveTest extends OnlineTest {
    @org.junit.jupiter.api.Test
    void largeDriveUploadUsesSession() {
        var key = new ObjectKey("objects", "large");
        byte[] bytes = new byte[6_000_000];
        new Random(11).nextBytes(bytes);
        org.junit.jupiter.api.Assertions.assertEquals(
                PutOutcome.CONFIRMED, provider().put(key, bytes));
        org.junit.jupiter.api.Assertions.assertArrayEquals(bytes, provider().getBytes(key, bytes.length));
    }

    @Override
    protected RacingWriters racingWriters() {
        return RacingWriters.DETECTED;
    }

    @Override
    protected StorageProvider openPeer() {
        return new GoogleDriveStore(
                "folder/repo",
                Credentials.of(Map.of("clientId", "client", "clientSecret", "secret", "refreshToken", "test"))) {
            @Override
            Reply send(HttpRequest.Builder request, long limit) {
                return super.send(local(request), limit);
            }
        };
    }

    @Override
    void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        byte[] body = exchange.getRequestBody().readAllBytes();
        if (path.equals("/token")) {
            reply(exchange, 200, "{\"access_token\":\"token\",\"expires_in\":3600}".getBytes(UTF_8));
            return;
        }
        if (!"Bearer token".equals(exchange.getRequestHeaders().getFirst("Authorization"))) throw new IOException();
        if (path.startsWith("/upload/")) {
            if (exchange.getRequestMethod().equals("PUT")) {
                data.put(params(exchange).get("upload_id"), body);
                reply(exchange, 200, "{}".getBytes(UTF_8));
                return;
            }
            String text = new String(body, ISO_8859_1);
            String key = text.split("\"name\":\"", 2)[1].split("\"", 2)[0];
            if (params(exchange).get("uploadType").equals("resumable")) {
                exchange.getResponseHeaders()
                        .set(
                                "Location",
                                "https://www.googleapis.com/upload/drive/v3/files?upload_id="
                                        + OnlineFileStore.encode(key));
                reply(exchange, 200, new byte[0]);
                return;
            }
            int start = text.indexOf("\r\n\r\n", text.indexOf("application/octet-stream")) + 4;
            data.put(key, Arrays.copyOfRange(body, start, text.lastIndexOf("\r\n--")));
            reply(exchange, 200, "{}".getBytes(UTF_8));
        } else if (path.endsWith("/files")) {
            var params = params(exchange);
            String q = params.get("q");
            String name = q.split("'")[3];
            var keys = data.keySet().stream()
                    .filter(k -> q.contains("contains") ? k.startsWith(name) : k.equals(name))
                    .toList();
            int start = Integer.parseInt(params.getOrDefault("pageToken", "0"));
            var files = new StringJoiner(",");
            for (String key : keys.stream().skip(start).limit(10).toList()) {
                String id = Base64.getUrlEncoder().withoutPadding().encodeToString(key.getBytes(UTF_8));
                files.add("{\"id\":\"" + id + "\",\"name\":\"" + key + "\"}");
            }
            String next = keys.size() > start + 10 ? ",\"nextPageToken\":\"" + (start + 10) + "\"" : "";
            reply(exchange, 200, ("{\"files\":[" + files + "]" + next + "}").getBytes(UTF_8));
        } else
            get(exchange, new String(Base64.getUrlDecoder().decode(path.substring(path.lastIndexOf('/') + 1)), UTF_8));
    }
}
