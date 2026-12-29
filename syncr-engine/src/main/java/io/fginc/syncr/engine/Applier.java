package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.filesystem.IgnoreRules;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.format.ObjectFetcher;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.PathHistory;
import io.fginc.syncr.model.Projection;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.state.h2.ApplyJournal;
import io.fginc.syncr.state.h2.ConflictRepository;
import io.fginc.syncr.state.h2.Materialization;
import io.fginc.syncr.state.h2.StateReader;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Applies indexed versions to the live root: STATE-MACHINES.md section 2,
 * the path machine. For every path whose presented head differs from what
 * is materialized: PLANNED (journal row) → STAGED (bytes rebuilt and
 * verified in {@code .syncr/stage}) → CHECKED (the destination still holds
 * the expected predecessor) → REPLACING (whatever is at the path is renamed
 * aside, the new bytes take the free name, and the displaced bytes are
 * verified again; see {@link Displacement} and {@link FileInstaller})
 * → MATERIALIZED (applied and observed state recorded). A destination that changed under us is LOCAL_CHANGED: the edit
 * stays at the path and the next publication captures it as a sibling of the
 * remote version.
 *
 * <p>Nothing is ever written to the destination before its bytes are fully
 * verified elsewhere, so a staging failure, disk full or a permission error
 * cannot erase the prior version. {@link #resume()} inspects unfinished
 * journal rows after a crash and finishes or re-plans them.
 */
public final class Applier {

    /** Crash points named after the transition they precede. */
    public interface Hooks {
        Hooks NONE = point -> {};

        void at(String point);
    }

    /** {@code changes} names what other devices did; this device's own versions coming round again are not news. */
    public record Report(
            int applied,
            int deleted,
            int directories,
            int localChanges,
            List<String> notes,
            List<EventLog.Change> changes,
            int deferredPaths) {
        public Report(int applied, int deleted, int directories, int localChanges, List<String> notes) {
            this(applied, deleted, directories, localChanges, notes, List.of(), 0);
        }
    }

    // Count only work outside the durable apply journal. Informational notes
    // about intentional exclusions or successful conflict copies are not failures.
    private int deferredPaths;
    private final Workspace ws;
    private final Hooks hooks;

    /** Notes on paths retried next time and on edits kept away from their path, reported at the end of the pass. */
    private final List<String> deferred = new ArrayList<>();

    private final List<EventLog.Change> changes = new ArrayList<>();

    /**
     * Objects already read by this pass. A folder's files are materialised one after another and
     * a packed object holds many of them, so the same object is asked for repeatedly; an instance
     * lives exactly as long as the pass that built it.
     */
    private final ObjectFetcher fetcher;

    private final NamingRule naming;
    /** Where paths are on disk; loaded at the start of every pass, by {@link #resume()}. */
    private LocalNames names;

    public Applier(Workspace ws, Hooks hooks) {
        this(ws, hooks, NamingRule.of(Config.stateDirectory(ws.root())));
    }

    /** {@code naming} stands for the volume holding the root. */
    Applier(Workspace ws, Hooks hooks, NamingRule naming) {
        this.ws = ws;
        this.hooks = hooks;
        this.naming = naming;
        this.fetcher = ws.downloads()
                .forApply(new CachedFetcher(ws.fetcher(), ws.config().size()));
    }

    public Applier(Workspace ws) {
        this(ws, Hooks.NONE);
    }

    private Path stageDir() {
        return Config.stateDirectory(ws.root()).resolve("stage");
    }

    /** Finishes interrupted work, then brings every path to its presented head. */
    @SuppressWarnings("try")
    public Report apply() throws IOException {
        try (var task = ws.activity.unknown("local", "Applying")) {
            return applyPending();
        } finally {
            ws.downloads().clear();
        }
    }

    private Report sendOnly() throws IOException {
        int pending = SyncPolicy.incoming(ws).actions.size();
        return new Report(
                0,
                0,
                0,
                0,
                pending == 0 ? List.of() : List.of("Send-only: incoming changes stay in history."),
                List.of(),
                pending);
    }

    private Report applyPending() throws IOException {
        if (!ws.policy().receives()) return sendOnly();
        IgnoreRules rules = ws.ignoreRules();
        deferredPaths = 0;
        Report resumed = resume();
        names.forgetLost();
        var index = ws.state().reader().projection();
        Map<RepositoryPath, Version> presented = Indexer.presented(index.histories());
        var held = ws.bulkReview().incoming(index, presented, rules, false);
        if (held.isPresent()) {
            if (held.get().fresh()) PeerProgress.invalidate(ws);
            changes.addAll(held.get().notification());
            var blocked = new ArrayList<>(resumed.notes());
            blocked.addFirst(held.get().note());
            return new Report(
                    resumed.applied(),
                    resumed.deleted(),
                    resumed.directories(),
                    0,
                    blocked,
                    List.copyOf(changes),
                    held.get().count());
        }
        int applied = resumed.applied();
        int deleted = resumed.deleted();
        int directories = resumed.directories();
        int localChanges = resumed.localChanges();
        List<String> notes = new ArrayList<>(resumed.notes());
        // Paths in history: presented heads to install, and gone paths to remove.
        DestinationPlan plan = DestinationPlan.of(presented, naming);
        if (!plan.names().isEmpty()) {
            names.vacate(plan, rules, ws.state().reader().appliedVersions(), notes::add);
        }
        Tally tally = new Tally();
        // Recovery already tried these destinations. Preserve a single owner of each
        // pending install while still letting applyPath reconcile conflict copies.
        for (var entry : ws.state().reader().unfinishedApplies()) {
            tally.pending.add(entry.path());
        }
        tally.applied = applied;
        tally.deleted = deleted;
        tally.directories = directories;
        tally.localChanges = localChanges;
        int excluded = 0;
        for (RepositoryPath path : index.histories().keySet()) {
            Version head = presented.get(path);
            if (awaitsWork(path, head, index) && excluded(rules, path, trackedKind(path, head, index))) {
                excluded++; // the applied version stays recorded, so this resumes from it once no rule covers the path
                continue;
            }
            Optional<String> obstacle = obstacle(path, index, presented, plan);
            if (obstacle.isPresent()) {
                if (!excluded(rules, path, trackedKind(path, head, index))) {
                    tally.localChanges++;
                    deferredPaths++;
                    notes.add(path + ": " + obstacle.get());
                }
                continue;
            }
            boolean group = head != null
                    && head.kind() == Kind.FILE
                    && head.content().length() <= FileInstaller.SMALL_FILE_BYTES
                    && index.histories().get(path).heads().size() == 1
                    && !index.conflicts().containsKey(path);
            // Preserve namespace order: a pending file must be visible to its descendants.
            if (!group || !tally.canAppend(path)) flush(tally, index, notes);
            applyPath(path, index, presented, tally, notes, group);
        }
        flush(tally, index, notes);
        if (excluded > 0) {
            notes.add(excluded + " excluded paths differ from the repository; " + IgnoreRules.FILE_NAME
                    + " keeps them as they are here");
        }
        names.settle(plan, rules, presented, notes::add);
        applied = tally.applied;
        deleted = tally.deleted;
        directories = tally.directories;
        localChanges = tally.localChanges;
        notes.addAll(deferred);
        deferred.clear();
        if (ws.retainedStore().isPresent()) new PeerProgress(ws).reconcile();
        ws.bulkReview().finish(BulkReview.Direction.INCOMING);
        return new Report(applied, deleted, directories, localChanges, notes, List.copyOf(changes), deferredPaths);
    }

    /** The kind {@code path} is known by here: its presented head, or what was last applied when it is gone. */
    static Kind trackedKind(RepositoryPath path, Version head, StateReader.Projection index) {
        return head != null
                ? head.kind()
                : appliedVersion(path, index).map(Version::kind).orElse(Kind.TOMBSTONE);
    }

    private static Optional<Version> appliedVersion(RepositoryPath path, StateReader.Projection index) {
        return Optional.ofNullable(index.materialized().get(path))
                .map(Materialization.Row::appliedVersion)
                .flatMap(id -> index.histories().get(path).version(id));
    }

    /** False when a pass has nothing to install, remove or copy at {@code path}. */
    private static boolean awaitsWork(RepositoryPath path, Version head, StateReader.Projection index) {
        Optional<Version> applied = appliedVersion(path, index);
        boolean current = head == null
                ? applied.map(v -> v.kind() == Kind.TOMBSTONE).orElse(true)
                : applied.map(v -> v.id().equals(head.id())).orElse(false);
        return !current || index.histories().get(path).heads().size() > 1;
    }

    /** NS-12 for incoming versions: asks the rules about the tracked path and about whatever stands there now. */
    private boolean excluded(IgnoreRules rules, RepositoryPath path, Kind tracked) {
        return rules.excludes(path.value(), tracked == Kind.DIRECTORY)
                || rules.excludes(
                        path.value(), Files.isDirectory(names.resolve(path.value()), LinkOption.NOFOLLOW_LINKS));
    }

    /** Why nothing can be installed or removed for {@code path} in this pass, when its place is not its own. */
    private Optional<String> obstacle(
            RepositoryPath path,
            StateReader.Projection index,
            Map<RepositoryPath, Version> presented,
            DestinationPlan plan)
            throws IOException {
        Version head = presented.get(path);
        if (head != null && names.waiting(path.value(), plan)) {
            return Optional.of("not installed yet; "
                    + plan.impossible()
                            .getOrDefault(path.value(), "this volume gives it, or its directory, a sibling's name"));
        }
        return awaitsWork(path, head, index) && names.foreign(path.value())
                ? Optional.of("a local name that this volume does not tell apart holds its place; both kept")
                : Optional.empty();
    }

    /** Counters and pending siblings of one apply pass. */
    private static final class Tally {
        int applied;
        int deleted;
        int directories;
        int localChanges;
        final Set<RepositoryPath> pending = new HashSet<>();
        final List<FileInstaller.Target> files = new ArrayList<>();

        boolean canAppend(RepositoryPath path) {
            if (files.isEmpty()) return true;
            String first = files.getFirst().head().path().value();
            int slash = first.lastIndexOf('/');
            return files.size() < FileInstaller.MAX_FILES
                    && slash == path.value().lastIndexOf('/')
                    && first.regionMatches(0, path.value(), 0, slash + 1);
        }
    }

    /** {@code before} is the digest that was at the path, or nothing. */
    private void changed(Version head, String before) {
        if (head.dot().actor().equals(ws.actorId())) return;
        EventLog.Type type;
        if (head.kind() == Kind.TOMBSTONE) type = EventLog.Type.FILE_DELETED;
        else if (head.kind() == Kind.DIRECTORY) type = EventLog.Type.FOLDER_ADDED;
        else if (before == null || before.isEmpty()) type = EventLog.Type.FILE_ADDED;
        else if (before.equals(head.content().digest())) return; // only its date moved
        else type = EventLog.Type.FILE_CHANGED;
        changes.add(new EventLog.Change(type, head.path().value()));
    }

    private FileInstaller installer() {
        return new FileInstaller(ws, names, fetcher, hooks, deferred);
    }

    private void flush(Tally tally, StateReader.Projection index, List<String> notes) throws IOException {
        if (tally.files.isEmpty()) return;
        for (var result : installer().install(tally.files)) {
            Version head = result.head();
            switch (result.state()) {
                case MATERIALIZED -> {
                    tally.applied++;
                    tally.files.stream()
                            .filter(t -> t.head().id().equals(head.id()))
                            .findFirst()
                            .ifPresent(t -> changed(head, t.expected()));
                    noteCollapsedTimestamp(head.path(), index, head, notes);
                }
                case LOCAL_CHANGED -> {
                    tally.localChanges++;
                    notes.add(head.path() + ": changed locally while a remote version arrived; kept as a sibling");
                }
                default -> {}
            }
        }
        tally.files.clear();
    }

    /** Copies for concurrent versions first, then the presented head, then stale copies go. */
    private void applyPath(
            RepositoryPath path,
            StateReader.Projection index,
            Map<RepositoryPath, Version> presented,
            Tally tally,
            List<String> notes,
            boolean group)
            throws IOException {
        names.resolve(path.value());
        materializeConflicts(path, index, notes);
        try {
            if (!tally.pending.contains(path)) installPresented(path, index, presented, tally, notes);
            if (!group) flush(tally, index, notes);
        } finally {
            // Only copies open before this pass can be stale. Reload those rows after possible renames.
            if (index.conflicts().containsKey(path)) retireCopies(path, index, notes);
        }
    }

    private void installPresented(
            RepositoryPath path,
            StateReader.Projection index,
            Map<RepositoryPath, Version> presented,
            Tally tally,
            List<String> notes)
            throws IOException {
        Optional<Materialization.Row> row =
                Optional.ofNullable(index.materialized().get(path));
        VersionId appliedId = row.map(Materialization.Row::appliedVersion).orElse(null);
        Version head = presented.get(path);
        if (head == null) {
            if (appliedId == null
                    || index.histories()
                            .get(path)
                            .version(appliedId)
                            .map(v -> v.kind() == Kind.TOMBSTONE)
                            .orElse(false)) {
                return;
            }
            Version tombstone = index.histories().get(path).heads().iterator().next();
            switch (remove(path, tombstone, row.get())) {
                case MATERIALIZED -> tally.deleted++;
                case LOCAL_CHANGED -> {
                    tally.localChanges++;
                    notes.add(path + ": deleted remotely but changed locally; kept");
                }
                default -> {}
            }
            return;
        }
        if (head.id().equals(appliedId)) {
            return;
        }
        if (head.kind() == Kind.DIRECTORY) {
            if (Files.isRegularFile(names.resolve(path.value()), LinkOption.NOFOLLOW_LINKS)) {
                tally.localChanges++;
                deferredPaths++;
                notes.add(path + ": a directory version arrived where a local file is; both kept (NS-04)");
                return;
            }
            Files.createDirectories(names.resolve(path.value()));
            ws.state().transaction(tx -> {
                tx.materialization().recordApplied(path, head.id(), "");
                return null;
            });
            tally.directories++;
            changed(head, "");
            return;
        }
        FileManifest manifest = new Indexer(ws).manifest(head).orElse(null);
        if (manifest == null) {
            deferredPaths++;
            notes.add(path + ": the content of this version is no longer kept");
            return;
        }
        if (aParentIsAFile(path)) {
            tally.localChanges++;
            deferredPaths++;
            notes.add(path + ": a local file stands where a directory is needed; both kept (NS-04)");
            return;
        }
        String expected = row.map(Materialization.Row::appliedDigest)
                .filter(d -> !d.isEmpty())
                .orElse(null);
        tally.files.add(new FileInstaller.Target(head, manifest, expected));
    }

    /**
     * Says when a path took its timestamp from a sibling rather than from the
     * bytes it already held. Equal content on two devices is one head (ADR-005)
     * and the representative's mtime is the one shown, so on the device that did
     * not write the representative the file keeps its contents but changes its
     * date. That is worth a line: the alternative is a modification time moving
     * on its own with nothing to explain it.
     */
    private void noteCollapsedTimestamp(
            RepositoryPath path, StateReader.Projection index, Version head, List<String> notes) {
        PathHistory history = index.histories().get(path);
        if (history == null) {
            return;
        }
        Projection.of(history.heads()).normalPath().stream()
                .filter(group -> group.representative().id().equals(head.id()))
                .filter(Projection.PresentedHead::collapsedDifferingTimestamps)
                .findFirst()
                .ifPresent(group -> notes.add(
                        path + ": identical content on " + group.members().size()
                                + " devices; kept the timestamp of version "
                                + group.representative().id().value()));
    }

    /**
     * Every concurrent state that is not presented at the path gets a copy
     * beside it, {@code <name>.syncr-conflict-<version-id>} named after the
     * group's representative (the lowest id, the same on every client), and a
     * mapping row so an edit of the copy descends from its group (NS-10).
     * When a lower id joins an equal-state group the copy is renamed.
     * Tombstone siblings need no copy. Copies of superseded versions are
     * removed, unless edited and not yet published; the copy of the state now
     * at the path goes once the path really holds it.
     */
    private void materializeConflicts(RepositoryPath path, StateReader.Projection index, List<String> notes)
            throws IOException {
        PathHistory history = index.histories().get(path);
        Projection projection = Projection.of(history.heads());
        List<ConflictRepository.Row> rows = index.conflicts().getOrDefault(path, List.of());
        Set<VersionId> live = new HashSet<>();
        boolean fresh = false;
        for (Projection.PresentedHead group : projection.conflicts()) {
            Version rep = group.representative();
            Set<VersionId> members = new HashSet<>();
            group.members().forEach(m -> members.add(m.id()));
            live.addAll(members);
            List<ConflictRepository.Row> existing = rows.stream()
                    .filter(r -> r.state() == ConflictRepository.State.OPEN && members.contains(r.version()))
                    .toList();
            if (rep.kind() == Kind.TOMBSTONE) {
                if (existing.isEmpty()) {
                    recordConflict(path, rep.id(), null);
                    fresh = true;
                }
                continue;
            }
            String artifactPath = path.value() + ".syncr-conflict-" + rep.id().value();
            Path file = names.resolve(artifactPath);
            Optional<ConflictRepository.Row> onDisk = existing.stream()
                    .filter(r -> r.artifactPath() != null
                            && Files.exists(names.resolve(r.artifactPath()), LinkOption.NOFOLLOW_LINKS))
                    .findFirst();
            // A matching filename alone never makes an existing file ours. In particular,
            // do not overwrite a user's bytes when rebuilding a lost conflict mapping.
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)
                    && onDisk.stream().noneMatch(r -> artifactPath.equals(r.artifactPath()))) {
                deferredPaths++;
                notes.add(artifactPath + ": reserved conflict name already occupied; rename it to keep both files");
                continue;
            }
            if (onDisk.isPresent()) {
                if (!onDisk.get().artifactPath().equals(artifactPath)) {
                    Files.move(
                            names.resolve(onDisk.get().artifactPath()),
                            file,
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                    VersionId old = onDisk.get().version();
                    ws.state().transaction(tx -> {
                        tx.conflicts().record(path, old, null, ConflictRepository.State.RESOLVED);
                        tx.conflicts().record(path, rep.id(), artifactPath, ConflictRepository.State.OPEN);
                        return null;
                    });
                }
                continue; // already on disk; a local edit of it is captured by the next publication
            }
            if (rep.kind() == Kind.DIRECTORY) {
                Files.createDirectories(file);
                recordConflict(path, rep.id(), artifactPath);
                fresh = true;
                continue;
            }
            FileManifest manifest = new Indexer(ws).manifest(rep).orElse(null);
            if (manifest == null) {
                deferredPaths++;
                notes.add(path + ": the content of concurrent version " + rep.id() + " is no longer kept");
                continue;
            }
            Files.createDirectories(stageDir());
            Path staged = stageDir().resolve("conflict-" + rep.id().value());
            try (OutputStream out = Files.newOutputStream(staged)) {
                ws.reader().restore(fetcher, manifest, out);
            } catch (FormatException | StorageException e) {
                Files.deleteIfExists(staged);
                if (e instanceof StorageException se && !se.kind().isTransient()) {
                    throw e;
                }
                deferredPaths++;
                notes.add(artifactPath + ": objects not readable yet (" + e.getMessage() + "); will retry");
                continue;
            } catch (IOException e) {
                Files.deleteIfExists(staged);
                throw e;
            }
            Files.createDirectories(file.getParent());
            LocalPaths.check(ws.root(), file);
            Files.move(staged, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            applyAttributes(file, rep);
            recordConflict(path, rep.id(), artifactPath);
            fresh = true;
            notes.add(path + ": concurrent version kept as " + artifactPath);
        }
        // A plain deletion has a row as well, but leaves nothing to decide.
        if (fresh && !projection.isSettled()) {
            changes.add(new EventLog.Change(EventLog.Type.CONFLICT, path.value()));
        }
    }

    /** Rows whose version no longer needs a copy are closed and the copies removed (see {@link #materializeConflicts}). */
    private void retireCopies(RepositoryPath path, StateReader.Projection index, List<String> notes)
            throws IOException {
        PathHistory history = index.histories().get(path);
        Projection projection = Projection.of(history.heads());
        List<ConflictRepository.Row> rows = ws.state().reader().conflicts(path);
        Set<VersionId> headIds = new HashSet<>();
        history.heads().forEach(h -> headIds.add(h.id()));
        Set<VersionId> live = new HashSet<>();
        projection.conflicts().forEach(g -> g.members().forEach(m -> live.add(m.id())));
        for (ConflictRepository.Row row : rows) {
            if (row.state() != ConflictRepository.State.OPEN || live.contains(row.version())) {
                continue;
            }
            if (row.artifactPath() != null) {
                Path file = names.resolve(row.artifactPath());
                Optional<Version> version = history.version(row.version());
                boolean fileVersion = version.isPresent() && version.get().kind() == Kind.FILE;
                if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && fileVersion) {
                    String digest = version.get().content().digest();
                    if (!Scanner.fingerprint(file).equals(digest)) {
                        notes.add(row.artifactPath() + ": edited locally; kept until published");
                        continue;
                    }
                    if (headIds.contains(row.version())) {
                        // Now the state at the path: the copy goes once the path holds those bytes.
                        Path destination = names.resolve(path.value());
                        if (!Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)
                                || !Scanner.fingerprint(destination).equals(digest)) {
                            continue;
                        }
                    }
                }
                if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
                    try (var children = Files.list(file)) {
                        if (children.findAny().isEmpty()) {
                            Files.delete(file);
                        }
                    }
                } else {
                    Files.deleteIfExists(file);
                }
            }
            ws.state().transaction(tx -> {
                tx.conflicts().record(path, row.version(), null, ConflictRepository.State.RESOLVED);
                return null;
            });
        }
    }

    private boolean aParentIsAFile(RepositoryPath path) {
        Path parent = names.resolve(path.value()).getParent();
        while (parent != null && !parent.equals(ws.root())) {
            if (Files.isRegularFile(parent, LinkOption.NOFOLLOW_LINKS)) {
                return true;
            }
            parent = parent.getParent();
        }
        return false;
    }

    private void recordConflict(RepositoryPath path, VersionId version, String artifactPath) {
        ws.state().transaction(tx -> {
            tx.conflicts().record(path, version, artifactPath, ConflictRepository.State.OPEN);
            return null;
        });
    }

    /** A remote tombstone: the file goes to the preimage area only if it still holds the applied bytes. */
    private ApplyJournal.State remove(RepositoryPath path, Version tombstone, Materialization.Row row)
            throws IOException {
        Path destination = names.resolve(path.value());
        ApplyJournal.Entry entry = ws.state().transaction(tx -> {
            if (ws.retainedStore().isPresent()) PeerProgress.invalidate(tx);
            return tx.journal().plan(path, tombstone.id(), row.appliedDigest());
        });
        hooks.at("after-plan");
        entry = advance(entry.id(), ApplyJournal.State.STAGED, null);
        if (!removable(destination, row.appliedDigest())) {
            return advance(entry.id(), ApplyJournal.State.LOCAL_CHANGED, null).state();
        }
        entry = advance(entry.id(), ApplyJournal.State.CHECKED, null);
        entry = advance(entry.id(), ApplyJournal.State.REPLACING, null);
        hooks.at("before-replace");
        return finishRemoval(entry, tombstone, destination);
    }

    /** From REPLACING: displaces the destination, and settles on what was really there. */
    private ApplyJournal.State finishRemoval(ApplyJournal.Entry entry, Version tombstone, Path destination)
            throws IOException {
        String expected = entry.expectedPredecessorDigest();
        LocalPaths.check(ws.root(), destination);
        boolean removed = removable(destination, expected);
        if (removed) {
            hooks.at("before-displace");
            Displacement displaced = new Displacement(ws, entry.id(), destination);
            if (displaced.take()) {
                hooks.at("after-displace");
                try {
                    removed = displaced.release(expected);
                    if (!removed) {
                        displaced
                                .settle(expected)
                                .ifPresent(kept -> deferred.add(
                                        Displacement.keptNote(entry.path().value(), kept)));
                    }
                } catch (IOException | EngineException e) {
                    displaced.settleAfter(e, expected);
                    throw e;
                }
                hooks.at("after-settle");
            }
        }
        if (!removed || Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            return advance(entry.id(), ApplyJournal.State.LOCAL_CHANGED, null).state();
        }
        recordRemoved(entry, tombstone);
        return ApplyJournal.State.MATERIALIZED;
    }

    private void recordRemoved(ApplyJournal.Entry entry, Version tombstone) {
        ws.state().transaction(tx -> {
            tx.journal().advance(entry.id(), ApplyJournal.State.MATERIALIZED, null);
            tx.materialization().recordApplied(entry.path(), tombstone.id(), "");
            tx.materialization().recordObserved(entry.path(), "", 0, 0);
            return null;
        });
        changed(tombstone, "");
    }

    /** A tombstone may remove nothing, an empty directory, or a file with exactly the applied bytes. */
    private static boolean removable(Path destination, String expected) throws IOException {
        if (Files.isDirectory(destination, LinkOption.NOFOLLOW_LINKS)) {
            try (var children = Files.list(destination)) {
                return children.findAny().isEmpty();
            }
        }
        return !Files.exists(destination, LinkOption.NOFOLLOW_LINKS) || destinationMatches(destination, expected);
    }

    /** After a crash: every journal row not MATERIALIZED or LOCAL_CHANGED is inspected against the destination. */
    public Report resume() throws IOException {
        if (!ws.policy().receives()) return sendOnly();
        changes.clear();
        names = LocalNames.load(ws, hooks);
        names.confirm();
        int applied = 0;
        int deleted = 0;
        int localChanges = 0;
        List<String> notes =
                new ArrayList<>(Displacement.recover(ws, names)); // excluded paths too: their bytes go back
        IgnoreRules rules = ws.ignoreRules();
        List<ApplyJournal.Entry> unfinished = ws.state().reader().unfinishedApplies();
        Map<RepositoryPath, Version> current = unfinished.isEmpty()
                ? Map.of()
                : Indexer.presented(ws.state().reader().projection().histories());
        // Older clients could leave many PLANNED rows behind a single failed download.
        // Prefer an installation that progressed further: it may already have moved bytes.
        Set<VersionId> owned = new HashSet<>();
        for (var entry : unfinished) {
            if (entry.state() != ApplyJournal.State.PLANNED) owned.add(entry.target());
        }
        for (ApplyJournal.Entry entry : unfinished) {
            Optional<Version> target = ws.state().reader().version(entry.target());
            if (target.isEmpty()) {
                notes.add(entry.path() + ": journal names an unknown version; left for review");
                continue;
            }
            Version head = target.get();
            Path destination = names.resolve(entry.path().value());
            boolean excluded = excluded(rules, entry.path(), head.kind());
            if (names.foreign(entry.path().value())) {
                advanceFromAny(entry, ApplyJournal.State.LOCAL_CHANGED);
                localChanges++;
                continue;
            }
            if (head.kind() == Kind.FILE) {
                // A crash during staging can leave bytes before the batch records STAGED.
                Files.deleteIfExists(stageDir().resolve(entry.id() + ".stage"));
                // PLANNED has not touched the live destination. A newer head can safely
                // supersede it even when the previous version is permanently unavailable.
                Version presented = current.get(entry.path());
                if (entry.state() == ApplyJournal.State.PLANNED
                        && (presented == null
                                || !presented.id().equals(entry.target())
                                || !owned.add(entry.target()))) {
                    ws.state().transaction(tx -> {
                        tx.journal().discardPlan(entry.id());
                        return null;
                    });
                    continue;
                }
            }
            if (head.kind() == Kind.TOMBSTONE) {
                if (!Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                    recordRemoved(entry, head);
                    deleted++;
                } else if (!excluded && entry.state() == ApplyJournal.State.REPLACING) {
                    switch (finishRemoval(entry, head, destination)) {
                        case MATERIALIZED -> deleted++;
                        default -> localChanges++;
                    }
                } else {
                    advanceFromAny(entry, ApplyJournal.State.LOCAL_CHANGED);
                    localChanges++;
                }
                continue;
            }
            String targetDigest = head.content().digest();
            if (Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)
                    && destinationMatches(destination, targetDigest)) {
                // The replacement happened; only the bookkeeping was lost.
                ApplyJournal.Entry replacing = entry.state() == ApplyJournal.State.REPLACING
                        ? entry
                        : advanceFromAny(entry, ApplyJournal.State.REPLACING);
                switch (installer().finish(replacing, head, destination)) {
                    case MATERIALIZED -> {
                        applied++;
                        changed(head, entry.expectedPredecessorDigest());
                    }
                    default -> localChanges++;
                }
            } else if (!excluded && destinationMatches(destination, entry.expectedPredecessorDigest())) {
                // Nothing replaced yet and the predecessor is intact: run the whole path again from PLANNED.
                ApplyJournal.Entry planned = advanceFromAny(entry, ApplyJournal.State.PLANNED);
                FileManifest manifest = new Indexer(ws).manifest(head).orElse(null);
                if (manifest == null) {
                    notes.add(entry.path() + ": manifest missing on resume");
                    continue;
                }
                switch (installer().retry(planned, head, manifest)) {
                    case MATERIALIZED -> {
                        applied++;
                        changed(head, entry.expectedPredecessorDigest());
                    }
                    case LOCAL_CHANGED -> localChanges++;
                    default -> {}
                }
            } else {
                advanceFromAny(entry, ApplyJournal.State.LOCAL_CHANGED);
                localChanges++;
                notes.add(entry.path() + ": changed while an apply was interrupted; kept");
            }
        }
        notes.addAll(deferred);
        deferred.clear();
        return new Report(applied, deleted, 0, localChanges, notes, List.copyOf(changes), deferredPaths);
    }

    private ApplyJournal.Entry advance(long id, ApplyJournal.State next, String staged) {
        return ws.state().transaction(tx -> {
            if (ws.retainedStore().isPresent()
                    && (next == ApplyJournal.State.PLANNED || next == ApplyJournal.State.LOCAL_CHANGED)) {
                PeerProgress.invalidate(tx);
            }
            return tx.journal().advance(id, next, staged);
        });
    }

    /** Walks the allowed transitions to reach {@code next} from wherever the entry is. */
    private ApplyJournal.Entry advanceFromAny(ApplyJournal.Entry entry, ApplyJournal.State next) {
        ApplyJournal.Entry current = entry;
        List<ApplyJournal.State> order = List.of(
                ApplyJournal.State.PLANNED,
                ApplyJournal.State.STAGED,
                ApplyJournal.State.CHECKED,
                ApplyJournal.State.REPLACING);
        if (next == ApplyJournal.State.LOCAL_CHANGED) {
            if (current.state() == ApplyJournal.State.PLANNED) {
                current = advance(current.id(), ApplyJournal.State.STAGED, null);
            }
            return current.state() == ApplyJournal.State.LOCAL_CHANGED
                    ? current
                    : advance(current.id(), ApplyJournal.State.LOCAL_CHANGED, null);
        }
        if (next == ApplyJournal.State.PLANNED) {
            if (current.state() == ApplyJournal.State.PLANNED) {
                return current;
            }
            if (current.state() != ApplyJournal.State.LOCAL_CHANGED) {
                current = advanceFromAny(current, ApplyJournal.State.LOCAL_CHANGED);
            }
            return advance(current.id(), ApplyJournal.State.PLANNED, null);
        }
        int from = order.indexOf(current.state());
        int to = order.indexOf(next);
        for (int i = from + 1; i <= to; i++) {
            current = advance(current.id(), order.get(i), current.stagedPath());
        }
        return current;
    }

    /** True when the destination is absent and no predecessor is expected, or holds exactly the expected bytes. */
    static boolean destinationMatches(Path destination, String expectedDigest) throws IOException {
        boolean exists = Files.exists(destination, LinkOption.NOFOLLOW_LINKS);
        if (expectedDigest == null || expectedDigest.isEmpty()) {
            return !exists;
        }
        if (!Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        return Scanner.fingerprint(destination).equals(expectedDigest);
    }

    static void applyAttributes(Path target, Version v) throws IOException {
        String mtime = v.attributes().entries().get("mtime");
        if (mtime != null) {
            Files.setLastModifiedTime(target, FileTime.fromMillis(Long.parseLong(mtime)));
        }
        if ("true".equals(v.attributes().entries().get("executable"))
                && target.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Set<PosixFilePermission> perms = new HashSet<>(Files.getPosixFilePermissions(target));
            perms.add(PosixFilePermission.OWNER_EXECUTE);
            Files.setPosixFilePermissions(target, perms);
        }
    }

    static String digestOf(Path file) throws IOException {
        return Sha256.hex(Sha256.of(Files.readAllBytes(file)));
    }
}
