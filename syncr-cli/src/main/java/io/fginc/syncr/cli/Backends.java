package io.fginc.syncr.cli;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.engine.Roots;
import io.fginc.syncr.engine.SecretPlacement;
import io.fginc.syncr.engine.StorePlacement;
import io.fginc.syncr.storage.spi.Credentials;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

/**
 * Turns a {@code --backend} and {@code --location} pair into a provider id
 * and configuration, and reads provider credentials from a file so that no
 * secret is ever on the command line or in the persisted configuration.
 */
final class Backends {

    /** Everything a workspace needs to open its provider. */
    record Target(String providerId, Map<String, String> config, Credentials credentials) {}

    private Backends() {}

    /**
     * Refuses a setup that would put a secret in a synchronized folder: a file named here, the key
     * the target signs in with, the configuration directory, or one another folder already uses;
     * and one that would mix a synchronized folder with a repository on this machine. {@code
     * repository} is the one being joined, if any. Call it before the command writes anything.
     */
    static void requirePlacement(
            Path folder, Target target, Optional<Identifier> repository, Path passphraseFile, Path credentialsFile)
            throws IOException {
        var secrets = SecretPlacement.named(passphraseFile, credentialsFile);
        secrets.addAll(SecretPlacement.privateKeys(target.providerId(), target.config()));
        SecretPlacement.requireOutside(Roots.configDirectory(), folder, secrets);
        StorePlacement.requireApart(Roots.configDirectory(), folder, target.providerId(), target.config(), repository);
    }

    /** Picocli uses the same installed names for parsing, completion and usage text. */
    public static final class Names implements picocli.CommandLine.ITypeConverter<String>, Iterable<String> {
        private static final java.util.List<String> VALUES = names(StorageRegistry.INSTANCE);

        static java.util.List<String> names(io.fginc.syncr.storage.spi.Providers registry) {
            var names = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            for (String id : registry.ids()) {
                if (!names.add(id)) throw new IllegalStateException("Ambiguous backend name: " + id);
            }
            if (names.contains("ftp") && !names.add("ftps"))
                throw new IllegalStateException("ftps is reserved for FTP over TLS");
            return java.util.List.copyOf(names);
        }

        @Override
        public java.util.Iterator<String> iterator() {
            return VALUES.iterator();
        }

        @Override
        public String convert(String value) {
            return VALUES.stream()
                    .filter(value::equalsIgnoreCase)
                    .findFirst()
                    .orElseThrow(() -> new picocli.CommandLine.TypeConversionException(
                            "Expected one of " + String.join(", ", VALUES)));
        }
    }

    static String providerId(String backend) {
        return backend.equals("ftps") ? "ftp" : backend;
    }

    /** An invite can provide a location. Only this machine can authorize sending a cleartext password. */
    static Target requireTransportConsent(Target target, boolean allowInsecureFtp) {
        if (!target.providerId().equals("ftp")
                || !"ftp".equalsIgnoreCase(target.config().get("protocol"))) return target;
        if (!allowInsecureFtp)
            throw new IllegalArgumentException(
                    "plain FTP sends the password in clear. Use FTPS or explicitly set --allow-insecure-ftp");
        var config = new HashMap<>(target.config());
        config.put("allowInsecure", "true");
        return new Target(target.providerId(), Map.copyOf(config), target.credentials());
    }

    static String locationHelp(String backend) {
        return switch (backend) {
            case "filesystem" -> "a directory";
            case "sftp" -> "sftp://user@host[:port]/absolute/path";
            case "webdav" -> "https://user@host/dav/path (password in --credentials-file)";
            case "ftps" -> "ftps://user@host[:port]/absolute/path (password in --credentials-file)";
            case "ftp" -> "ftp://user@host[:port]/absolute/path (plain ftp sends the password in clear; prefer ftps)";
            case "s3" -> "s3://bucket[/prefix]";
            case "gdrive" -> "Google Drive folder ID";
            case "dropbox" ->
                "/a/folder, inside the Dropbox folder syncr may use (--credentials-file from 'syncr dropbox login')";
            default -> "use --prompt for provider settings";
        };
    }

    /**
     * A target for a repository an invite located. The invite supplies where the repository is; this
     * device supplies how it authenticates, because a key path or a provider credential belongs to
     * the machine that holds it and never travels in an invite.
     */
    static Target fromInvite(io.fginc.syncr.engine.Invite invite, Path identity, Path knownHosts, Path credentialsFile)
            throws IOException {
        Credentials credentials = credentials(credentialsFile);
        Map<String, String> config = new java.util.LinkedHashMap<>(
                onThisDevice(invite.providerId(), invite.location(), identity, knownHosts));
        if (invite.providerId().equals("dropbox")) {
            credentials.get("appKey").ifPresent(value -> config.put("appKey", value));
            credentials.get("endpoint").ifPresent(value -> config.put("endpoint", value));
            credentials.get("trustStore").ifPresent(value -> config.put("trustStore", value));
        }
        return new Target(invite.providerId(), Map.copyOf(config), credentials);
    }

    /**
     * A location written on another device, with the files this device authenticates and trusts
     * with. A null file keeps the path the location came with.
     */
    static Map<String, String> onThisDevice(
            String providerId, Map<String, String> location, Path identity, Path knownHosts) {
        Map<String, String> config = new java.util.LinkedHashMap<>(location);
        boolean sftp = providerId.equals("sftp");
        if (identity != null && sftp) {
            config.put("identity", identity.toAbsolutePath().normalize().toString());
        }
        if (knownHosts != null && (sftp || providerId.equals("webdav") || providerId.equals("ftp"))) {
            config.put(
                    sftp ? "knownHosts" : "trustStore",
                    knownHosts.toAbsolutePath().normalize().toString());
        }
        return config;
    }

    /**
     * The provider configuration as one line for the daemon's control channel: URL-encoded pairs,
     * because a location can hold anything a URL can, including the tab that protocol separates
     * its fields with. It carries no secret — provider credentials travel as a file path.
     */
    static String encoded(Map<String, String> config) {
        StringBuilder line = new StringBuilder();
        for (Map.Entry<String, String> entry : config.entrySet()) {
            if (!line.isEmpty()) line.append('&');
            line.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return line.toString();
    }

    /** Throws {@link IllegalArgumentException} with a message fit for the user. */
    static Target target(String backend, String location, Path identity, Path knownHosts, Path credentialsFile)
            throws IOException {
        Credentials credentials = credentials(credentialsFile);
        return switch (backend) {
            case "filesystem" ->
                new Target(
                        "filesystem",
                        Map.of("root", Path.of(location).toAbsolutePath().toString()),
                        credentials);
            case "sftp" -> new Target("sftp", sftp(location, identity, knownHosts), credentials);
            case "webdav" -> new Target("webdav", webdav(location, knownHosts), credentials);
            case "ftps" -> new Target("ftp", ftp(location, knownHosts, true), credentials);
            case "ftp" -> new Target("ftp", ftp(location, knownHosts, false), credentials);
            case "s3" -> {
                if (!location.startsWith("s3://")) throw new IllegalArgumentException("expected s3://bucket[/prefix]");
                yield new Target("s3", Map.of("root", location.substring(5)), credentials);
            }
            case "gdrive" -> new Target("gdrive", Map.of("root", location), credentials);
            case "dropbox" -> new Target("dropbox", dropbox(location, credentials), credentials);
            default -> throw new IllegalArgumentException("use --prompt for " + backend + " settings");
        };
    }

    private static Map<String, String> sftp(String location, Path identity, Path knownHosts) {
        URI uri;
        try {
            uri = new URI(location);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("invalid SFTP location; use sftp://user@host[:port]/absolute/path");
        }
        if (!"sftp".equals(uri.getScheme())
                || uri.getHost() == null
                || uri.getUserInfo() == null
                || uri.getUserInfo().isBlank()
                || uri.getPath() == null
                || uri.getPath().isBlank()) {
            throw new IllegalArgumentException("an sftp location looks like sftp://user@host[:port]/absolute/path");
        }
        if (uri.getUserInfo().contains(":")) {
            throw new IllegalArgumentException(
                    "do not put the password in the location; use --credentials-file (password=...)");
        }
        Map<String, String> config = new HashMap<>();
        config.put("host", uri.getHost());
        config.put("port", Integer.toString(uri.getPort() == -1 ? 22 : uri.getPort()));
        config.put("user", uri.getUserInfo());
        config.put("root", uri.getPath());
        if (identity != null) {
            config.put("identity", identity.toAbsolutePath().normalize().toString());
        }
        if (knownHosts != null) {
            config.put("knownHosts", knownHosts.toAbsolutePath().normalize().toString());
        }
        return Map.copyOf(config);
    }

    /**
     * A folder path in Dropbox. The app key rides in the credentials file next
     * to the refresh token ({@code syncr dropbox login} writes both); the
     * {@code endpoint} and {@code trustStore} keys there point the provider
     * at a stand-in server for tests.
     */
    private static Map<String, String> dropbox(String location, Credentials credentials) {
        if (!location.startsWith("/")) {
            throw new IllegalArgumentException(
                    "a Dropbox location is a folder path starting with /, such as /repositories");
        }
        Map<String, String> config = new HashMap<>();
        config.put("root", location);
        credentials.get("appKey").ifPresent(k -> config.put("appKey", k));
        credentials.get("endpoint").ifPresent(e -> config.put("endpoint", e));
        credentials.get("trustStore").ifPresent(t -> config.put("trustStore", t));
        return Map.copyOf(config);
    }

    /** {@code ftps://user@host[:port]/path} or {@code ftp://...}; {@code --known-hosts} doubles as the trust store. */
    private static Map<String, String> ftp(String location, Path trustStore, boolean tls) {
        URI uri;
        try {
            uri = new URI(location);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(
                    "invalid FTP location; use ftp://user@host[:port]/absolute/path or ftps://user@host[:port]/absolute/path");
        }
        String expected = tls ? "ftps" : "ftp";
        if (!expected.equals(uri.getScheme())
                || uri.getHost() == null
                || uri.getUserInfo() == null
                || uri.getPath() == null
                || uri.getPath().isBlank()) {
            throw new IllegalArgumentException(
                    "an " + expected + " location looks like " + expected + "://user@host[:port]/absolute/path");
        }
        if (uri.getUserInfo().contains(":")) {
            throw new IllegalArgumentException(
                    "do not put the password in the location; use --credentials-file (password=...)");
        }
        Map<String, String> config = new HashMap<>();
        config.put("host", uri.getHost());
        config.put("port", Integer.toString(uri.getPort() == -1 ? 21 : uri.getPort()));
        config.put("user", uri.getUserInfo());
        config.put("root", uri.getPath());
        config.put("protocol", expected);
        if (trustStore != null) {
            config.put("trustStore", trustStore.toAbsolutePath().normalize().toString());
        }
        return Map.copyOf(config);
    }

    /** {@code https://user@host/path}; {@code --known-hosts} doubles as the trust store file for a private CA. */
    private static Map<String, String> webdav(String location, Path trustStore) {
        URI uri;
        try {
            uri = new URI(location);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("invalid WebDAV URL; use https://user@host/dav/path");
        }
        if (uri.getScheme() == null || uri.getHost() == null) {
            throw new IllegalArgumentException("a webdav location looks like https://user@host/dav/path");
        }
        if (uri.getUserInfo() != null && uri.getUserInfo().contains(":")) {
            throw new IllegalArgumentException(
                    "do not put the password in the location; use --credentials-file (password=...)");
        }
        Map<String, String> config = new HashMap<>();
        String bare = uri.getScheme() + "://" + uri.getHost() + (uri.getPort() == -1 ? "" : ":" + uri.getPort())
                + (uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath());
        config.put("url", bare);
        if (uri.getUserInfo() != null) {
            config.put("user", uri.getUserInfo());
        }
        if (trustStore != null) {
            config.put("trustStore", trustStore.toAbsolutePath().normalize().toString());
        }
        if (uri.getScheme().equals("http")
                && (uri.getHost().equals("127.0.0.1") || uri.getHost().equals("localhost"))) {
            config.put("allowHttp", "true");
        }
        return Map.copyOf(config);
    }

    /** A properties file: {@code password=...}, {@code keyPassphrase=...}; absent means no credentials. */
    static Credentials credentials(Path file) throws IOException {
        if (file == null) {
            return Credentials.none();
        }
        SecretPlacement.requireReadable(Roots.configDirectory(), SecretPlacement.named(null, file));
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            p.load(in);
        }
        Map<String, String> secrets = new HashMap<>();
        for (String name : p.stringPropertyNames()) {
            secrets.put(name, p.getProperty(name));
        }
        return Credentials.of(secrets);
    }
}
