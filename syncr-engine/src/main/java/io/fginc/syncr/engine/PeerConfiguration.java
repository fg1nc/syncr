package io.fginc.syncr.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** Owner-only, non-secret configuration for the opt-in direct peer endpoint. */
public final class PeerConfiguration {
    public static final String FILE_NAME = "peers.properties";
    public static final int FORMAT = 1;

    public record Listener(String host, int port) {
        public Listener {
            host = requireHost(host);
            requirePort(port, true);
        }

        public boolean enabled() {
            return port != 0;
        }

        public String address() {
            return (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + port;
        }
    }

    /** A local root and its explicitly approved remote identity. */
    public record Entry(
            Path root, String deviceId, String repoId, String peerActor, String host, int port, boolean enabled) {
        public Entry {
            root = root.toAbsolutePath().normalize();
            requireHex(deviceId, 32, "peer device");
            requireHex(repoId, 16, "repository");
            requireHex(peerActor, 16, "peer actor");
            host = host == null ? "" : host.trim();
            if (host.length() > 253 || host.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("peer host is invalid");
            }
            requirePort(port, true);
            if (port != 0 && host.isBlank()) throw new IllegalArgumentException("peer address needs a host");
        }

        public boolean hasAddress() {
            return port != 0;
        }

        public String address() {
            if (!hasAddress()) return "not configured";
            return (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + port;
        }
    }

    /**
     * How this daemon answers "who is here". Discovery is opt-in like the peer endpoint itself:
     * with it off the daemon does not answer a probe at all, and with it on and nothing offered it
     * says only what a port scan would already reveal.
     */
    public record Discovering(
            boolean enabled,
            int port,
            String group,
            String group6,
            String label,
            boolean tailscale,
            List<String> hosts) {
        public Discovering {
            requirePort(port, false);
            if (group == null || group.isBlank() || group6 == null || group6.isBlank()) {
                throw new IllegalArgumentException("a discovery group is required");
            }
            label = label == null ? "" : label.trim();
            if (label.length() > 64 || label.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("a device label is at most 64 ordinary characters");
            }
            hosts = List.copyOf(hosts);
            if (hosts.size() > 64) throw new IllegalArgumentException("too many discovery hosts");
        }

        public static Discovering defaults() {
            return new Discovering(false, 4243, "239.255.42.43", "ff02::42:43", "", true, List.of());
        }
    }

    private final Listener listener;
    private final List<Entry> entries;
    private final Discovering discovery;

    public PeerConfiguration(Listener listener, List<Entry> entries) {
        this(listener, entries, Discovering.defaults());
    }

    public PeerConfiguration(Listener listener, List<Entry> entries, Discovering discovery) {
        this.discovery = discovery;
        this.listener = listener;
        this.entries = List.copyOf(entries);
        if (this.entries.size() > 1024) throw new IllegalArgumentException("too many peer entries");
        java.util.Set<String> roots = new java.util.HashSet<>();
        java.util.Set<String> repositories = new java.util.HashSet<>();
        for (Entry entry : this.entries) {
            if (!roots.add(entry.root().toString())) throw new IllegalArgumentException("duplicate peer root");
            if (!repositories.add(entry.repoId())) {
                throw new IllegalArgumentException("one peer root per repository is supported");
            }
        }
    }

    public static PeerConfiguration empty() {
        return new PeerConfiguration(new Listener("127.0.0.1", 0), List.of());
    }

    public Listener listener() {
        return listener;
    }

    public List<Entry> entries() {
        return entries;
    }

    public Discovering discovery() {
        return discovery;
    }

    public PeerConfiguration withDiscovery(Discovering value) {
        return new PeerConfiguration(listener, entries, value);
    }

    public Entry find(Path root) {
        Path key = root.toAbsolutePath().normalize();
        return entries.stream()
                .filter(entry -> entry.root().equals(key))
                .findFirst()
                .orElse(null);
    }

    public PeerConfiguration withListener(Listener value) {
        return new PeerConfiguration(value, entries, discovery);
    }

    public PeerConfiguration withEntry(Entry value) {
        List<Entry> next = new ArrayList<>(entries);
        next.removeIf(entry -> entry.root().equals(value.root()));
        next.add(value);
        return new PeerConfiguration(listener, next, discovery);
    }

    public PeerConfiguration withoutRoot(Path root) {
        Path key = root.toAbsolutePath().normalize();
        return new PeerConfiguration(
                listener,
                entries.stream().filter(entry -> !entry.root().equals(key)).toList(),
                discovery);
    }

    public static Path file(Path configDir) {
        return configDir.resolve(FILE_NAME);
    }

    public static Path identityFile(Path configDir) {
        return configDir.resolve("peer").resolve("identity");
    }

    public static Path trustDirectory(Path configDir) {
        return configDir.resolve("peer").resolve("trust");
    }

    public static boolean exists(Path configDir) {
        return Files.isRegularFile(file(configDir), LinkOption.NOFOLLOW_LINKS);
    }

    public static PeerConfiguration load(Path configDir) throws IOException {
        Path file = file(configDir);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return empty();
        if (Files.isSymbolicLink(file) || Files.size(file) > 1_048_576) {
            throw new IOException("invalid peer configuration");
        }
        PrivateFiles.restrict(file, false);
        Properties p = new Properties();
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            p.load(in);
        }
        if (!Integer.toString(FORMAT).equals(p.getProperty("version"))) {
            throw new IOException("unsupported peer configuration format");
        }
        try {
            String host = p.getProperty("listen.host", "127.0.0.1");
            int port = Integer.parseInt(p.getProperty("listen.port", "0"));
            int count = Integer.parseInt(p.getProperty("count", "0"));
            if (count < 0 || count > 1024) throw new IllegalArgumentException();
            List<Entry> entries = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String prefix = "peer." + i + ".";
                entries.add(new Entry(
                        Path.of(required(p, prefix + "root")),
                        required(p, prefix + "device"),
                        required(p, prefix + "repo"),
                        required(p, prefix + "peerActor"),
                        p.getProperty(prefix + "host", ""),
                        Integer.parseInt(p.getProperty(prefix + "port", "0")),
                        Boolean.parseBoolean(p.getProperty(prefix + "enabled", "true"))));
            }
            Discovering defaults = Discovering.defaults();
            String hosts = p.getProperty("discover.hosts", "").trim();
            Discovering discovery = new Discovering(
                    Boolean.parseBoolean(p.getProperty("discover.mode", "false")),
                    Integer.parseInt(p.getProperty("discover.port", Integer.toString(defaults.port()))),
                    p.getProperty("discover.group", defaults.group()),
                    p.getProperty("discover.group6", defaults.group6()),
                    p.getProperty("discover.label", ""),
                    Boolean.parseBoolean(p.getProperty("discover.tailscale", "true")),
                    hosts.isEmpty() ? List.of() : List.of(hosts.split(",")));
            return new PeerConfiguration(new Listener(host, port), entries, discovery);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IOException("invalid peer configuration; preserve and recover", e);
        }
    }

    public void save(Path configDir) throws IOException {
        PrivateFiles.directory(configDir);
        Properties p = new Properties();
        p.setProperty("version", Integer.toString(FORMAT));
        p.setProperty("listen.host", listener.host());
        p.setProperty("listen.port", Integer.toString(listener.port()));
        p.setProperty("count", Integer.toString(entries.size()));
        p.setProperty("discover.mode", Boolean.toString(discovery.enabled()));
        p.setProperty("discover.port", Integer.toString(discovery.port()));
        p.setProperty("discover.group", discovery.group());
        p.setProperty("discover.group6", discovery.group6());
        p.setProperty("discover.label", discovery.label());
        p.setProperty("discover.tailscale", Boolean.toString(discovery.tailscale()));
        p.setProperty("discover.hosts", String.join(",", discovery.hosts()));
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            String prefix = "peer." + i + ".";
            p.setProperty(prefix + "root", entry.root().toString());
            p.setProperty(prefix + "device", entry.deviceId());
            p.setProperty(prefix + "repo", entry.repoId());
            p.setProperty(prefix + "peerActor", entry.peerActor());
            p.setProperty(prefix + "host", entry.host());
            p.setProperty(prefix + "port", Integer.toString(entry.port()));
            p.setProperty(prefix + "enabled", Boolean.toString(entry.enabled()));
        }
        var text = new java.io.StringWriter();
        p.store(text, "syncr direct peer configuration; no credentials or keys");
        PrivateFiles.write(file(configDir), text.toString());
    }

    private static String required(Properties p, String key) {
        String value = p.getProperty(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("missing " + key);
        return value;
    }

    private static String requireHost(String host) {
        if (host == null
                || host.isBlank()
                || host.length() > 253
                || host.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("invalid peer listen host");
        }
        return host;
    }

    private static void requireHex(String value, int bytes, String label) {
        if (value == null || !value.matches("[0-9a-f]{" + (bytes * 2) + "}")) {
            throw new IllegalArgumentException("invalid " + label);
        }
    }

    private static void requirePort(int port, boolean allowZero) {
        if (port < (allowZero ? 0 : 1) || port > 65_535) throw new IllegalArgumentException("invalid peer port");
    }
}
