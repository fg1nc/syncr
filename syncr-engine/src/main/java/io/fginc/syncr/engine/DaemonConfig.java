package io.fginc.syncr.engine;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;

/**
 * What the daemon starts with when the command line says nothing: the settings a person
 * would otherwise retype at every {@code syncr daemon start}. Lives beside the registry in
 * the configuration directory ({@link Roots#configDirectory()}), holds no secret — the
 * password is named by the file that carries it, never written here — and never decides
 * anything on its own: an option given on the command line wins over the same setting here,
 * and a setting absent from both keeps its built-in default.
 *
 * <p>Values are stored as given. What an origin may look like is the web server's rule, and
 * it is enforced there, on the command line's values and this file's alike.
 */
public final class DaemonConfig {

    public static final String FILE_NAME = "daemon.properties";

    static final String UI_ENABLED = "ui.enabled";
    static final String UI_PORT = "ui.port";
    static final String UI_ORIGIN = "ui.origin";
    static final String UI_PASSWORD_FILE = "ui.passwordFile";

    private final Path file;
    private Properties loaded = new Properties();
    private boolean ui = true;
    private int uiPort;
    private final List<String> uiOrigins = new ArrayList<>();
    private Path uiPasswordFile;

    private DaemonConfig(Path file) {
        this.file = file;
    }

    /** The settings in {@code configDir}, or the built-in defaults when there is no file. */
    public static DaemonConfig load(Path configDir) throws IOException {
        DaemonConfig config = new DaemonConfig(configDir.resolve(FILE_NAME));
        if (!Files.isRegularFile(config.file)) {
            return config;
        }
        Properties p = config.loaded;
        try (InputStream in = Files.newInputStream(config.file)) {
            p.load(in);
        }
        LocalFormat.check(p, config.file);
        config.ui = flag(p, UI_ENABLED, true, config.file);
        config.uiPort = port(p.getProperty(UI_PORT), config.file);
        for (int i = 0; p.containsKey(UI_ORIGIN + "." + i); i++) {
            String origin = p.getProperty(UI_ORIGIN + "." + i).trim();
            if (!origin.isEmpty()) {
                config.uiOrigins.add(origin);
            }
        }
        String passwordFile = p.getProperty(UI_PASSWORD_FILE);
        config.uiPasswordFile = passwordFile == null || passwordFile.isBlank() ? null : Path.of(passwordFile.trim());
        return config;
    }

    private static boolean flag(Properties p, String key, boolean fallback, Path file) {
        String value = p.getProperty(key);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String text = value.trim();
        if (text.equalsIgnoreCase("true") || text.equalsIgnoreCase("false")) {
            return Boolean.parseBoolean(text);
        }
        throw new EngineException(key + "=" + value + " at " + file + " is not true or false");
    }

    private static int port(String value, Path file) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        int port;
        try {
            port = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new EngineException(UI_PORT + "=" + value + " at " + file + " is not a port number", e);
        }
        if (port < 0 || port > 65_535) {
            throw new EngineException(UI_PORT + "=" + value + " at " + file + " is not a port number");
        }
        return port;
    }

    /** Whether the daemon serves the web interface at all. */
    public boolean ui() {
        return ui;
    }

    /** The port for the web interface on 127.0.0.1; 0 picks a free one. */
    public int uiPort() {
        return uiPort;
    }

    /** The origins of the local proxies that publish the interface; empty when none does. */
    public List<String> uiOrigins() {
        return List.copyOf(uiOrigins);
    }

    /** The file holding the published entrance's password. */
    public Optional<Path> uiPasswordFile() {
        return Optional.ofNullable(uiPasswordFile);
    }

    public DaemonConfig ui(boolean enabled) {
        this.ui = enabled;
        return this;
    }

    public DaemonConfig uiPort(int port) {
        if (port < 0 || port > 65_535) {
            throw new IllegalArgumentException("not a port number: " + port);
        }
        this.uiPort = port;
        return this;
    }

    public DaemonConfig uiOrigins(List<String> origins) {
        uiOrigins.clear();
        origins.stream().map(String::trim).filter(o -> !o.isEmpty()).distinct().forEach(uiOrigins::add);
        return this;
    }

    public DaemonConfig uiPasswordFile(Path file) {
        this.uiPasswordFile = file == null ? null : file.toAbsolutePath().normalize();
        return this;
    }

    /** Writes the file, owner-only, creating the configuration directory if it is missing. */
    public void save() throws IOException {
        LocalFormat.checkExisting(file);
        Roots.ensureConfigDirectory(file.getParent());
        Properties p = new Properties();
        p.setProperty(LocalFormat.KEY, Integer.toString(LocalFormat.LATEST));
        p.setProperty(UI_ENABLED, Boolean.toString(ui));
        p.setProperty(UI_PORT, Integer.toString(uiPort));
        for (int i = 0; i < uiOrigins.size(); i++) {
            p.setProperty(UI_ORIGIN + "." + i, uiOrigins.get(i));
        }
        if (uiPasswordFile != null) {
            p.setProperty(UI_PASSWORD_FILE, uiPasswordFile.toString());
        }
        PrivateFiles.update(file, () -> {
            if (!loaded.equals(load(file.getParent()).loaded)) {
                throw new IOException("daemon settings changed since load; reload " + file);
            }
            PrivateFiles.publish(
                    file,
                    out -> p.store(
                            out,
                            "syncr daemon settings; the command line overrides these; no secrets, only the file holding one"));
            loaded = p;
        });
    }

    public Path file() {
        return file;
    }

    public boolean exists() {
        return Files.isRegularFile(file);
    }
}
