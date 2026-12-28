package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.filesystem.IgnoreRules;
import io.fginc.syncr.filesystem.PathPolicy;
import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Keeps synchronized folders and the repositories stored on this machine apart. A repository inside
 * a synchronized folder is published as if it were the user's files, and publishing adds objects to
 * it, so there is always something new to publish. A folder inside a repository mixes the user's
 * files with its objects.
 *
 * <p>Call one of the {@code requireApart} methods before a folder is registered or a location is
 * recorded, in both cases before anything is written. {@link #warnings} reports the setups an
 * earlier version accepted, and {@link #leavingOutStore} keeps such a folder from publishing its own
 * repository. Only the filesystem provider stores on this machine as far as syncr can tell; every
 * other provider passes.
 */
public final class StorePlacement {

    /** The directory that holds the repository of a folder. */
    private record Store(Path directory, Path folder) {}

    private StorePlacement() {}

    /**
     * Refuses to register {@code folder} when it contains, or lies in, a repository that a registered
     * folder uses, or when its own configuration names one in a synchronized folder. A folder that is
     * registered already passes: stopping it is not this check's to decide.
     *
     * @throws EngineException naming the location, the folder and what to do
     */
    public static void requireApart(Path configDir, Path folder) throws IOException {
        Roots registry = Roots.load(configDir);
        Path root = folder.toAbsolutePath().normalize();
        if (registry.find(root).isPresent()) return;
        PathContainment.physical(root);
        Optional<Store> own = storeOf(root);
        if (own.isPresent()) {
            refuse(own.get().directory(), own.get().directory(), rootsWith(registry, root), relocation(root));
        }
        for (Roots.Entry entry : registry.entries()) {
            Optional<Store> store = storeOf(entry.root());
            if (store.isEmpty()) continue;
            String name = "the storage location " + store.get().directory() + " of the folder " + entry.root();
            switch (relation(store.get().directory(), root)) {
                case INSIDE, EQUAL ->
                    throw new EngineException(root + " contains " + name
                            + ", whose objects would be published with the folder. Choose another folder, or first "
                            + relocation(entry.root()) + ". Nothing was changed.");
                case ENCLOSING ->
                    throw new EngineException(root + " is inside " + name
                            + ", which must hold nothing but the repository. Choose another folder."
                            + " Nothing was changed.");
                case OUTSIDE -> {
                    // Neither can write into the other.
                }
            }
        }
    }

    /**
     * The same for a folder about to store a repository at a location the user names. The repository
     * goes to a directory of its own beneath it, so the location may also hold synchronized folders,
     * as a disk does.
     *
     * @param repository the repository to join there; empty for a new one
     */
    public static void requireApart(
            Path configDir,
            Path folder,
            String providerId,
            Map<String, String> providerConfig,
            Optional<Identifier> repository)
            throws IOException {
        Optional<Path> location = directory(providerId, providerConfig);
        if (location.isPresent()) {
            refuse(
                    location.get(),
                    repository.map(id -> location.get().resolve(id.encoded())).orElse(null),
                    rootsWith(Roots.load(configDir), folder.toAbsolutePath().normalize()),
                    "choose a location outside every synchronized folder");
        }
        requireApart(configDir, folder);
    }

    /** The same for a folder about to take over a complete configuration, such as a recovery kit. */
    public static void requireApart(Path configDir, Path folder, Config config) throws IOException {
        Optional<Path> store = directory(config.providerId(), config.providerConfig());
        if (store.isPresent()) {
            refuse(
                    store.get(),
                    store.get(),
                    rootsWith(Roots.load(configDir), folder.toAbsolutePath().normalize()),
                    "choose another folder, or move the repository outside every synchronized folder and rebuild from a"
                            + " recovery kit that names its new location");
        }
        requireApart(configDir, folder);
    }

    /** One line for each repository of a registered folder that is mixed with a registered folder. */
    public static List<String> warnings(Path configDir) throws IOException {
        List<Path> roots = new ArrayList<>();
        Roots.load(configDir).entries().forEach(entry -> roots.add(entry.root()));
        return warnings(roots, roots);
    }

    /** The same for the repository of one folder, registered or not. */
    public static List<String> warnings(Path configDir, Path folder) throws IOException {
        Path root = folder.toAbsolutePath().normalize();
        return warnings(List.of(root), rootsWith(Roots.load(configDir), root));
    }

    private static List<String> warnings(List<Path> owners, List<Path> roots) {
        List<String> lines = new ArrayList<>();
        for (Path owner : owners) {
            Optional<Store> store = storeOf(owner);
            if (store.isEmpty()) continue;
            Path directory = store.get().directory();
            for (Path root : roots) {
                PathContainment.Relation relation = relation(directory, root);
                if (relation == PathContainment.Relation.OUTSIDE) continue;
                String line = "WARNING: the storage location " + directory + " of the folder " + owner;
                if (relation == PathContainment.Relation.ENCLOSING) {
                    line += " contains the synchronized folder " + root
                            + ", whose files are mixed with the repository's objects.";
                } else {
                    // A folder leaves out the repository it uses itself, whichever folder this line is about.
                    boolean leftOut = relation == PathContainment.Relation.INSIDE
                            && storeOf(root)
                                    .filter(s -> relation(s.directory(), directory) == PathContainment.Relation.EQUAL)
                                    .isPresent();
                    line += " is inside the synchronized folder " + root
                            + (leftOut
                                    ? ". It is left out of synchronization there, but copies published before remain in"
                                            + " the history."
                                    : ", which publishes the repository's objects as its own files.");
                }
                lines.add(line + " To separate them, " + relocation(owner) + ".");
            }
        }
        return List.copyOf(lines);
    }

    /**
     * The rules, which also leave out the folder's own repository when that lies in the folder. Its
     * objects are then neither published nor deleted or replaced by what other devices publish.
     */
    public static IgnoreRules leavingOutStore(IgnoreRules rules, Path root, Config config) {
        Optional<Path> store = directory(config.providerId(), config.providerConfig());
        if (store.isEmpty()) return rules;
        Optional<Path> beneath;
        try {
            beneath = PathContainment.beneath(store.get(), root);
        } catch (IOException unreachable) {
            Path given = store.get().toAbsolutePath().normalize();
            Path folder = root.toAbsolutePath().normalize();
            beneath = given.startsWith(folder) && !given.equals(folder)
                    ? Optional.of(folder.relativize(given))
                    : Optional.empty();
        }
        List<String> names = new ArrayList<>();
        beneath.ifPresent(path -> path.forEach(name -> names.add(name.toString())));
        if (names.isEmpty()) return rules;
        // A name with no canonical form is never inventoried, so there is nothing to leave out.
        return PathPolicy.canonicalize(String.join("/", names))
                .canonical()
                .map(canonical -> rules.leavingOut(canonical.path()))
                .orElse(rules);
    }

    /** The same for a folder that may not be a syncr folder yet. */
    public static IgnoreRules leavingOutStore(IgnoreRules rules, Path root) {
        return configOf(root)
                .map(config -> leavingOutStore(rules, root, config))
                .orElse(rules);
    }

    /**
     * @param location what the user knows the store by
     * @param repository the directory only the repository writes to; null while it has no name
     */
    private static void refuse(Path location, Path repository, List<Path> roots, String remedy) throws IOException {
        PathContainment.physical(location);
        List<Path> checked = new ArrayList<>(roots);
        for (Path p = PathContainment.physical(location); p != null; p = p.getParent()) {
            if (Config.exists(p)) checked.add(p); // a folder this registry does not know, told by its state
        }
        String choose = Character.toUpperCase(remedy.charAt(0)) + remedy.substring(1);
        for (Path root : checked) {
            PathContainment.Relation relation = relation(location, root);
            if (relation.within()) {
                throw new EngineException("the storage location " + location + " is "
                        + (relation == PathContainment.Relation.EQUAL ? "" : "inside ") + "the synchronized folder "
                        + root + ", which would publish the repository's own objects again and again. " + choose
                        + ". Nothing was changed.");
            }
            if (repository != null && relation(repository, root) != PathContainment.Relation.OUTSIDE) {
                throw new EngineException("the synchronized folder " + root
                        + " and the repository in the storage location "
                        + location + " would share the directory " + repository + ". Choose another folder or another"
                        + " location. Nothing was changed.");
            }
        }
    }

    private static String relocation(Path folder) {
        return "stop syncr, move the repository to a directory outside every synchronized folder and set"
                + " provider.root in " + Config.stateDirectory(folder).resolve(Config.FILE_NAME)
                + " to its new location";
    }

    private static List<Path> rootsWith(Roots registry, Path folder) {
        List<Path> roots = new ArrayList<>(List.of(folder));
        registry.entries().forEach(entry -> roots.add(entry.root()));
        return roots;
    }

    /**
     * A location that cannot be resolved, such as a drive that went away, is compared as written, so
     * that it does not stop the setup of every other folder. What a caller names is resolved before
     * it gets here.
     */
    private static PathContainment.Relation relation(Path location, Path root) {
        try {
            return PathContainment.relation(location, root);
        } catch (IOException unreachable) {
            Path one = location.toAbsolutePath().normalize();
            Path other = root.toAbsolutePath().normalize();
            if (one.equals(other)) return PathContainment.Relation.EQUAL;
            if (one.startsWith(other)) return PathContainment.Relation.INSIDE;
            return other.startsWith(one) ? PathContainment.Relation.ENCLOSING : PathContainment.Relation.OUTSIDE;
        }
    }

    private static Optional<Store> storeOf(Path root) {
        return configOf(root)
                .flatMap(config -> directory(config.providerId(), config.providerConfig()))
                .map(directory -> new Store(directory, root));
    }

    private static Optional<Config> configOf(Path root) {
        if (!Config.exists(root)) return Optional.empty();
        try {
            return Optional.of(Config.loadReadOnly(root));
        } catch (RuntimeException unreadable) {
            // Opening the folder reports what is wrong with its configuration.
            return Optional.empty();
        }
    }

    private static Optional<Path> directory(String providerId, Map<String, String> providerConfig) {
        String root = providerConfig.get("root");
        if (!"filesystem".equals(providerId) || root == null || root.isBlank()) return Optional.empty();
        try {
            return Optional.of(Path.of(root));
        } catch (InvalidPathException elsewhere) {
            // Opening the provider reports a location this system cannot name.
            return Optional.empty();
        }
    }
}
