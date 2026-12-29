package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.format.ByteSource;
import io.fginc.syncr.format.RepositoryWriter;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.Operations;
import io.fginc.syncr.model.PathHistory;
import io.fginc.syncr.model.Projection;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.state.h2.ConflictRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * {@code syncr conflicts resolve} and {@code discard}: publishes one version
 * that names every current head of the path as a parent, carrying the kept
 * version's content (or a tombstone), then makes the folder match: the kept
 * copy takes the path, other copies are removed, the mapping rows close.
 * Explicit resolution therefore dominates exactly its selected parents
 * (PROTOCOL.md section 3).
 */
public final class Resolver {

    public record Outcome(RepositoryPath path, VersionId resolution, int parents, long seq) {}

    private final Workspace ws;
    /** Where paths are on disk; replaced by every resolution. */
    private LocalNames names;

    public Resolver(Workspace ws) {
        this.ws = ws;
    }

    /** Keeps the version presented at the path and supersedes every other head. */
    public Outcome discard(RepositoryPath path) throws IOException {
        new Publisher(ws).releaseUnfrozen();
        PathHistory history = history(path);
        Projection projection = Projection.of(history.heads());
        Version keep = projection
                .normalPath()
                .map(Projection.PresentedHead::representative)
                .orElseGet(() -> projection.presented().getFirst().representative());
        return resolve(path, keep.id());
    }

    public Outcome resolve(RepositoryPath path, VersionId keepId) throws IOException {
        new Publisher(ws).releaseUnfrozen();
        return resolve(path, keepId, history(path).heads(), Optional.empty());
    }

    public ConflictReview preview(RepositoryPath path, String choice, boolean showText) throws IOException {
        ws.policy().requireBoth();
        return ConflictReview.inspect(ws, path, choice, showText, history(path).heads());
    }

    public Outcome confirm(RepositoryPath path, String choice, String revision) throws IOException {
        new Publisher(ws).releaseUnfrozen();
        var heads = history(path).heads();
        var review = ConflictReview.inspect(ws, path, choice, false, heads);
        if (!review.revision().equals(revision)) throw ConflictReview.changed();
        return resolve(path, review.keep(), heads, Optional.of(review));
    }

    private Outcome resolve(
            RepositoryPath path, VersionId keepId, Set<Version> heads, Optional<ConflictReview> reviewed)
            throws IOException {
        ws.policy().requireBoth();
        names = LocalNames.load(ws);
        if (heads.size() < 2) {
            throw new EngineException(path + " has no conflict to resolve");
        }
        Version keep = heads.stream()
                .filter(v -> v.id().equals(keepId))
                .findFirst()
                .orElseThrow(() -> new EngineException(
                        keepId + " is not a current version of " + path + "; run 'conflicts list'"));
        Projection projection = Projection.of(heads);
        Publisher publisher = new Publisher(ws);
        Path destination = names.resolve(path.value());
        if (names.foreign(path.value())) {
            throw new EngineException(
                    path + ": another file has its name on this volume (" + destination + "); run sync first");
        }
        VersionId id = new VersionId(Identifier.random(RandomSource.secure()).encoded());
        Version resolution;
        Optional<Path> source = Optional.empty();
        if (keep.kind() == Kind.TOMBSTONE) {
            resolution = Operations.resolve(id, heads, publisher.nextDot(), null, keep.attributes());
        } else if (keep.kind() == Kind.DIRECTORY) {
            throw new EngineException("resolving in favour of a directory version is not supported yet (NS-04)");
        } else {
            boolean atPath =
                    projection.normalPath().map(n -> n.members().contains(keep)).orElse(false);
            Path file = atPath
                    ? destination
                    : artifactOf(path, keep, projection)
                            .orElseThrow(
                                    () -> new EngineException("no copy of " + keepId + " is on disk; run sync first"));
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    || !Scanner.fingerprint(file).equals(keep.content().digest())) {
                throw new EngineException(file.getFileName() + " no longer holds version " + keepId
                        + "; run sync so the edit is published, then resolve");
            }
            source = Optional.of(file);
            resolution = Operations.resolve(id, heads, publisher.nextDot(), keep.content(), keep.attributes());
        }
        RepositoryWriter.Entry entry = source.map(f -> RepositoryWriter.Entry.file(resolution, ByteSource.of(f)))
                .orElseGet(() -> RepositoryWriter.Entry.of(resolution));
        Publisher.Outcome published;
        if (reviewed.isPresent() && reviewed.get().copy().isPresent()) {
            var review = reviewed.get();
            Version other = review.sides().getLast().version();
            RepositoryPath copy = review.copy().orElseThrow();
            Path target = names.resolve(copy.value());
            Path artifact = artifactOf(path, other, projection).orElseThrow(ConflictReview::changed);
            ConflictReview.copyFile(ws, artifact, target, other);
            Version extra = Operations.create(
                    new VersionId(Identifier.random(RandomSource.secure()).encoded()),
                    copy,
                    resolution.dot(),
                    other.content(),
                    other.attributes());
            published =
                    publisher.publishEntries(List.of(entry, RepositoryWriter.Entry.file(extra, ByteSource.of(target))));
        } else {
            published = publisher.publishExplicit(entry);
        }
        if (!published.published()) {
            throw new EngineException("resolution could not be published now (" + published.state() + "); retry");
        }
        if (reviewed.isPresent()) {
            // A transfer can take long enough for an external editor to change even the losing copy.
            // Recheck the original heads against disk before cleaning up their artifacts.
            try {
                ConflictReview.inspect(ws, path, keep.id().value(), false, heads);
            } catch (EngineException | IOException e) {
                throw new EngineException(
                        "Choice published, but local files changed. Copies left on disk. Sync again.", e);
            }
        }
        settle(path, resolution, source, destination, projection);
        return new Outcome(path, resolution.id(), heads.size(), published.seq().orElseThrow());
    }

    /** Makes the folder match the resolution: kept copy at the path, other copies gone, mapping rows closed. */
    private void settle(
            RepositoryPath path, Version resolution, Optional<Path> source, Path destination, Projection projection)
            throws IOException {
        Path preimages = Config.stateDirectory(ws.root()).resolve("preimages");
        Files.createDirectories(preimages);
        if (source.isEmpty()) {
            if (Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)) {
                Files.copy(
                        destination,
                        preimages.resolve(Scanner.fingerprint(destination)),
                        StandardCopyOption.REPLACE_EXISTING);
                Files.delete(destination);
            }
        } else if (!source.get().equals(destination)) {
            if (Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)) {
                Files.copy(
                        destination,
                        preimages.resolve(Scanner.fingerprint(destination)),
                        StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(source.get(), destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        List<ConflictRepository.Row> rows = ws.state().reader().conflicts(path);
        for (ConflictRepository.Row row : rows) {
            if (row.state() == ConflictRepository.State.OPEN && row.artifactPath() != null) {
                Files.deleteIfExists(names.resolve(row.artifactPath()));
            }
        }
        long size = source.isPresent() ? Files.size(destination) : 0;
        long mtime = source.isPresent() ? Files.getLastModifiedTime(destination).toMillis() : 0;
        String digest =
                resolution.kind() == Kind.TOMBSTONE ? "" : resolution.content().digest();
        ws.state().transaction(tx -> {
            for (ConflictRepository.Row row : rows) {
                tx.conflicts().record(path, row.version(), null, ConflictRepository.State.RESOLVED);
            }
            tx.materialization().recordObserved(path, digest, size, mtime);
            return null;
        });
    }

    private Optional<Path> artifactOf(RepositoryPath path, Version keep, Projection projection) {
        Set<Version> group = projection.presented().stream()
                .filter(h -> h.members().contains(keep))
                .findFirst()
                .map(Projection.PresentedHead::members)
                .orElse(Set.of(keep));
        return ws.state().reader().conflicts(path).stream()
                .filter(r -> r.state() == ConflictRepository.State.OPEN
                        && r.artifactPath() != null
                        && group.stream().anyMatch(m -> m.id().equals(r.version())))
                .map(r -> names.resolve(r.artifactPath()))
                .findFirst();
    }

    private PathHistory history(RepositoryPath path) {
        PathHistory history = ws.state().reader().history(path);
        if (history.versions().isEmpty()) {
            throw new EngineException(path + " is not a known path");
        }
        return history;
    }
}
