package io.fginc.syncr.engine;

import io.fginc.syncr.filesystem.IgnoreRules;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.PathHistory;
import io.fginc.syncr.model.Projection;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.state.h2.Materialization;
import io.fginc.syncr.state.h2.StateReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * One directory of a synced folder as the user sees it: what is on disk
 * joined with what the repository presents there, each entry with its
 * synchronization state. Read-only, and without the root's lock: a sync
 * holds that one for as long as its upload lasts. The database answers
 * between two of its transactions, so an entry the sync is working on can
 * be one step behind; the next look corrects it. Nothing is hashed here:
 * the state comes from what the capture loop last observed, so a fresh edit
 * shows as modified once the loop saw it, not the instant it happened.
 */
public final class Browser {

    /** Where an entry stands between the disk and the repository. */
    public enum State {
        /** The local bytes are the presented version. */
        SYNCED,
        /** The local bytes changed since they were applied; the next publication carries them. */
        MODIFIED,
        /** Exists locally and has never been published. */
        LOCAL_ONLY,
        /** The repository presents a version that is not on disk yet, or a newer one than the disk holds. */
        PENDING,
        /** More than one version is presented: the user has to choose (conflicts section). */
        CONFLICT,
        /** A directory; directories carry no state of their own. */
        DIRECTORY
    }

    public record Entry(
            String name,
            RepositoryPath path,
            Kind kind,
            boolean local,
            long size,
            Optional<Long> mtime,
            State state,
            int versions) {}

    public record Listing(Optional<RepositoryPath> directory, boolean localDirectory, List<Entry> entries) {}

    private final Workspace ws;

    public Browser(Workspace ws) {
        this.ws = ws;
    }

    /** The entries of {@code directory} (empty for the root), directories first, then by name. */
    public Listing list(Optional<RepositoryPath> directory) {
        LocalNames places = LocalNames.load(ws);
        Path local = directory.map(d -> places.resolve(d.value())).orElse(ws.root());
        LocalPaths.check(ws.root(), local);
        IgnoreRules ignore;
        try {
            ignore = ws.ignoreRules();
        } catch (IOException e) {
            ignore = IgnoreRules.none();
        }
        String prefix = directory.map(d -> d.value() + "/").orElse("");
        Map<String, Optional<BasicFileAttributes>> onDisk = new TreeMap<>();
        boolean localDirectory = Files.isDirectory(local, LinkOption.NOFOLLOW_LINKS);
        if (localDirectory) {
            try (Stream<Path> children = Files.list(local)) {
                for (Path child : children.toList()) {
                    String name = places.repositoryName(
                            directory.map(RepositoryPath::value).orElse(""),
                            child.getFileName().toString());
                    if (directory.isEmpty() && name.startsWith(IgnoreRules.STATE_DIRECTORY)) {
                        continue;
                    }
                    BasicFileAttributes attributes;
                    try {
                        attributes = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    } catch (IOException e) {
                        continue;
                    }
                    if (!attributes.isDirectory() && !attributes.isRegularFile()) {
                        continue; // links and specials are never synchronized
                    }
                    if (ignore.ignores(prefix + name, attributes.isDirectory())) {
                        continue;
                    }
                    onDisk.put(name, Optional.of(attributes));
                }
            } catch (IOException e) {
                throw new EngineException("cannot list " + local + ": " + e.getMessage(), e);
            }
        }
        StateReader.Directory index = ws.state().reader().directory(prefix);
        Map<String, Optional<Version>> presented = new TreeMap<>();
        Map<String, PathHistory> histories = new TreeMap<>();
        index.histories().forEach((path, history) -> {
            String name = path.value().substring(prefix.length());
            histories.put(name, history);
            Projection projection = Projection.of(history.heads());
            presented.put(
                    name,
                    projection.isSettled()
                            ? projection.normalPath().map(Projection.PresentedHead::representative)
                            : Optional.of(projection.presented().getFirst().representative()));
        });
        List<Entry> out = new ArrayList<>();
        java.util.Set<String> names = new java.util.TreeSet<>(onDisk.keySet());
        names.addAll(presented.keySet());
        for (String name : names) {
            RepositoryPath path = new RepositoryPath(prefix + name);
            Optional<BasicFileAttributes> disk = onDisk.getOrDefault(name, Optional.empty());
            Optional<Version> head = presented.getOrDefault(name, Optional.empty());
            PathHistory history = histories.get(name);
            int versions = history == null ? 0 : history.versions().size();
            boolean settled = history == null || Projection.of(history.heads()).isSettled();
            if (disk.isPresent() && disk.get().isDirectory()) {
                out.add(new Entry(name, path, Kind.DIRECTORY, true, 0, Optional.empty(), State.DIRECTORY, versions));
                continue;
            }
            if (disk.isEmpty()) {
                if (head.isEmpty() || head.get().kind() == Kind.TOMBSTONE) {
                    continue; // gone here and gone there, or never here
                }
                Version v = head.get();
                out.add(new Entry(
                        name,
                        path,
                        v.kind(),
                        false,
                        v.kind() == Kind.FILE ? v.content().length() : 0,
                        Optional.empty(),
                        v.kind() == Kind.DIRECTORY ? State.DIRECTORY : settled ? State.PENDING : State.CONFLICT,
                        versions));
                continue;
            }
            BasicFileAttributes attributes = disk.get();
            State state;
            if (!settled) {
                state = State.CONFLICT;
            } else if (head.isEmpty() || head.get().kind() != Kind.FILE) {
                state = State.LOCAL_ONLY;
            } else {
                Optional<Materialization.Row> row =
                        Optional.ofNullable(index.materialized().get(path));
                if (row.isEmpty() || row.get().appliedVersion() == null) {
                    state = State.PENDING;
                } else if (row.get().isDirty()) {
                    state = State.MODIFIED;
                } else if (row.get().appliedVersion().equals(head.get().id())) {
                    state = State.SYNCED;
                } else {
                    state = State.PENDING;
                }
            }
            out.add(new Entry(
                    name,
                    path,
                    Kind.FILE,
                    true,
                    attributes.size(),
                    Optional.of(attributes.lastModifiedTime().toMillis()),
                    state,
                    versions));
        }
        out.sort(Comparator.comparing((Entry e) -> e.kind() != Kind.DIRECTORY).thenComparing(Entry::name));
        return new Listing(directory, localDirectory, out);
    }
}
