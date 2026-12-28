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
 * The per-user registry of managed roots the daemon hosts (ADR-020). Lives
 * under the user's configuration directory: {@code SYNCR_CONFIG},
 * {@code $XDG_CONFIG_HOME/syncr}, {@code %APPDATA%\syncr} on Windows,
 * {@code ~/.config/syncr} otherwise, or the {@code syncr.config} system
 * property. It records paths only: where the root is and, optionally, which
 * files hold its passphrase and provider credentials; never the secrets
 * themselves.
 */
public final class Roots {

    public static final String FILE_NAME = "roots.properties";

    public record Entry(Path root, Optional<Path> passphraseFile, Optional<Path> credentialsFile) {}

    private final Path file;
    private final List<Entry> entries = new ArrayList<>();

    // Replay only this caller's mutations on the latest registry under the file lock.
    private final List<java.util.function.Consumer<Roots>> pending = new ArrayList<>();

    private Roots(Path file) {
        this.file = file;
    }

    public static Path configDirectory() {
        return configDirectory(System::getenv);
    }

    /**
     * Where this process keeps its registry, control socket and secrets, in the order the
     * documented overrides take: the {@code syncr.config} property, then {@code SYNCR_CONFIG},
     * then {@code $XDG_CONFIG_HOME/syncr}, then {@code %APPDATA%\syncr} on Windows, then
     * {@code ~/.config/syncr}.
     *
     * <p>{@code SYNCR_CONFIG} is read here rather than only by the release launcher, which turns
     * it into the property above: a from-source install runs Gradle's start script, which has no
     * such shim, and an installer or unit file that exports the variable expects one meaning from
     * it. Read in one place, {@code syncr daemon start} and the {@code syncr} that later stops it
     * cannot disagree about which daemon they mean.
     */
    static Path configDirectory(java.util.function.UnaryOperator<String> environment) {
        String override = System.getProperty("syncr.config");
        if (override != null && !override.isBlank()) {
            return Path.of(override);
        }
        String configured = environment.apply("SYNCR_CONFIG");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        String xdg = environment.apply("XDG_CONFIG_HOME");
        if (xdg != null && !xdg.isBlank()) {
            return Path.of(xdg, "syncr");
        }
        String appData = environment.apply("APPDATA");
        if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")
                && appData != null
                && !appData.isBlank()) {
            return Path.of(appData, "syncr");
        }
        return Path.of(System.getProperty("user.home"), ".config", "syncr");
    }

    /** Creates the directory, readable by the owner only where the filesystem supports it. */
    public static Path ensureConfigDirectory(Path dir) throws IOException {
        LocalFormat.checkExisting(dir.resolve(FILE_NAME));
        return PrivateFiles.directory(dir);
    }

    public static Roots load(Path configDir) throws IOException {
        Roots roots = new Roots(configDir.resolve(FILE_NAME));
        if (!Files.isRegularFile(roots.file)) {
            return roots;
        }
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(roots.file)) {
            p.load(in);
        }
        LocalFormat.check(p, roots.file);
        for (int i = 0; p.containsKey("root." + i + ".path"); i++) {
            roots.entries.add(new Entry(
                    Path.of(p.getProperty("root." + i + ".path")),
                    Optional.ofNullable(p.getProperty("root." + i + ".passphraseFile"))
                            .map(Path::of),
                    Optional.ofNullable(p.getProperty("root." + i + ".credentialsFile"))
                            .map(Path::of)));
        }
        return roots;
    }

    public synchronized List<Entry> entries() {
        return List.copyOf(entries);
    }

    /**
     * What decides whether two paths name the same root.
     *
     * <p>{@code normalize()} resolves {@code .} and {@code ..} but not a
     * symbolic link, so a folder reached through one had two names and the
     * daemon treated them as different roots: a command naming the folder the
     * way the filesystem does was told the folder was "not hosted by this
     * daemon" while it was being synced perfectly well. On macOS that is not
     * an edge case — {@code /tmp} and {@code /var} are links, and so is any
     * the person made themselves.
     *
     * <p>A path that does not exist keeps its normalized form: a root can be
     * registered before its folder is, and an entry for a folder that has
     * since been deleted still has to be findable in order to be removed.
     */
    public static Path canonical(Path root) {
        Path normalized = root.toAbsolutePath().normalize();
        try {
            return normalized.toRealPath();
        } catch (java.io.IOException notThere) {
            return normalized;
        }
    }

    public synchronized Optional<Entry> find(Path root) {
        Path key = canonical(root);
        // Both sides: a registry written before this was canonical holds the
        // path as it was typed, and those entries have to keep being found.
        return entries.stream().filter(e -> canonical(e.root()).equals(key)).findFirst();
    }

    /** Adds or replaces the entry for {@code entry.root()}. */
    public synchronized void put(Entry entry) {
        // Stored as it was given, not canonical: the registry is what the
        // daemon reports back, and a folder someone registered as /tmp/notes
        // should not start calling itself /private/tmp/notes. Identity is
        // decided by comparison, which resolves links on both sides.
        Entry normalized = new Entry(
                entry.root().toAbsolutePath().normalize(),
                entry.passphraseFile().map(f -> f.toAbsolutePath().normalize()),
                entry.credentialsFile().map(f -> f.toAbsolutePath().normalize()));
        replace(normalized);
        pending.add(current -> current.replace(normalized));
    }

    private void replace(Entry normalized) {
        entries.removeIf(e -> canonical(e.root()).equals(canonical(normalized.root())));
        entries.add(normalized);
    }

    public synchronized boolean remove(Path root) {
        Path key = canonical(root);
        boolean removed = entries.removeIf(e -> canonical(e.root()).equals(key));
        if (removed)
            pending.add(
                    current -> current.entries.removeIf(e -> canonical(e.root()).equals(key)));
        return removed;
    }

    public synchronized void save() throws IOException {
        ensureConfigDirectory(file.getParent());
        PrivateFiles.update(file, () -> {
            Roots current = load(file.getParent());
            pending.forEach(change -> change.accept(current));
            current.publish();
            entries.clear();
            entries.addAll(current.entries);
            pending.clear();
        });
    }

    private void publish() throws IOException {
        Properties p = new Properties();
        p.setProperty(LocalFormat.KEY, Integer.toString(LocalFormat.LATEST));
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            String prefix = "root." + i + ".";
            p.setProperty(prefix + "path", e.root().toString());
            e.passphraseFile().ifPresent(f -> p.setProperty(prefix + "passphraseFile", f.toString()));
            e.credentialsFile().ifPresent(f -> p.setProperty(prefix + "credentialsFile", f.toString()));
        }
        PrivateFiles.publish(file, out -> p.store(out, "syncr roots hosted by the daemon; paths only, no secrets"));
    }

    public Path file() {
        return file;
    }
}
