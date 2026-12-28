package io.fginc.syncr.storage.online;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.fginc.syncr.storage.spi.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.security.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.stream.*;

class S3Store extends OnlineFileStore {
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private final String region, host, bucket, prefix, access, secret, session;

    S3Store(String root, Credentials creds) {
        String[] parts = root.split("/", 2);
        bucket = parts[0];
        region = creds.get("region").orElse("us-east-1");
        if (!bucket.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]") || !region.matches("[a-z0-9-]+")) throw invalid();
        host = "s3." + region + ".amazonaws.com";
        prefix = parts.length == 1 || parts[1].isEmpty() ? "" : parts[1].replaceFirst("/$", "") + "/";
        for (String segment : prefix.split("/")) if (segment.equals(".") || segment.equals("..")) throw invalid();
        access = required(creds, "accessKeyId");
        secret = required(creds, "secretAccessKey");
        session = creds.get("sessionToken").orElse(null);
    }

    private static String hash(byte[] bytes) throws GeneralSecurityException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static byte[] sign(byte[] key, String text) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(text.getBytes(UTF_8));
    }

    // AWS Signature Version 4, regional path-style endpoint. Sign the exact encoded path and sorted query sent.
    HttpRequest.Builder request(String path, String query, byte[] data, Instant now) {
        String time = TIMESTAMP.format(now);
        String date = time.substring(0, 8);
        String scope = date + "/" + region + "/s3/aws4_request";
        String uri = "/" + bucket
                + (path.isEmpty() ? "" : "/" + encode(prefix + path).replace("%2F", "/"));
        var builder =
                HttpRequest.newBuilder(URI.create("https://" + host + uri + (query.isEmpty() ? "" : "?" + query)));
        try {
            String digest = hash(data == null ? new byte[0] : data);
            var headers = new TreeMap<String, String>();
            headers.put("host", host);
            headers.put("x-amz-date", time);
            headers.put("x-amz-content-sha256", digest);
            if (session != null) headers.put("x-amz-security-token", session);
            if (data != null) {
                builder.PUT(HttpRequest.BodyPublishers.ofByteArray(data));
                headers.put("if-none-match", "*");
            }
            String signed = String.join(";", headers.keySet());
            StringBuilder canonical = new StringBuilder(data == null ? "GET" : "PUT");
            canonical.append("\n").append(uri).append("\n").append(query).append("\n");
            headers.forEach((key, value) -> {
                canonical.append(key).append(':').append(value).append('\n');
                if (!key.equals("host")) builder.header(key, value);
            });
            canonical.append('\n').append(signed).append('\n').append(digest);
            String message = "AWS4-HMAC-SHA256\n" + time + "\n" + scope + "\n"
                    + hash(canonical.toString().getBytes(UTF_8));
            byte[] key = sign(("AWS4" + secret).getBytes(UTF_8), date);
            for (String part : List.of(region, "s3", "aws4_request")) key = sign(key, part);
            String signature = HexFormat.of().formatHex(sign(key, message));
            return builder.header(
                    "Authorization",
                    "AWS4-HMAC-SHA256 Credential=" + access + "/" + scope + ", SignedHeaders=" + signed + ", Signature="
                            + signature);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    byte[] download(ObjectKey key, long limit) {
        return send(request(key.toString(), "", null, Instant.now()), limit).checked();
    }

    @Override
    boolean create(ObjectKey key, byte[] bytes) {
        var reply = send(request(key.toString(), "", bytes, Instant.now()), MAX_METADATA);
        if (reply.status() == 412) return false;
        reply.checked();
        return true;
    }

    @Override
    public ListPage list(String namespace, Optional<String> token) {
        String base = prefix + namespace + "/";
        String query = token.map(v -> "continuation-token=" + encode(v) + "&").orElse("")
                + "delimiter=%2F&list-type=2&prefix=" + encode(base);
        byte[] xml = send(request("", query, null, Instant.now()), MAX_METADATA).checked();
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        var paths = new ArrayList<String>();
        String next = null;
        boolean truncated = false;
        try {
            var reader = factory.createXMLStreamReader(new ByteArrayInputStream(xml));
            if (reader.nextTag() != XMLStreamConstants.START_ELEMENT
                    || !reader.getLocalName().equals("ListBucketResult")) throw corrupt();
            while (reader.hasNext()) {
                if (reader.next() != XMLStreamConstants.START_ELEMENT) continue;
                switch (reader.getLocalName()) {
                    case "Key", "Prefix" -> paths.add(reader.getElementText());
                    case "NextContinuationToken" -> next = reader.getElementText();
                    case "IsTruncated" -> truncated = Boolean.parseBoolean(reader.getElementText());
                    default -> {}
                }
            }
            reader.close();
        } catch (XMLStreamException e) {
            throw corrupt();
        }
        if (truncated && next == null) throw corrupt();
        return page(base, paths, next);
    }
}
