package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.state.h2.StateStore;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * {@code <root>/.syncr/config.properties}: which repository this root
 * belongs to and how to reach it. No secret lives here; the passphrase or
 * recovery secret unlocks the bootstrap object on every command.
 *
 * <p>{@code retained} is the second destination. A root either publishes to a backend, or keeps
 * its history locally for peers, or does both; the last is the hybrid root of SYN-050, where the
 * two destinations carry the same commits and acknowledge them independently.
 */
public record Config(
        Identifier repoId, WireSize size, String providerId, Map<String, String> providerConfig, boolean retained) {

    public static final String STATE_DIRECTORY = ".syncr";
    static final String FILE_NAME = "config.properties";
    private static final String RETAINED_PROVIDER = "peer-retained";

    /** Every root that predates hybrid publication: retained exactly when the provider is the retained store. */
    public Config(Identifier repoId, WireSize size, String providerId, Map<String, String> providerConfig) {
        this(repoId, size, providerId, providerConfig, RETAINED_PROVIDER.equals(providerId));
    }

    public Config {
        providerConfig = Map.copyOf(providerConfig);
        if (RETAINED_PROVIDER.equals(providerId) && !retained) {
            throw new EngineException("a retained root cannot be configured without its retained history");
        }
    }

    /** True when a backend carries this history and the local retained store carries it as well. */
    public boolean hybrid() {
        return retained && !RETAINED_PROVIDER.equals(providerId);
    }

    /** True when a backend carries this history at all, as opposed to peers alone. */
    public boolean hasBackend() {
        return !RETAINED_PROVIDER.equals(providerId);
    }

    public static Path stateDirectory(Path root) {
        return root.resolve(STATE_DIRECTORY);
    }

    static Path file(Path root) {
        return stateDirectory(root).resolve(FILE_NAME);
    }

    public static boolean exists(Path root) {
        return Files.isRegularFile(file(root));
    }

    public static Config load(Path root) {
        Config config = loadReadOnly(root);
        if (Files.exists(stateDirectory(root), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            try {
                PrivateFiles.directory(stateDirectory(root));
            } catch (IOException e) {
                throw new EngineException("cannot protect local state at " + stateDirectory(root), e);
            }
        }
        return config;
    }

    /** Loads and checks local formats without changing files or permissions. */
    public static Config loadReadOnly(Path root) {
        if (Files.isSymbolicLink(stateDirectory(root))) {
            throw new EngineException("refusing symbolic link for private directory: " + stateDirectory(root));
        }
        Config config =
                loadFile(file(root), root + " is not a syncr root (no " + STATE_DIRECTORY + "/" + FILE_NAME + ")");
        StateStore.checkCompatibility(stateDirectory(root));
        return config;
    }

    /** Reads only the configuration, so that a kit or an invite can be written while a daemon owns the folder's state. */
    public static Config loadConfigurationOnly(Path root) {
        if (Files.isSymbolicLink(stateDirectory(root))) {
            throw new EngineException("refusing symbolic link for private directory: " + stateDirectory(root));
        }
        return loadFile(file(root), "cannot read the configuration of " + root);
    }

    /** Reads a configuration from any properties file, such as a recovery kit. */
    public static Config loadFile(Path file, String problem) {
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            p.load(in);
        } catch (IOException e) {
            throw new EngineException(problem, e);
        }
        return fromProperties(p, file);
    }

    public static Config readKit(byte[] bytes) throws IOException {
        Properties p = new Properties();
        p.load(new java.io.ByteArrayInputStream(bytes));
        return fromProperties(p, Path.of("recovery-kit"));
    }

    private static Config fromProperties(Properties p, Path file) {
        LocalFormat.check(p, file, LocalFormat.RETAINED_BACKEND);
        Map<String, String> provider = new LinkedHashMap<>();
        for (String key : p.stringPropertyNames()) {
            if (key.startsWith("provider.")) {
                provider.put(key.substring("provider.".length()), p.getProperty(key));
            }
        }
        String providerId = p.getProperty("providerId");
        return new Config(
                Identifier.parse(p.getProperty("repoId")),
                new WireSize(Integer.parseInt(p.getProperty("B"))),
                providerId,
                provider,
                Boolean.parseBoolean(
                        p.getProperty("retained", Boolean.toString(RETAINED_PROVIDER.equals(providerId)))));
    }

    public void save(Path root) {
        saveReplacing(root, null);
    }

    void saveReplacing(Path root, Config expected) {
        try {
            LocalFormat.checkExisting(file(root), LocalFormat.RETAINED_BACKEND);
            StateStore.checkCompatibility(stateDirectory(root));
            PrivateFiles.directory(stateDirectory(root));
            PrivateFiles.update(file(root), () -> {
                if (expected != null && !expected.equals(loadFile(file(root), "cannot reload " + file(root)))) {
                    throw new EngineException("root configuration changed since load; reload " + file(root));
                }
                saveFile(file(root));
            });
        } catch (IOException e) {
            throw new EngineException("cannot save " + file(root), e);
        }
    }

    /** Writes the configuration to any file, such as a recovery kit; it holds no secret. */
    public void saveFile(Path file) {
        try {
            LocalFormat.checkExisting(file, LocalFormat.RETAINED_BACKEND);
        } catch (IOException e) {
            throw new EngineException("cannot inspect " + file + "; refusing to write", e);
        }
        try {
            PrivateFiles.publish(file, this::writeKit);
        } catch (IOException e) {
            throw new EngineException("cannot write " + file, e);
        }
    }

    public void writeKit(OutputStream out) throws IOException {
        Properties p = new Properties();
        // Only a hybrid root raises the fence, so an ordinary root stays readable by every release.
        p.setProperty(LocalFormat.KEY, Integer.toString(hybrid() ? LocalFormat.RETAINED_BACKEND : LocalFormat.LATEST));
        p.setProperty("repoId", repoId.encoded());
        p.setProperty("B", Integer.toString(size.b()));
        p.setProperty("providerId", providerId);
        if (retained) p.setProperty("retained", "true");
        providerConfig.forEach((k, v) -> p.setProperty("provider." + k, v));
        p.store(out, "syncr root configuration; no secrets live here");
    }
}
