package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.filesystem.IgnoreDefaults;
import io.fginc.syncr.filesystem.IgnoreRules;
import io.fginc.syncr.filesystem.ScanResult;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.state.h2.StateStore;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

/**
 * Creates, joins or re-hosts a repository for a folder on behalf of the
 * daemon (the web UI's "Add a folder"): runs init or
 * connect, or points at an existing {@code .syncr}, then keeps the
 * passphrase and provider credentials in owner-only files under the
 * configuration directory so the daemon can reopen the folder unattended,
 * and returns the registry entry pointing at them. The same result as
 * {@code syncr init --passphrase-file --credentials-file} or
 * {@code syncr daemon add}.
 */
public final class FolderSetup {

    public record Request(
            Path folder,
            String providerId,
            Map<String, String> providerConfig,
            Map<String, String> secrets,
            char[] passphrase,
            Optional<Identifier> repository,
            WireSize size) {}

    public record Result(Roots.Entry entry, Identifier repository, String actor) {}

    private FolderSetup() {}

    public static Result perform(Path configDir, Request request) throws IOException {
        Path folder = request.folder().toAbsolutePath().normalize();
        SecretPlacement.requireOutside(
                configDir, folder, SecretPlacement.privateKeys(request.providerId(), request.providerConfig()));
        StorePlacement.requireApart(
                configDir, folder, request.providerId(), request.providerConfig(), request.repository());
        if (Config.exists(folder)) {
            throw new EngineException(folder + " is already a syncr root");
        }
        LocalFormat.checkExisting(configDir.resolve(Roots.FILE_NAME));
        StateStore.checkCompatibility(Config.stateDirectory(folder));
        Files.createDirectories(folder);
        Path secrets = Roots.ensureConfigDirectory(
                Roots.ensureConfigDirectory(configDir).resolve("secrets"));
        String stem = stem(folder);
        Path passphraseFile = secrets.resolve(stem + ".passphrase");
        writeOwnerOnly(passphraseFile, new String(request.passphrase()) + "\n");
        Optional<Path> credentialsFile = Optional.empty();
        Credentials credentials = Credentials.none();
        if (!request.secrets().isEmpty()) {
            Path file = writeCredentials(secrets.resolve(stem + ".credentials"), folder, request.secrets());
            credentialsFile = Optional.of(file);
            credentials = Credentials.of(request.secrets());
        }
        Identifier repository;
        String actor;
        try (Workspace ws = request.repository().isPresent()
                ? Workspace.connect(
                        folder,
                        request.providerId(),
                        request.providerConfig(),
                        request.repository().get(),
                        request.passphrase().clone(),
                        Providers.discover(),
                        credentials)
                : Workspace.init(
                        folder,
                        request.providerId(),
                        request.providerConfig(),
                        request.passphrase().clone(),
                        request.size(),
                        Providers.discover(),
                        credentials)) {
            repository = ws.config().repoId();
            actor = ws.actor().toString();
        } catch (RuntimeException | Error e) {
            // An Error too: a backend that cannot be opened at all in this image must not
            // leave this folder's passphrase behind for a repository that was never created.
            Files.deleteIfExists(passphraseFile);
            if (credentialsFile.isPresent()) {
                Files.deleteIfExists(credentialsFile.get());
            }
            throw e;
        }
        // Only now: a setup that failed above has left no root, and must leave no file either.
        IgnoreDefaults.writeIfAbsent(folder);
        return new Result(new Roots.Entry(folder, Optional.of(passphraseFile), credentialsFile), repository, actor);
    }

    /**
     * The same, for a folder that syncs device to device with no storage
     * location behind it: {@code syncr peer init}, from a caller that is
     * already running rather than from a stopped command line.
     *
     * <p>There is no provider and no credentials file — a P2P repository has
     * nowhere to sign in to — so only the passphrase is written, and it is
     * written the same way, because the daemon has to reopen this folder at
     * every start and a secret it cannot read again leaves the folder stopped.
     */
    public static Result performPeer(Path configDir, Path folder, char[] passphrase, WireSize size) throws IOException {
        Path root = folder.toAbsolutePath().normalize();
        SecretPlacement.requireOutside(configDir, root, List.of());
        StorePlacement.requireApart(configDir, root);
        if (Config.exists(root)) {
            throw new EngineException(root + " is already a syncr root");
        }
        LocalFormat.checkExisting(configDir.resolve(Roots.FILE_NAME));
        StateStore.checkCompatibility(Config.stateDirectory(root));
        Files.createDirectories(root);
        Path secrets = Roots.ensureConfigDirectory(
                Roots.ensureConfigDirectory(configDir).resolve("secrets"));
        Path passphraseFile = secrets.resolve(stem(root) + ".passphrase");
        writeOwnerOnly(passphraseFile, new String(passphrase) + "\n");
        Identifier repository;
        String actor;
        try (Workspace ws = Workspace.initPeer(root, passphrase.clone(), size)) {
            repository = ws.config().repoId();
            actor = ws.actor().toString();
        } catch (RuntimeException | Error e) {
            // An Error too, for the reason perform() above catches one: a
            // half-made root must not leave a passphrase file behind for a
            // repository that was never created, which the next attempt at the
            // same path would silently reuse.
            Files.deleteIfExists(passphraseFile);
            throw e;
        }
        // The folder as it was given, exactly as perform() above records it.
        // A P2P workspace opens through its real path while a backend one does
        // not, so this used to have to store ws.root() or the root went
        // missing from every session lookup; root identity resolves links on
        // both sides now (Roots.canonical), so the two agree again.
        return new Result(new Roots.Entry(root, Optional.of(passphraseFile), Optional.empty()), repository, actor);
    }

    /** What a folder holds as syncr sees it, before anything has been published. */
    public record Inventory(long files, long bytes, int ignored, boolean complete) {}

    /**
     * Counts what the folder's current rules would inventory, without hashing a byte. Registering
     * a folder is the moment its size is a choice — 18 GB of build output is worth knowing about
     * before the first sync rather than after it.
     */
    public static Inventory inventory(Path folder) throws IOException {
        IgnoreRules rules = StorePlacement.leavingOutStore(IgnoreRules.load(folder), folder);
        ScanResult result = Scanner.metadataOnly(folder, rules).scan();
        long files = result.entries().stream()
                .filter(entry -> entry.kind() == Kind.FILE)
                .count();
        long bytes = result.entries().stream().mapToLong(ScanResult.Entry::size).sum();
        return new Inventory(files, bytes, result.ignored(), result.complete());
    }

    /**
     * Secret files already stored for {@code folder}, if any. Missing files
     * are absent; this does not create the secrets directory.
     */
    public static Roots.Entry locate(Path configDir, Path folder) {
        Path root = folder.toAbsolutePath().normalize();
        Path secrets = configDir.resolve("secrets");
        String key = stem(root);
        Path passphraseFile = secrets.resolve(key + ".passphrase");
        Path credentialsFile = secrets.resolve(key + ".credentials");
        return new Roots.Entry(
                root,
                Files.isRegularFile(passphraseFile) ? Optional.of(passphraseFile) : Optional.empty(),
                Files.isRegularFile(credentialsFile) ? Optional.of(credentialsFile) : Optional.empty());
    }

    /**
     * Registry entry that hosts an existing syncr folder. Leftover secret
     * files are reused; a provided passphrase or credentials map replaces
     * them. The folder's {@code .syncr} is not modified.
     */
    public static Roots.Entry watch(
            Path configDir, Path folder, Optional<char[]> passphrase, Map<String, String> secrets) throws IOException {
        Path root = folder.toAbsolutePath().normalize();
        SecretPlacement.requireOutside(configDir, root, List.of());
        StorePlacement.requireApart(configDir, root);
        if (!Config.exists(root)) {
            throw new EngineException(root + " is not a syncr root");
        }
        LocalFormat.checkExisting(configDir.resolve(Roots.FILE_NAME));
        Config.loadReadOnly(root);
        Path secretsDir = Roots.ensureConfigDirectory(
                Roots.ensureConfigDirectory(configDir).resolve("secrets"));
        String key = stem(root);
        Path passphraseFile = secretsDir.resolve(key + ".passphrase");
        if (passphrase.isPresent() && passphrase.get().length > 0) {
            writeOwnerOnly(passphraseFile, new String(passphrase.get()) + "\n");
        }
        Path credentialsFile = secretsDir.resolve(key + ".credentials");
        Map<String, String> provided = secrets == null ? Map.of() : secrets;
        if (!provided.isEmpty()) {
            writeCredentials(credentialsFile, root, provided);
        }
        if (!Files.isRegularFile(passphraseFile)) {
            throw new EngineException(root + " needs a passphrase");
        }
        return new Roots.Entry(
                root,
                Optional.of(passphraseFile),
                Files.isRegularFile(credentialsFile) ? Optional.of(credentialsFile) : Optional.empty());
    }

    /** Replaces the passphrase the daemon holds for {@code folder} (after a rotation, SYN-027); returns the file. */
    public static Path updatePassphrase(Path configDir, Path folder, char[] passphrase) throws IOException {
        SecretPlacement.requireOutside(configDir, folder, List.of());
        LocalFormat.checkExisting(configDir.resolve(Roots.FILE_NAME));
        if (Config.exists(folder)) {
            Config.loadReadOnly(folder);
        } else {
            StateStore.checkCompatibility(Config.stateDirectory(folder));
        }
        Path secrets = Roots.ensureConfigDirectory(
                Roots.ensureConfigDirectory(configDir).resolve("secrets"));
        Path file = secrets.resolve(stem(folder.toAbsolutePath().normalize()) + ".passphrase");
        writeOwnerOnly(file, new String(passphrase) + "\n");
        java.util.Arrays.fill(passphrase, '\0');
        return file;
    }

    /** Removes the secret files a setup wrote for {@code folder}, if any. */
    public static void forgetSecrets(Path configDir, Path folder) throws IOException {
        Path secrets = configDir.resolve("secrets");
        String stem = stem(folder.toAbsolutePath().normalize());
        Files.deleteIfExists(secrets.resolve(stem + ".passphrase"));
        Files.deleteIfExists(secrets.resolve(stem + ".credentials"));
    }

    private static String stem(Path folder) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(folder.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path writeCredentials(Path file, Path folder, Map<String, String> secrets) throws IOException {
        Properties p = new Properties();
        secrets.forEach(p::setProperty);
        java.io.StringWriter text = new java.io.StringWriter();
        p.store(text, "provider credentials for " + folder);
        writeOwnerOnly(file, text.toString());
        return file;
    }

    private static void writeOwnerOnly(Path file, String text) throws IOException {
        PrivateFiles.write(file, text);
    }
}
