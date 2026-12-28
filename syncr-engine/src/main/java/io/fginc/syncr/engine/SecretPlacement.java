package io.fginc.syncr.engine;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Keeps the files that unlock a repository out of the folders syncr synchronizes, because whatever
 * lies in such a folder is published and stays in its history.
 *
 * <p>Call {@link #requireOutside(Path, Path, List)} before a folder is registered and {@link
 * #requireOutside(Path, List)} before a secret is stored or its location recorded, in both cases
 * before anything is written. {@link #requireReadable} is for a command that only reads a secret:
 * it lets through what an earlier version already registered. {@link #warnings} reports those
 * registrations. Messages name locations and remedies, never what a file holds.
 */
public final class SecretPlacement {

    /** What a secret file is for; the label is how messages call it. */
    public enum Kind {
        CONFIGURATION("configuration directory"),
        PASSPHRASE("passphrase file"),
        CREDENTIALS("credentials file"),
        PRIVATE_KEY("private key"),
        RELAY_CREDENTIAL("relay credential"),
        UI_PASSWORD("web interface password file");

        private final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    public record Secret(Kind kind, Path file) {}

    /** A secret syncr already uses, with how to tell syncr that it moved. */
    private record Stored(Secret secret, String relocation) {}

    private SecretPlacement() {}

    /** The secrets among these; a null path means the caller was not given one. */
    public static List<Secret> named(Path passphraseFile, Path credentialsFile) {
        List<Secret> secrets = new ArrayList<>();
        if (passphraseFile != null) secrets.add(new Secret(Kind.PASSPHRASE, passphraseFile));
        if (credentialsFile != null) secrets.add(new Secret(Kind.CREDENTIALS, credentialsFile));
        return secrets;
    }

    /**
     * The private keys a provider configuration makes syncr read: the one it names, or, for an SFTP
     * server without one, the usual {@code ~/.ssh/id_*}.
     */
    public static List<Secret> privateKeys(String providerId, Map<String, String> providerConfig) {
        if (!"sftp".equals(providerId)) return List.of();
        String identity = providerConfig.get("identity");
        if (identity != null && !identity.isBlank()) return List.of(new Secret(Kind.PRIVATE_KEY, Path.of(identity)));
        List<Secret> keys = new ArrayList<>();
        Path directory = Path.of(System.getProperty("user.home"), ".ssh");
        if (!Files.isDirectory(directory)) return keys;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "id_*")) {
            for (Path file : files) {
                if (!file.toString().endsWith(".pub")) keys.add(new Secret(Kind.PRIVATE_KEY, file));
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException unreadable) {
            // Keys that cannot be listed cannot be tried either.
        }
        return keys;
    }

    /**
     * Refuses to register {@code folder} when a secret would end up in a synchronized folder: one of
     * the {@code named} ones or the configuration directory, in this folder or any registered one;
     * or, for a folder that is not registered yet, a secret already in use that this folder contains.
     *
     * @throws EngineException naming the secret, the folder and what to do
     */
    public static void requireOutside(Path configDir, Path folder, List<Secret> named) throws IOException {
        Roots registry = Roots.load(configDir);
        Path root = folder.toAbsolutePath().normalize();
        PathContainment.physical(root);
        List<Path> roots = roots(registry);
        roots.add(root);
        List<Secret> checked = new ArrayList<>(List.of(new Secret(Kind.CONFIGURATION, configDir)));
        checked.addAll(named);
        boolean registered = registry.find(root).isPresent();
        if (!registered) checked.addAll(privateKeysOf(root));
        refuse(checked, roots);
        if (registered) return;
        for (Stored stored : stored(configDir, registry)) {
            if (within(stored.secret(), root)) {
                throw new EngineException(root + " contains the "
                        + stored.secret().kind().label + " " + stored.secret().file()
                        + ", which would be published with the folder. Choose another folder, or first move it"
                        + " elsewhere and " + stored.relocation() + ". Nothing was changed.");
            }
        }
    }

    /** Refuses a secret about to be written, or whose location is about to be recorded, in a synchronized folder. */
    public static void requireOutside(Path configDir, List<Secret> named) throws IOException {
        refuse(named, roots(Roots.load(configDir)));
    }

    /**
     * Refuses to read a secret from a synchronized folder, except a file that is already in use from
     * there: stopping a folder that works would not take the secret back.
     */
    public static void requireReadable(Path configDir, List<Secret> named) throws IOException {
        if (named.isEmpty()) return;
        Roots registry = Roots.load(configDir);
        List<Path> roots = roots(registry);
        for (Secret secret : named) {
            Optional<Path> root = enclosing(secret, roots);
            if (root.isEmpty()) continue;
            boolean inUse = false;
            for (Stored stored : stored(configDir, registry)) {
                inUse |= samePlace(stored.secret().file(), secret.file());
            }
            if (!inUse) throw refusal(secret, root.get());
        }
    }

    /** One line for each secret in use that lies in a synchronized folder, with what to do about it. */
    public static List<String> warnings(Path configDir) throws IOException {
        return warnings(configDir, Optional.empty());
    }

    /** The same for one folder, registered or not. */
    public static List<String> warnings(Path configDir, Path folder) throws IOException {
        return warnings(configDir, Optional.of(folder.toAbsolutePath().normalize()));
    }

    private static List<String> warnings(Path configDir, Optional<Path> only) throws IOException {
        Roots registry = Roots.load(configDir);
        List<Stored> inUse = stored(configDir, registry);
        only.ifPresent(folder -> inUse.addAll(privateKeysInUse(folder)));
        Set<String> lines = new LinkedHashSet<>();
        for (Stored stored : inUse) {
            Secret secret = stored.secret();
            Optional<Path> root = only.isPresent()
                    ? within(secret, only.get()) ? only : Optional.empty()
                    : enclosing(secret, roots(registry));
            root.ifPresent(r -> lines.add(warning(secret, r) + " Move it outside every synchronized folder, "
                    + stored.relocation() + ", then " + replacement(secret) + "."));
        }
        return List.copyOf(lines);
    }

    /** The warning for one secret that is only named on the command line, if it is misplaced. */
    public static Optional<String> warning(Path configDir, Secret secret) throws IOException {
        return enclosing(secret, roots(Roots.load(configDir)))
                .map(root -> warning(secret, root)
                        + " Move it outside every synchronized folder and name its new location, then "
                        + replacement(secret) + ".");
    }

    private static String warning(Secret secret, Path root) {
        return "WARNING: the " + secret.kind().label + " " + secret.file() + " is inside the synchronized folder "
                + root + " and can already be in its history, where removing the file does not remove it.";
    }

    private static String replacement(Secret secret) {
        return switch (secret.kind()) {
            case CONFIGURATION -> "replace the passphrases, credentials and device identity it holds";
            case PASSPHRASE ->
                PassphraseFiles.keychain(secret.file())
                        ? "keep the Keychain item as it is: the file only names it"
                        : "give the repository a new passphrase (syncr repo recreate --new-passphrase-file, or"
                                + " syncr repo retire when a device leaves)";
            case CREDENTIALS -> "replace the credentials with the storage provider";
            case PRIVATE_KEY -> "replace the key and withdraw the old one from the server";
            case RELAY_CREDENTIAL -> "ask the relay operator for a new credential";
            case UI_PASSWORD -> "choose a new password";
        };
    }

    private static void refuse(List<Secret> secrets, List<Path> roots) throws IOException {
        for (Secret secret : secrets) {
            for (Path spelling : spellings(secret.file())) PathContainment.physical(spelling);
            Optional<Path> root = enclosing(secret, roots);
            if (root.isPresent()) throw refusal(secret, root.get());
        }
    }

    private static EngineException refusal(Secret secret, Path root) {
        return new EngineException("the " + secret.kind().label + " " + secret.file()
                + " is inside the synchronized folder " + root + ", which would publish it. "
                + (secret.kind() == Kind.CONFIGURATION
                        ? "Choose a configuration directory outside every synchronized folder with SYNCR_CONFIG."
                        : "Move it outside every synchronized folder and name its new location.")
                + " Nothing was changed.");
    }

    private static List<Path> roots(Roots registry) {
        List<Path> roots = new ArrayList<>();
        registry.entries().forEach(entry -> roots.add(entry.root()));
        return roots;
    }

    /** The synchronized folder a secret lies in: one of these, or one that only its own state tells of. */
    private static Optional<Path> enclosing(Secret secret, List<Path> roots) {
        for (Path root : roots) {
            if (within(secret, root)) return Optional.of(root);
        }
        for (Path spelling : spellings(secret.file())) {
            for (Path p = physicalOrGiven(spelling); p != null; p = p.getParent()) {
                if (Config.exists(p)) return Optional.of(p);
            }
        }
        return Optional.empty();
    }

    /**
     * A location that cannot be resolved, such as a folder on a server that went away, is compared
     * as written, so that it does not stop the setup of every other folder. What a caller names is
     * resolved before it gets here.
     */
    private static boolean within(Secret secret, Path root) {
        for (Path spelling : spellings(secret.file())) {
            try {
                if (PathContainment.relation(spelling, root).within()) return true;
            } catch (IOException unreachable) {
                if (spelling.normalize().startsWith(root.toAbsolutePath().normalize())) return true;
            }
        }
        return false;
    }

    private static boolean samePlace(Path one, Path other) {
        try {
            return PathContainment.relation(one, other) == PathContainment.Relation.EQUAL;
        } catch (IOException unreachable) {
            return false;
        }
    }

    private static Path physicalOrGiven(Path path) {
        try {
            return PathContainment.physical(path);
        } catch (IOException unreachable) {
            return path;
        }
    }

    /** A path is read as given and recorded normalized, which are two places when a link precedes {@code ..}. */
    private static Set<Path> spellings(Path file) {
        Path absolute = file.toAbsolutePath();
        return new LinkedHashSet<>(List.of(absolute, absolute.normalize()));
    }

    private static List<Stored> stored(Path configDir, Roots registry) throws IOException {
        List<Stored> stored = new ArrayList<>();
        stored.add(new Stored(
                new Secret(Kind.CONFIGURATION, configDir),
                "set SYNCR_CONFIG to its new location and correct the paths in its " + Roots.FILE_NAME));
        for (Roots.Entry entry : registry.entries()) {
            String add = "register it again with syncr daemon add " + entry.root()
                    + (entry.passphraseFile().isPresent() ? " --passphrase-file <file>" : "")
                    + (entry.credentialsFile().isPresent() ? " --credentials-file <file>" : "");
            named(entry.passphraseFile().orElse(null), entry.credentialsFile().orElse(null))
                    .forEach(secret -> stored.add(new Stored(secret, add)));
            stored.addAll(privateKeysInUse(entry.root()));
        }
        DaemonConfig daemon = DaemonConfig.load(configDir);
        daemon.uiPasswordFile()
                .ifPresent(file -> stored.add(new Stored(
                        new Secret(Kind.UI_PASSWORD, file),
                        "set " + DaemonConfig.UI_PASSWORD_FILE + " in " + daemon.file() + " to its new location")));
        return stored;
    }

    private static List<Stored> privateKeysInUse(Path root) {
        return privateKeysOf(root).stream()
                .map(key -> new Stored(
                        key,
                        "set provider.identity in "
                                + Config.stateDirectory(root).resolve(Config.FILE_NAME) + " to its new location"))
                .toList();
    }

    private static List<Secret> privateKeysOf(Path root) {
        if (!Config.exists(root)) return List.of();
        try {
            Config config = Config.loadReadOnly(root);
            return privateKeys(config.providerId(), config.providerConfig());
        } catch (RuntimeException unreadable) {
            // Opening the folder reports what is wrong with its configuration.
            return List.of();
        }
    }
}
