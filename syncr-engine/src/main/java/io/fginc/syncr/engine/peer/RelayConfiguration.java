package io.fginc.syncr.engine.peer;

import io.fginc.syncr.engine.PrivateFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Properties;

/**
 * Owner-only relay client configuration: which relay a repository may use, and which operator
 * keys are pinned for it (RELAY.md section 2.1).
 *
 * <p>The configuration file holds no secret, but it is protected because it selects a trust
 * anchor. The admission credential is kept in a separate owner-only file under
 * {@code <configDir>/peer/relay/}; it is never copied into {@code peers.properties}, repository
 * metadata, status output or a diagnostic.
 */
public final class RelayConfiguration {
    public static final String FILE_NAME = "relay.properties";
    public static final int FORMAT = 1;
    private static final String CREDENTIAL_NAME = "[A-Za-z0-9][A-Za-z0-9._-]{0,63}";

    /** One repository's outbound relay route. Outbound only: no address is ever accepted here. */
    public record Entry(
            String repoId,
            String host,
            int port,
            String relayId,
            PublicKey issuerKey,
            String credential,
            boolean enabled) {
        public Entry {
            RelayCredential.hex(repoId, 16);
            RelayCredential.hex(relayId, 32);
            host = host == null ? "" : host.trim();
            if (host.isBlank() || host.length() > 253 || host.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("invalid relay host");
            }
            if (port < 1 || port > 65_535) throw new IllegalArgumentException("invalid relay port");
            if (issuerKey == null || !issuerKey.getAlgorithm().matches("Ed25519|EdDSA")) {
                throw new IllegalArgumentException("relay issuer key must be Ed25519");
            }
            // A plain file name keeps a rewritten configuration from selecting an arbitrary path.
            if (credential == null || !credential.matches(CREDENTIAL_NAME)) {
                throw new IllegalArgumentException("invalid relay credential file name");
            }
        }

        public String address() {
            return (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + port;
        }
    }

    private final List<Entry> entries;

    public RelayConfiguration(List<Entry> entries) {
        this.entries = List.copyOf(entries);
        if (this.entries.size() > 1024) throw new IllegalArgumentException("too many relay entries");
        java.util.Set<String> repositories = new java.util.HashSet<>();
        for (Entry entry : this.entries) {
            if (!repositories.add(entry.repoId())) {
                throw new IllegalArgumentException("one relay route per repository is supported");
            }
        }
    }

    public static RelayConfiguration empty() {
        return new RelayConfiguration(List.of());
    }

    public List<Entry> entries() {
        return entries;
    }

    public Optional<Entry> find(String repoId) {
        return entries.stream().filter(entry -> entry.repoId().equals(repoId)).findFirst();
    }

    public RelayConfiguration with(Entry value) {
        List<Entry> next = new ArrayList<>(entries.stream()
                .filter(entry -> !entry.repoId().equals(value.repoId()))
                .toList());
        next.add(value);
        return new RelayConfiguration(next);
    }

    public RelayConfiguration without(String repoId) {
        return new RelayConfiguration(
                entries.stream().filter(entry -> !entry.repoId().equals(repoId)).toList());
    }

    public static Path directory(Path configDir) {
        return configDir.resolve("peer").resolve("relay");
    }

    public static Path file(Path configDir) {
        return directory(configDir).resolve(FILE_NAME);
    }

    public static Path credentialFile(Path configDir, Entry entry) {
        return directory(configDir).resolve(entry.credential());
    }

    public static boolean exists(Path configDir) {
        return Files.isRegularFile(file(configDir), LinkOption.NOFOLLOW_LINKS);
    }

    /** Loads the credential this entry selects, still without contacting any relay. */
    public static RelayCredential credential(Path configDir, Entry entry) throws IOException {
        return RelayCredential.load(credentialFile(configDir, entry));
    }

    public static RelayConfiguration load(Path configDir) throws IOException {
        Path file = file(configDir);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return empty();
        if (Files.isSymbolicLink(file) || Files.size(file) > 1_048_576) {
            throw new IOException("invalid relay configuration");
        }
        PrivateFiles.restrict(file, false);
        Properties p = new Properties();
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            p.load(in);
        }
        if (!Integer.toString(FORMAT).equals(p.getProperty("version"))) {
            throw new IOException("unsupported relay configuration format");
        }
        try {
            int count = Integer.parseInt(p.getProperty("count", "0"));
            if (count < 0 || count > 1024) throw new IllegalArgumentException("invalid relay count");
            List<Entry> entries = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String prefix = "relay." + i + ".";
                entries.add(new Entry(
                        required(p, prefix + "repo"),
                        required(p, prefix + "host"),
                        Integer.parseInt(required(p, prefix + "port")),
                        required(p, prefix + "relayId"),
                        issuerKey(required(p, prefix + "issuerKey")),
                        required(p, prefix + "credential"),
                        Boolean.parseBoolean(p.getProperty(prefix + "enabled", "true"))));
            }
            return new RelayConfiguration(entries);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IOException("invalid relay configuration; preserve and recover", e);
        }
    }

    public void save(Path configDir) throws IOException {
        PrivateFiles.directory(directory(configDir));
        Properties p = new Properties();
        p.setProperty("version", Integer.toString(FORMAT));
        p.setProperty("count", Integer.toString(entries.size()));
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            String prefix = "relay." + i + ".";
            p.setProperty(prefix + "repo", entry.repoId());
            p.setProperty(prefix + "host", entry.host());
            p.setProperty(prefix + "port", Integer.toString(entry.port()));
            p.setProperty(prefix + "relayId", entry.relayId());
            p.setProperty(
                    prefix + "issuerKey",
                    Base64.getEncoder().encodeToString(entry.issuerKey().getEncoded()));
            p.setProperty(prefix + "credential", entry.credential());
            p.setProperty(prefix + "enabled", Boolean.toString(entry.enabled()));
        }
        var text = new java.io.StringWriter();
        p.store(text, "syncr relay client configuration; pinned operator keys, no credential bytes");
        PrivateFiles.write(file(configDir), text.toString());
    }

    private static PublicKey issuerKey(String base64) {
        try {
            return KeyFactory.getInstance("Ed25519")
                    .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(base64)));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid relay issuer key");
        }
    }

    private static String required(Properties p, String key) {
        String value = p.getProperty(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("missing " + key);
        return value;
    }
}
