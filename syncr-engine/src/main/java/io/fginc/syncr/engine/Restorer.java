package io.fginc.syncr.engine;

import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.format.ObjectFetcher;
import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * {@code syncr restore --into <dir>}: rebuilds the presented state of every
 * path into an empty destination, byte for byte, with mtime and the
 * executable bit. Every file is reconstructed and verified in a temporary
 * file before it takes its final name.
 */
public final class Restorer {

    /**
     * {@code collisions} names every path that could not have its own name on the destination's volume.
     * {@code through} is the state that was restored: the last commit included from each device.
     * {@code gaps} is what that state leaves out, and is empty unless the caller allowed it.
     */
    public record Report(
            int files,
            int directories,
            long bytes,
            List<DestinationPlan.Collision> collisions,
            Map<ActorId, Long> through,
            Gaps gaps) {}

    /** Refusal to present an older state as the latest one. The message has one line per gap. */
    public static final class IncompleteException extends EngineException {
        private static final long serialVersionUID = 1L;

        IncompleteException(Gaps gaps) {
            super(explain(gaps));
        }

        private static String explain(Gaps gaps) {
            boolean refused = gaps.commits().stream().anyMatch(c -> c.state() == Gaps.State.REFUSED);
            boolean waiting = gaps.unchecked().isPresent()
                    || gaps.commits().stream().anyMatch(c -> c.state() == Gaps.State.WAITING);
            StringBuilder out =
                    new StringBuilder("nothing restored: this device cannot give back the latest state of the folder");
            gaps.describe().forEach(line -> out.append("\n  ! ").append(line));
            if (waiting) out.append("\nRun the restore again when what is missing is available.");
            if (refused)
                out.append(
                        "\nA refused commit stays out, and so do later commits built on it: waiting does not bring them back.");
            return out.append("\nTo restore what this device has without it, allow an incomplete restore")
                    .append(" (--allow-incomplete).")
                    .toString();
        }
    }

    private final Workspace ws;
    private final Function<Path, NamingRule> naming;

    public Restorer(Workspace ws) {
        this(ws, NamingRule::of);
    }

    /** {@code naming} gives the rule of the volume holding an existing directory. */
    Restorer(Workspace ws, Function<Path, NamingRule> naming) {
        this.ws = ws;
        this.naming = naming;
    }

    public Report restore(Path destination) throws IOException {
        return restore(destination, false);
    }

    public Report restore(Path destination, boolean preview) throws IOException {
        return restore(destination, preview, false);
    }

    /**
     * Preview validates the destination and plans every path without fetching payloads, and leaves
     * nothing behind. Both modes fail before writing when some path cannot be given a name, and
     * throw {@link IncompleteException} when a known commit is missing from the index or the
     * storage could not say whether there are others. {@code allowIncomplete} restores what the
     * index holds instead, and the report says what that leaves out.
     */
    public Report restore(Path destination, boolean preview, boolean allowIncomplete) throws IOException {
        destination = destination.toAbsolutePath().normalize();
        validateDestination(destination);
        Gaps gaps = discover();
        if (!gaps.none() && !allowIncomplete) {
            throw new IncompleteException(gaps);
        }
        return exportIndex(destination, preview, new Indexer(ws).snapshot(), gaps);
    }

    static void validateDestination(Path destination) throws IOException {
        LocalPaths.check(destination, destination);
        if (Files.exists(destination)) {
            try (Stream<Path> entries = Files.list(destination)) {
                if (entries.findAny().isPresent()) {
                    throw new EngineException(
                            "destination " + destination + " is not empty; restore needs a clean destination");
                }
            }
        }
    }

    Report exportIndex(Path destination, boolean preview, Indexer.Index index, Gaps gaps) throws IOException {
        if (index.commits().isEmpty()) {
            throw new EngineException("nothing indexed yet; run sync first");
        }
        Map<ActorId, Long> through = new TreeMap<>(Comparator.comparing(ActorId::value));
        index.commits().forEach(c -> through.merge(new ActorId(c.actor().encoded()), c.seq(), Math::max));
        Map<RepositoryPath, Version> presented = index.presented();
        DestinationPlan plan = DestinationPlan.of(presented, naming.apply(existing(destination)));
        if (!plan.impossible().isEmpty()) {
            var first = plan.impossible().entrySet().iterator().next();
            throw new EngineException("nothing restored: " + plan.impossible().size()
                    + " paths cannot be written on this volume; " + first.getKey() + ": " + first.getValue());
        }
        for (RepositoryPath path : presented.keySet()) {
            LocalPaths.validate(path.value());
            LocalPaths.resolve(destination, plan.local(path.value()));
        }
        if (preview) {
            int directories = 0;
            long bytes = 0;
            for (Version v : presented.values()) {
                if (v.kind() == Kind.DIRECTORY) {
                    directories++;
                } else {
                    FileManifest manifest = index.manifests().get(v.id());
                    if (manifest == null) throw new EngineException("the content is no longer kept: " + v.path());
                    bytes += manifest.fileLength();
                }
            }
            return new Report(presented.size() - directories, directories, bytes, plan.collisions(), through, gaps);
        }
        // Every object of every file is fetched and hash-checked before a single byte is written.
        Set<io.fginc.syncr.crypto.Identifier> verified = new java.util.HashSet<>();
        for (Version v : presented.values()) {
            FileManifest m = index.manifests().get(v.id());
            if (v.kind() == Kind.FILE && m == null) {
                throw new EngineException("the content is no longer kept: " + v.path());
            }
            if (m != null) {
                for (io.fginc.syncr.format.ManifestEntry e : m.entries()) {
                    if (verified.add(e.object().name())) {
                        ws.fetcher().fetchVerified(e.object());
                    }
                }
            }
        }
        validateDestination(destination);
        Files.createDirectories(destination);
        // The pass above reads every object from the backend on purpose: a restore verifies before
        // it writes. Materialising them is the other half, where one packed object is asked for
        // once per file inside it.
        ObjectFetcher fetcher = new CachedFetcher(ws.fetcher(), ws.config().size());
        int files = 0;
        int directories = 0;
        long bytes = 0;
        for (Map.Entry<RepositoryPath, Version> e : presented.entrySet()) {
            Version v = e.getValue();
            Path target = LocalPaths.resolve(destination, plan.local(e.getKey().value()));
            if (v.kind() == Kind.DIRECTORY) {
                Files.createDirectories(target);
                directories++;
                continue;
            }
            FileManifest manifest = index.manifests().get(v.id());
            if (manifest == null) {
                throw new EngineException("the content is no longer kept: " + e.getKey());
            }
            Files.createDirectories(target.getParent());
            Path temp = Files.createTempFile(target.getParent(), ".syncr-restore-", ".tmp");
            try (OutputStream out = Files.newOutputStream(temp, LinkOption.NOFOLLOW_LINKS)) {
                ws.reader().restore(fetcher, manifest, out);
            } catch (RuntimeException | IOException ex) {
                Files.deleteIfExists(temp);
                throw ex;
            }
            try {
                LocalPaths.check(destination, target);
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new EngineException(e.getKey() + ": " + target + " exists already; restore stopped");
                }
                Displacement.moveNew(temp, target);
            } finally {
                Files.deleteIfExists(temp);
            }
            applyAttributes(target, v);
            files++;
            bytes += manifest.fileLength();
        }
        return new Report(files, directories, bytes, plan.collisions(), through, gaps);
    }

    /** A storage that refuses to answer is a gap like one that is down: what is retained here can still be restored. */
    private Gaps discover() {
        try {
            return new Indexer(ws).poll().gaps();
        } catch (StorageException e) {
            return Gaps.of(ws, Optional.of("the storage cannot be read (" + e.getMessage() + ")"));
        }
    }

    /** The destination, or the directory it will be created in. */
    private static Path existing(Path destination) {
        Path at = destination;
        while (!Files.isDirectory(at) && at.getParent() != null) {
            at = at.getParent();
        }
        return at;
    }

    private static void applyAttributes(Path target, Version v) throws IOException {
        String mtime = v.attributes().entries().get("mtime");
        if (mtime != null) {
            Files.setLastModifiedTime(target, FileTime.fromMillis(Long.parseLong(mtime)));
        }
        if ("true".equals(v.attributes().entries().get("executable"))
                && target.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Set<PosixFilePermission> perms = new java.util.HashSet<>(Files.getPosixFilePermissions(target));
            perms.add(PosixFilePermission.OWNER_EXECUTE);
            Files.setPosixFilePermissions(target, perms);
        }
    }
}
