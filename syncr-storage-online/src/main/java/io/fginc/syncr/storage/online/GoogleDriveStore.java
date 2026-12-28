package io.fginc.syncr.storage.online;

import static io.fginc.syncr.storage.spi.FailureKind.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.core.*;
import io.fginc.syncr.storage.spi.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.time.Instant;
import java.util.*;

/** Flat Drive directory. A slash in a Drive file name is literal, so no concurrent folder creation is needed. */
class GoogleDriveStore extends OnlineFileStore {
    private static final String API = "https://www.googleapis.com/drive/v3/files";
    private static final JsonFactory JSON = new JsonFactory();
    private final String folder, prefix, form;
    private String bearer;
    private Instant expires = Instant.MIN;

    GoogleDriveStore(String root, Credentials creds) {
        String[] parts = root.split("/", 2);
        folder = parts[0];
        if (!folder.matches("[a-zA-Z0-9_-]+")) throw invalid();
        prefix = parts.length == 1 || parts[1].isEmpty() ? "" : parts[1] + "/";
        form = "grant_type=refresh_token&client_id=" + encode(required(creds, "clientId")) + "&client_secret="
                + encode(required(creds, "clientSecret")) + "&refresh_token=" + encode(required(creds, "refreshToken"));
    }

    private synchronized String token() {
        if (Instant.now().isBefore(expires)) return bearer;
        Reply reply = send(
                HttpRequest.newBuilder(URI.create("https://oauth2.googleapis.com/token"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form)),
                MAX_METADATA);
        if (reply.status() == 400 || reply.status() == 401)
            throw new StorageException(AUTH_REQUIRED, "Google OAuth refresh rejected");
        try (var parser = JSON.createParser(reply.checked())) {
            Map<String, String> values = fields(parser);
            String token = values.get("access_token");
            if (token == null || token.isBlank()) throw corrupt();
            int ttl = Integer.parseInt(values.getOrDefault("expires_in", "60"));
            expires = Instant.now().plusSeconds(Math.max(0, Math.min(ttl, 3600) - 60));
            bearer = token;
            return token;
        } catch (IOException | NumberFormatException e) {
            throw corrupt();
        }
    }

    private byte[] execute(HttpRequest.Builder builder, long limit) {
        return authenticated(builder, limit).checked();
    }

    private Reply authenticated(HttpRequest.Builder builder, long limit) {
        Reply reply = send(builder.setHeader("Authorization", "Bearer " + token()), limit);
        if (reply.status() == 401) {
            expires = Instant.MIN;
            reply = send(builder.setHeader("Authorization", "Bearer " + token()), limit);
        }
        if (reply.status() == 403) {
            String error = new String(reply.body(), UTF_8);
            if (error.contains("storageQuotaExceeded"))
                throw new StorageException(QUOTA_EXCEEDED, "Drive storage full");
            if (error.contains("rateLimitExceeded") || error.contains("userRateLimitExceeded"))
                throw new StorageException(RATE_LIMITED, "Drive rate limit");
        }
        return reply;
    }

    private static Map<String, String> fields(JsonParser parser) throws IOException {
        if (parser.currentToken() == null) parser.nextToken();
        if (parser.currentToken() != JsonToken.START_OBJECT) throw corrupt();
        var values = new HashMap<String, String>();
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            String field = parser.currentName();
            if (parser.nextToken().isScalarValue()) values.put(field, parser.getValueAsString());
            else parser.skipChildren();
        }
        return values;
    }

    private record Results(Map<String, String> files, String next) {}

    private Results search(String name, boolean exact, Optional<String> cursor) {
        String escaped = name.replace("\\", "\\\\").replace("'", "\\'");
        String q = "'" + folder + "' in parents and trashed = false and name " + (exact ? "=" : "contains") + " '"
                + escaped + "'";
        String url = API + "?fields=nextPageToken%2Cfiles%28id%2Cname%29&pageSize=1000&q=" + encode(q)
                + cursor.map(t -> "&pageToken=" + encode(t)).orElse("");
        byte[] body = execute(HttpRequest.newBuilder(URI.create(url)), MAX_METADATA);
        var files = new LinkedHashMap<String, String>();
        String next = null;
        try (var parser = JSON.createParser(body)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw corrupt();
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = parser.currentName();
                parser.nextToken();
                switch (field) {
                    case "nextPageToken" -> next = parser.getValueAsString();
                    case "files" -> {
                        if (parser.currentToken() != JsonToken.START_ARRAY) throw corrupt();
                        while (parser.nextToken() != JsonToken.END_ARRAY) {
                            var file = fields(parser);
                            String id = file.get("id"), path = file.get("name");
                            if (id == null || !id.matches("[A-Za-z0-9_-]+") || path == null) throw corrupt();
                            if (!exact || name.equals(path)) files.put(id, path);
                        }
                    }
                    default -> parser.skipChildren();
                }
            }
        } catch (IOException e) {
            throw corrupt();
        }
        return new Results(files, next);
    }

    @Override
    public ListPage list(String namespace, Optional<String> token) {
        String base = prefix + namespace + "/";
        Results result = search(base, false, token);
        return page(base, List.copyOf(result.files.values()), result.next);
    }

    private Optional<String> find(ObjectKey key) {
        // Drive permits duplicate names. Select the same file across devices even if pages arrive in a different order.
        String selected = null;
        Optional<String> cursor = Optional.empty();
        do {
            Results result = search(prefix + key, true, cursor);
            for (String id : result.files.keySet()) if (selected == null || id.compareTo(selected) < 0) selected = id;
            cursor = Optional.ofNullable(result.next);
        } while (cursor.isPresent());
        return Optional.ofNullable(selected);
    }

    @Override
    byte[] download(ObjectKey key, long limit) {
        String id = find(key).orElseThrow(() -> new StorageException(NOT_FOUND, "Drive object not found"));
        return execute(HttpRequest.newBuilder(URI.create(API + "/" + id + "?alt=media")), limit);
    }

    @Override
    boolean create(ObjectKey key, byte[] bytes) {
        if (find(key).isPresent()) return false;
        String boundary = "syncr-" + UUID.randomUUID();
        var metadata = new ByteArrayOutputStream();
        try (var json = JSON.createGenerator(metadata)) {
            json.writeStartObject();
            json.writeStringField("name", prefix + key);
            json.writeArrayFieldStart("parents");
            json.writeString(folder);
            json.writeEndArray();
            json.writeEndObject();
        } catch (IOException e) {
            throw corrupt();
        }
        if (bytes.length > 5_000_000) {
            var init = authenticated(
                    HttpRequest.newBuilder(
                                    URI.create("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable"))
                            .header("Content-Type", "application/json; charset=UTF-8")
                            .header("X-Upload-Content-Type", "application/octet-stream")
                            .header("X-Upload-Content-Length", Integer.toString(bytes.length))
                            .POST(HttpRequest.BodyPublishers.ofByteArray(metadata.toByteArray())),
                    MAX_METADATA);
            init.checked();
            URI session = URI.create(init.location().orElseThrow(OnlineFileStore::corrupt));
            if (!"https".equals(session.getScheme())
                    || !"www.googleapis.com".equals(session.getRawAuthority())
                    || !"/upload/drive/v3/files".equals(session.getRawPath())) throw corrupt();
            var put = authenticated(
                    HttpRequest.newBuilder(session)
                            .header("Content-Type", "application/octet-stream")
                            .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)),
                    MAX_METADATA);
            if (put.status() == 308) throw transport();
            put.checked();
            return true;
        }
        String start = "--" + boundary + "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n"
                + metadata.toString(UTF_8) + "\r\n--" + boundary + "\r\nContent-Type: application/octet-stream\r\n\r\n";
        var body = HttpRequest.BodyPublishers.ofByteArrays(
                List.of(start.getBytes(UTF_8), bytes, ("\r\n--" + boundary + "--\r\n").getBytes(UTF_8)));
        execute(
                HttpRequest.newBuilder(
                                URI.create("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart"))
                        .header("Content-Type", "multipart/related; boundary=" + boundary)
                        .POST(body),
                MAX_METADATA);
        return true;
    }
}
