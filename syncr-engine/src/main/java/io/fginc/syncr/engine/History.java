package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.format.ByteSource;
import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.format.RepositoryWriter;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.Operations;
import io.fginc.syncr.model.PathHistory;
import io.fginc.syncr.model.Projection;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * History browsing and selected-version restore (SYN-025). Every retained
 * version of a path is listed in causal order (parents before children,
 * then by author and sequence, never by wall clock). A version can be
 * extracted to a directory outside the folder without touching history,
 * or restored in place: that publishes a new version carrying the old
 * bytes whose parent is the path's single current head, so old content
 * comes back without rewriting history. A path with several heads is
 * refused until resolved, which keeps every unselected sibling.
 */
public final class History {

    /** One retained version and where it stands. */
    public record Entry(
            Version version,
            boolean head,
            boolean atPath,
            String actor,
            long sequence,
            Kind kind,
            long size,
            Optional<Long> mtime,
            Set<VersionId> parents) {}

    public record RestorePlan(
            RepositoryPath path, Version version, Optional<Version> parent, Path destination, boolean inPlace) {}

    public record Outcome(RepositoryPath path, VersionId restored, Optional<VersionId> published, Path destination) {}

    private final Workspace ws;

    public History(Workspace ws) {
        this.ws = ws;
    }

    public List<Entry> list(RepositoryPath path) {
        PathHistory history = history(path);
        Set<VersionId> headIds = new HashSet<>();
        history.heads().forEach(h -> headIds.add(h.id()));
        Optional<Version> presented =
                Projection.of(history.heads()).normalPath().map(Projection.PresentedHead::representative);
        List<Version> ordered = causalOrder(history.versions());
        List<Entry> out = new ArrayList<>();
        for (Version v : ordered) {
            out.add(new Entry(
                    v,
                    headIds.contains(v.id()),
                    presented.map(p -> p.id().equals(v.id())).orElse(false),
                    v.dot().actor().value(),
                    v.dot().sequence(),
                    v.kind(),
                    v.kind() == Kind.FILE ? v.content().length() : 0,
                    Optional.ofNullable(v.attributes().entries().get("mtime")).map(Long::parseLong),
                    v.parents()));
        }
        return out;
    }

    /** Parents before children; among the ready ones, author then sequence, so the order is the same everywhere. */
    static List<Version> causalOrder(java.util.Collection<Version> versions) {
        Set<VersionId> known = new HashSet<>();
        versions.forEach(v -> known.add(v.id()));
        List<Version> pending = new ArrayList<>(versions);
        pending.sort(Comparator.comparing((Version v) -> v.dot().actor().value())
                .thenComparingLong(v -> v.dot().sequence())
                .thenComparing(v -> v.id().value()));
        List<Version> out = new ArrayList<>();
        Set<VersionId> placed = new HashSet<>();
        while (!pending.isEmpty()) {
            boolean progressed = false;
            for (java.util.Iterator<Version> it = pending.iterator(); it.hasNext(); ) {
                Version v = it.next();
                boolean ready = v.parents().stream().allMatch(p -> placed.contains(p) || !known.contains(p));
                if (ready) {
                    out.add(v);
                    placed.add(v.id());
                    it.remove();
                    progressed = true;
                    break; // restart so the author/sequence order applies among the newly ready
                }
            }
            if (!progressed) {
                out.addAll(pending); // a cycle cannot happen with validated parents; never lose a version
                break;
            }
        }
        return out;
    }

    private PathHistory history(RepositoryPath path) {
        PathHistory history = ws.state().reader().history(path);
        if (history.versions().isEmpty()) {
            throw new EngineException(path + " is not a known path");
        }
        return history;
    }

    /** A version nobody has here can be in a commit this device knows of and does not have. */
    private String missing() {
        Gaps gaps = Gaps.of(ws, Optional.empty());
        return gaps.none() ? "" : ". It can be in what is missing here: " + String.join("; ", gaps.describe());
    }

    /** What a restore would do, without doing it. */
    public RestorePlan plan(RepositoryPath path, VersionId id, Optional<Path> into) {
        PathHistory history = history(path);
        Version version = history.version(id)
                .orElseThrow(() -> new EngineException(
                        id + " is not a retained version of " + path + "; see 'syncr history'" + missing()));
        if (version.kind() != Kind.FILE) {
            throw new EngineException(id + " is a " + version.kind().name().toLowerCase(java.util.Locale.ROOT)
                    + " version of " + path + "; only file versions can be restored");
        }
        if (into.isPresent()) {
            return new RestorePlan(
                    path, version, Optional.empty(), LocalPaths.resolve(into.get(), path.value()), false);
        }
        Set<Version> heads = history.heads();
        if (heads.size() > 1) {
            throw new EngineException(
                    path + " has " + heads.size()
                            + " current versions; resolve the conflict first (syncr conflicts list) so the restore has one parent");
        }
        Version parent = heads.iterator().next();
        return new RestorePlan(
                path, version, Optional.of(parent), LocalNames.load(ws).resolve(path.value()), true);
    }

    /** Extracts the version's bytes to {@code into/<path>}; history and the folder stay as they are. */
    public Outcome extract(RepositoryPath path, VersionId id, Path into) throws IOException {
        RestorePlan plan = plan(path, id, Optional.of(into));
        write(plan.version(), into, plan.destination());
        return new Outcome(path, id, Optional.empty(), plan.destination());
    }

    /**
     * Puts the version's bytes back at the path and publishes them as a new
     * version descending from the current head: a restore is an ordinary
     * causal operation, not a rewrite.
     */
    public Outcome restoreInPlace(RepositoryPath path, VersionId id) throws IOException {
        ws.policy().requireBoth();
        new Publisher(ws).releaseUnfrozen();
        RestorePlan plan = plan(path, id, Optional.empty());
        Version parent = plan.parent().orElseThrow();
        if (parent.kind() == Kind.FILE && parent.content().equals(plan.version().content())) {
            return new Outcome(path, id, Optional.empty(), plan.destination()); // already that content
        }
        Path destination = plan.destination();
        if (Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)) {
            if (parent.kind() != Kind.FILE || LocalNames.load(ws).foreign(path.value())) {
                throw new EngineException(path + ": another file is where this one would go (" + destination
                        + "); move that file away, or extract the version with --into");
            }
            if (!Scanner.fingerprint(destination).equals(parent.content().digest())) {
                throw new EngineException(path + " has an unpublished local edit; run sync first so nothing is lost");
            }
            Path preimages = Config.stateDirectory(ws.root()).resolve("preimages");
            Files.createDirectories(preimages);
            Files.copy(
                    destination,
                    preimages.resolve(Scanner.fingerprint(destination)),
                    StandardCopyOption.REPLACE_EXISTING);
        }
        write(plan.version(), ws.root(), destination);
        Publisher publisher = new Publisher(ws);
        VersionId newId = new VersionId(Identifier.random(RandomSource.secure()).encoded());
        Version restored = Operations.resolve(
                newId,
                List.of(parent),
                publisher.nextDot(),
                plan.version().content(),
                plan.version().attributes());
        Publisher.Outcome published =
                publisher.publishExplicit(RepositoryWriter.Entry.file(restored, ByteSource.of(destination)));
        if (!published.published()) {
            throw new EngineException("the restored version could not be published now (" + published.state()
                    + "); the file is in place and the next sync publishes it");
        }
        long size = Files.size(destination);
        long mtime = Files.getLastModifiedTime(destination).toMillis();
        ws.state().transaction(tx -> {
            tx.materialization().recordApplied(path, newId, restored.content().digest());
            tx.materialization().recordObserved(path, restored.content().digest(), size, mtime);
            return null;
        });
        return new Outcome(path, id, Optional.of(newId), destination);
    }

    private void write(Version version, Path root, Path destination) throws IOException {
        FileManifest manifest = new Indexer(ws).manifest(version).orElse(null);
        if (manifest == null) {
            throw new EngineException("the content of version " + version.id() + " is no longer kept");
        }
        LocalPaths.check(root, destination);
        Files.createDirectories(destination.getParent());
        Path temp = Files.createTempFile(destination.getParent(), ".syncr-restore-", ".tmp");
        try (OutputStream out = Files.newOutputStream(temp, LinkOption.NOFOLLOW_LINKS)) {
            ws.reader().restore(ws.fetcher(), manifest, out);
        } catch (RuntimeException | IOException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
        try {
            LocalPaths.check(root, destination);
            Files.move(temp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
        String mtime = version.attributes().entries().get("mtime");
        if (mtime != null) {
            Files.setLastModifiedTime(destination, FileTime.fromMillis(Long.parseLong(mtime)));
        }
    }
}
