package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectKind;
import io.fginc.syncr.filesystem.IgnoreRules;
import io.fginc.syncr.filesystem.ScanResult;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.format.ByteSource;
import io.fginc.syncr.format.DataPacker;
import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.format.ManifestEntry;
import io.fginc.syncr.format.ObjectFetcher;
import io.fginc.syncr.format.ObjectRef;
import io.fginc.syncr.format.RepositoryWriter;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.Attributes;
import io.fginc.syncr.model.Content;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.Operations;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.state.h2.ConflictRepository;
import io.fginc.syncr.state.h2.Materialization;
import io.fginc.syncr.state.h2.Outbox;
import io.fginc.syncr.state.h2.Tx;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The publication state machine of STATE-MACHINES.md section 1, single
 * client. {@link #publish()} captures the root, reserves a sequence with the
 * intent, freezes ciphertext in the spool, uploads objects, verifies them by
 * readback, uploads the commit root last, and marks the versions published
 * and materialized in one transaction. {@link #resume()} finishes whatever a
 * crash interrupted, from the state the database recorded.
 *
 * <p>A commit holds one operation per path. When a path and its conflict
 * copies were edited together, one call publishes several commits in a row:
 * the first carries everything but the further edits of those paths.
 *
 * <p>{@link Hooks#at(String)} is called at every durable boundary so tests
 * can kill the process there.
 */
public final class Publisher {

    /** Crash points, named after the transition they precede. */
    public interface Hooks {
        Hooks NONE = point -> {};

        void at(String point);
    }

    /**
     * What a publish run did. {@code notes} explain skipped work; {@code unstable}
     * names files that changed while being captured and must be retried. {@code changes} names what
     * the user did to the folder; it comes once, with the run that captured it, even when the store
     * could not be reached and a later run delivers it. {@code seq} is the last commit of a run
     * that needed several; the counts cover all of them.
     */
    public record Outcome(
            Optional<Long> seq,
            int files,
            int directories,
            int tombstones,
            String state,
            List<String> notes,
            List<String> unstable,
            List<EventLog.Change> changes) {
        public Outcome(Optional<Long> seq, int files, int directories, int tombstones, String state) {
            this(seq, files, directories, tombstones, state, List.of(), List.of());
        }

        public Outcome(
                Optional<Long> seq,
                int files,
                int directories,
                int tombstones,
                String state,
                List<String> notes,
                List<String> unstable) {
            this(seq, files, directories, tombstones, state, notes, unstable, List.of());
        }

        public boolean published() {
            return "PUBLISHED".equals(state) || "LOCAL_COMMITTED".equals(state);
        }

        /** This run followed by {@code next}, whose state is where the two of them ended. */
        private Outcome then(Outcome next) {
            return new Outcome(
                    next.seq().or(this::seq),
                    files + next.files(),
                    directories + next.directories(),
                    tombstones + next.tombstones(),
                    next.state(),
                    joined(notes, next.notes()),
                    joined(unstable, next.unstable()),
                    joined(changes, next.changes()));
        }

        /** Nothing more to publish after this run, but what the capture that found so has to say is kept. */
        private Outcome quiet(Captured rest) {
            return new Outcome(seq, 0, 0, 0, state, rest.notes(), rest.unstable());
        }

        private static <T> List<T> joined(List<T> first, List<T> second) {
            return java.util.stream.Stream.concat(first.stream(), second.stream())
                    .toList();
        }
    }

    private final Workspace ws;
    private final Hooks hooks;
    /** Written from several threads while objects are moved in parallel. */
    private final List<String> providerNotes = java.util.Collections.synchronizedList(new ArrayList<>());

    private boolean checkFence = true;

    /** Where paths are on disk; replaced by every capture. */
    private LocalNames names;

    public Publisher(Workspace ws, Hooks hooks) {
        this.ws = ws;
        this.hooks = hooks;
    }

    /** Test seam: behaves like a client that never learned about membership epochs. */
    Publisher ignoringFence() {
        checkFence = false;
        return this;
    }

    /**
     * Before anything is reserved: a store that moved to a later epoch than
     * this workspace holds keys for is not written to (SYN-027). The check
     * is one listing; a provider failure surfaces as the usual upload failure.
     */
    private Optional<Outcome> fenced() {
        if (!ws.policy().sends()) return Optional.of(new Outcome(Optional.empty(), 0, 0, 0, "RECEIVE_ONLY"));
        if (ws.retainedStore().isPresent() && !new PeerProgress(ws).baselineReady()) {
            return Optional.of(new Outcome(
                    Optional.empty(),
                    0,
                    0,
                    0,
                    "PEER_BASELINE_PENDING",
                    List.of("the peer baseline must validate and index before local publication"),
                    List.of()));
        }
        if (!checkFence) {
            return Optional.empty();
        }
        return new Members(ws)
                .refreshFence()
                .or(ws::writeRefusal)
                .map(reason -> new Outcome(Optional.empty(), 0, 0, 0, "FENCED", List.of(reason), List.of()));
    }

    public Publisher(Workspace ws) {
        this(ws, Hooks.NONE);
    }

    /**
     * Resumes an unfinished job, then captures and publishes local changes if there are any,
     * including those made since the job was interrupted.
     */
    public Outcome publish() throws IOException {
        return publish(Scanner.HashPolicy.CHANGED);
    }

    /** {@link Scanner.HashPolicy#ALL} is a scrub: every file is rehashed, not only those whose metadata moved. */
    public Outcome publish(Scanner.HashPolicy policy) throws IOException {
        if (policy == Scanner.HashPolicy.METADATA_ONLY)
            throw new IllegalArgumentException("publication needs fingerprints");
        if (!ws.policy().sends()) {
            Captured local = capture(policy, true);
            if (local.entries().isEmpty() && local.batch().complete)
                return new Outcome(Optional.empty(), 0, 0, 0, "NOTHING_TO_PUBLISH", local.notes(), List.of());
            return new Outcome(
                    Optional.empty(),
                    0,
                    0,
                    0,
                    "RECEIVE_ONLY",
                    List.of("Local changes stay on this device. Review the folder direction before publishing."),
                    local.unstable());
        }
        Optional<Outcome> fence = fenced();
        if (fence.isPresent()) {
            return fence.get();
        }
        Optional<Outcome> resumed = resume();
        if (resumed.isEmpty() || "ABANDONED".equals(resumed.get().state())) {
            return publishCaptured(capture(policy));
        }
        Outcome interrupted = resumed.get();
        if (!interrupted.published()) {
            return interrupted; // still blocked; a capture now would only add to what waits
        }
        Captured rest = capture(policy);
        return interrupted.then(rest.entries().isEmpty() ? interrupted.quiet(rest) : publishCaptured(rest));
    }

    /** One commit after the other; a commit that has to wait for the store leaves the rest to a later capture. */
    private Outcome publishCaptured(Captured captured) throws IOException {
        var hold = ws.bulkReview().assess(BulkReview.Direction.OUTGOING, captured.batch(), false);
        if (hold.isPresent()) {
            var notes = new ArrayList<>(captured.notes());
            notes.addFirst(hold.get().note());
            return new Outcome(
                    Optional.empty(),
                    0,
                    0,
                    0,
                    "HELD_FOR_REVIEW",
                    notes,
                    captured.unstable(),
                    hold.get().notification());
        }
        if (captured.entries().isEmpty()) {
            return new Outcome(Optional.empty(), 0, 0, 0, "NOTHING_TO_PUBLISH", captured.notes(), captured.unstable());
        }
        Outcome outcome = run(captured);
        for (List<CopyEdit> round : captured.later()) {
            if (!outcome.published()) {
                break;
            }
            hooks.at("before-next-commit");
            // Time has passed since the scan. A gap would break the sequences minted for the rounds that
            // follow, so one file that moved leaves this round and all of those to a later capture.
            List<String> moved = round.stream()
                    .filter(edit -> !stable(edit.scanned()))
                    .map(edit -> edit.scanned().path().value())
                    .toList();
            if (!moved.isEmpty()) {
                outcome = new Outcome(
                        outcome.seq(),
                        outcome.files(),
                        outcome.directories(),
                        outcome.tombstones(),
                        outcome.state(),
                        Outcome.joined(
                                outcome.notes(),
                                moved.stream().map(Publisher::stillChanging).toList()),
                        Outcome.joined(outcome.unstable(), moved),
                        outcome.changes());
                break;
            }
            outcome = outcome.then(run(Captured.of(round)));
        }
        if (outcome.published()) ws.bulkReview().finish(BulkReview.Direction.OUTGOING);
        return outcome;
    }

    private static String stillChanging(String path) {
        return path + ": still changing; captured again after it settles";
    }

    /**
     * An edit or deletion on top of a materialized version supersedes every
     * head that presents as that same state (equal-state siblings are one
     * head to the user), so the parents are the whole group, not one member.
     *
     * <p>The grouping is {@link Version#presentedState()}, the same key
     * {@code Projection} presents by, and the two must stay in step: were this
     * to keep comparing full logical state, an edit on top of an mtime-only
     * sibling group would name one member, leave the rest concurrent, and the
     * conflict the projection had just collapsed would come straight back.
     */
    private List<Version> parentsOf(Version materialized) {
        Set<Version> heads = ws.state().reader().history(materialized.path()).heads();
        List<Version> group =
                heads.stream().filter(h -> h.samePresentedState(materialized)).toList();
        return group.contains(materialized) ? group : List.of(materialized);
    }

    /**
     * An edit of a conflict copy supersedes the copy's whole group, unless another file of this
     * folder shows the same state: the path itself or another copy, given those bytes by an edit
     * of its own. That file was not the one edited, so its version stays a head and only the
     * copy's source is superseded.
     */
    private List<Version> parentsOfCopy(
            ConflictRepository.Row copy, Version source, Map<RepositoryPath, Version> applied) {
        List<Version> group = parentsOf(source);
        if (group.size() == 1) {
            return group;
        }
        Set<VersionId> elsewhere = new HashSet<>();
        for (ConflictRepository.Row other : ws.state().reader().conflicts(copy.path())) {
            if (other.state() == ConflictRepository.State.OPEN
                    && other.artifactPath() != null
                    && !other.artifactPath().equals(copy.artifactPath())) {
                elsewhere.add(other.version());
            }
        }
        Version atPath = applied.get(copy.path());
        boolean shown = atPath != null && atPath.samePresentedState(source)
                || group.stream().anyMatch(v -> elsewhere.contains(v.id()));
        return shown ? List.of(source) : group;
    }

    /** The dot a caller mints an explicit version with, valid until the next publication. */
    public Dot nextDot() {
        return new Dot(ws.actorId(), ws.state().lastReserved() + 1);
    }

    /** Publishes one version the caller minted with {@link #nextDot()}, such as a resolution. */
    public Outcome publishExplicit(RepositoryWriter.Entry entry) throws IOException {
        Optional<Outcome> fence = fenced();
        if (fence.isPresent()) {
            return fence.get();
        }
        Optional<Outcome> resumed = resume();
        if (resumed.isPresent()
                && !"ABANDONED".equals(resumed.get().state())
                && !resumed.get().published()) {
            return resumed.get();
        }
        if (entry.version().dot().sequence() != ws.state().lastReserved() + 1) {
            throw new EngineException("local state moved on; mint the version again");
        }
        boolean file = entry.version().kind() == Kind.FILE;
        boolean tombstone = entry.version().kind() == Kind.TOMBSTONE;
        return run(new Captured(
                List.of(entry),
                List.of(),
                Map.of(),
                file ? 1 : 0,
                0,
                tombstone ? 1 : 0,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                new BulkReview.Batch()));
    }

    /** Publishes versions the caller minted with one {@link #nextDot()}: an export, a re-creation batch. */
    public Outcome publishEntries(List<RepositoryWriter.Entry> entries) throws IOException {
        Optional<Outcome> fence = fenced();
        if (fence.isPresent()) {
            return fence.get();
        }
        Optional<Outcome> resumed = resume();
        if (resumed.isPresent()
                && !"ABANDONED".equals(resumed.get().state())
                && !resumed.get().published()) {
            return resumed.get();
        }
        int files = 0;
        int directories = 0;
        int tombstones = 0;
        for (RepositoryWriter.Entry entry : entries) {
            if (entry.version().dot().sequence() != ws.state().lastReserved() + 1) {
                throw new EngineException("local state moved on; mint the versions again");
            }
            switch (entry.version().kind()) {
                case FILE -> files++;
                case DIRECTORY -> directories++;
                case TOMBSTONE -> tombstones++;
            }
        }
        return run(new Captured(
                entries,
                List.of(),
                Map.of(),
                files,
                directories,
                tombstones,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                new BulkReview.Batch()));
    }

    /**
     * Drops a publication that stopped before all its objects were frozen. Nothing of it was sent: its
     * versions go and the next publication takes its sequence. Call it before reading the history that a
     * version minted with {@link #nextDot()} will descend from.
     */
    void releaseUnfrozen() {
        if (!ws.policy().sends()) return;
        for (Outbox.Job job : ws.state().reader().unfinishedPublications()) {
            try {
                if (job.state() == Outbox.State.RESERVED
                        && spool(job.dot().sequence()).read().isEmpty()) {
                    release(job);
                }
            } catch (IOException e) {
                throw new EngineException("cannot clear an interrupted publication: " + e.getMessage(), e);
            }
        }
    }

    private void release(Outbox.Job job) throws IOException {
        spool(job.dot().sequence()).discard();
        ws.state().transaction(tx -> {
            tx.outbox().release(job.id(), "spool incomplete at restart");
            reopenCopies(tx, job.dot().sequence());
            dropUnpublishedVersions(tx.connection(), job.dot().sequence());
            return null;
        });
    }

    /** Continues the single unfinished job, if any. */
    public Optional<Outcome> resume() throws IOException {
        if (!ws.policy().sends()) return Optional.empty();
        if (ws.retainedStore().isPresent()) {
            Optional<Outcome> fence = fenced();
            if (fence.isPresent()) {
                return fence;
            }
            Optional<Outbox.Job> notification = ws.state().transaction(tx -> {
                try (var p = tx.connection()
                                .prepareStatement(
                                        "SELECT id FROM outbox WHERE state='LOCAL_COMMITTED' AND detail='pending-notification' ORDER BY id LIMIT 1");
                        var rs = p.executeQuery()) {
                    return rs.next() ? tx.outbox().get(rs.getLong(1)) : Optional.empty();
                }
            });
            if (notification.isPresent()) {
                if (!notification.get().dot().actor().equals(ws.actorId())) {
                    throw new EngineException(
                            "retained publication notification belongs to an earlier actor; preserve its committed history and frozen bytes and finish explicit recovery");
                }
                return Optional.of(finishLocal(
                        notification.get().id(), notification.get().dot().sequence(), true));
            }
        }
        List<Outbox.Job> unfinished = ws.state().reader().unfinishedPublications();
        if (unfinished.isEmpty()) {
            return Optional.empty();
        }
        if (unfinished.size() > 1) {
            throw new EngineException("more than one unfinished publication; the author chain is ambiguous");
        }
        Outbox.Job job = unfinished.getFirst();
        if (ws.retainedStore().isPresent() && !job.dot().actor().equals(ws.actorId())) {
            throw new EngineException(
                    "unfinished retained publication belongs to an earlier actor; preserve its frozen bytes and finish explicit recovery");
        }
        Spool spool = spool(job.dot().sequence());
        Optional<List<Spool.Item>> items = spool.read();
        if (items.isEmpty()) {
            if (ws.retainedStore().isPresent() && job.state() != Outbox.State.RESERVED) {
                throw new EngineException(
                        "frozen publication is missing; preserve its identity and restore exact bytes");
            }
            // RESERVED without a complete spool: the snapshot may be stale, so the next capture starts afresh.
            release(job);
            return Optional.of(new Outcome(Optional.of(job.dot().sequence()), 0, 0, 0, "ABANDONED"));
        }
        Outbox.State state = job.state();
        if (job.createdAt().isBefore(java.time.Instant.now().minus(Collector.REVERIFY_AFTER))
                && (state == Outbox.State.VERIFIED || state == Outbox.State.PUBLISHING)) {
            // A publication that sat for days may have had its objects collected as unreferenced (SYN-028):
            // upload again from the spool, which is idempotent, before the root goes up.
            state = ws.state().transaction(tx -> {
                tx.outbox().advance(job.id(), Outbox.State.READY, "re-verifying after " + Collector.REVERIFY_AFTER);
                return Outbox.State.READY;
            });
        }
        if (state == Outbox.State.RESERVED) {
            state = ws.state()
                    .transaction(tx -> tx.outbox().advance(job.id(), Outbox.State.READY, "spool complete"))
                    .state();
        }
        return Optional.of(drive(job.id(), job.dot().sequence(), items.get(), state, Set.of()));
    }

    /** An edit of a conflict copy: the successor version descends from the copy's source (NS-10). */
    private record ArtifactEdit(
            RepositoryPath artifactPath, RepositoryPath path, VersionId source, VersionId successor) {}

    /** A captured edit of a conflict copy: what to publish, what to record and what was scanned. */
    private record CopyEdit(
            RepositoryWriter.Entry entry, ArtifactEdit artifact, ScanResult.Entry scanned, EventLog.Change change) {}

    /**
     * What the next commit holds, and in {@code later} the edits of conflict copies whose path
     * already has an operation in an earlier commit: one commit per element, with the sequences
     * that follow this one's.
     */
    private record Captured(
            List<RepositoryWriter.Entry> entries,
            List<List<CopyEdit>> later,
            Map<RepositoryPath, ScanResult.Entry> scanned,
            int files,
            int directories,
            int tombstones,
            List<ArtifactEdit> artifactEdits,
            List<String> notes,
            List<String> unstable,
            List<EventLog.Change> changes,
            BulkReview.Batch batch) {

        static Captured of(List<CopyEdit> edits) {
            return new Captured(
                    edits.stream().map(CopyEdit::entry).toList(),
                    List.of(),
                    Map.of(),
                    edits.size(),
                    0,
                    0,
                    edits.stream().map(CopyEdit::artifact).toList(),
                    List.of(),
                    List.of(),
                    edits.stream().map(CopyEdit::change).toList(),
                    new BulkReview.Batch());
        }
    }

    BulkReview.Batch preview() throws IOException {
        return capture(Scanner.HashPolicy.ALL, true).batch();
    }

    private Captured capture(Scanner.HashPolicy policy) throws IOException {
        return capture(policy, false);
    }

    @SuppressWarnings("try")
    private Captured capture(Scanner.HashPolicy policy, boolean preview) throws IOException {
        try (var task = ws.activity.unknown("local", "Scanning")) {
            return scanChanges(policy, preview);
        }
    }

    private Captured scanChanges(Scanner.HashPolicy policy, boolean preview) throws IOException {
        names = LocalNames.load(ws);
        List<String> recovered = preview ? List.of() : Displacement.recover(ws, names);
        Map<RepositoryPath, Materialization.Row> materialized =
                ws.state().reader().materialized();
        var repository = names.repository();
        IgnoreRules ignore = ws.ignoreRules();
        ScanResult onDisk = new Scanner(ws.root(), ignore, policy, path -> {
                    Optional<Materialization.Row> row = Optional.ofNullable(materialized.get(repository.apply(path)));
                    return row.filter(r ->
                                    r.observedDigest() != null && r.observedSize() != null && r.observedMtime() != null)
                            .map(r -> new Scanner.Previous(
                                    Kind.FILE + ":" + r.observedSize() + ":" + r.observedMtime() + ":" + "false",
                                    r.observedDigest()));
                })
                .scan();
        Map<RepositoryPath, Version> applied = ws.state().reader().appliedVersions();
        int reported = onDisk.problems().size();
        ScanResult scan = names.translate(onDisk, ignore, applied);
        if (!preview && ws.retainedStore().isPresent()) new PeerProgress(ws).observe(scan);
        if (!scan.rootAccessible()) {
            throw new EngineException("root " + ws.root() + " is not readable; nothing captured ("
                    + scan.problems().getFirst().detail() + ")");
        }
        hooks.at("after-scan");
        List<String> notes = new ArrayList<>(recovered);
        for (ScanResult.Problem problem :
                scan.problems().subList(reported, scan.problems().size())) {
            notes.add(problem.localPath() + ": not captured; " + problem.detail());
        }
        List<String> unstable = new ArrayList<>();
        List<EventLog.Change> changes = new ArrayList<>();
        // The sequence is reserved with the intent; versions are minted with it below.
        long seq = ws.state().lastReserved() + 1;
        Dot dot = new Dot(ws.actorId(), seq);
        List<RepositoryWriter.Entry> entries = new ArrayList<>();
        var inventory = scan.inventory();
        Map<RepositoryPath, ScanResult.Entry> scanned = inventory.seen();
        int files = 0;
        int directories = 0;
        int tombstones = 0;
        for (ScanResult.Entry entry : scanned.values()) {
            if (entry.artifact()) {
                continue; // captured below, once the paths' own operations are known
            }
            Version previous = applied.get(entry.path());
            if (entry.kind() == Kind.DIRECTORY) {
                if (previous != null && previous.kind() == Kind.DIRECTORY) {
                    continue;
                }
                if (previous != null && previous.kind() == Kind.FILE) {
                    notes.add(entry.path().value() + ": a directory replaced a file; resolve the kind conflict first");
                    continue;
                }
                Version v = previous == null
                        ? Operations.createDirectory(newId(), entry.path(), dot, Attributes.none())
                        : Operations.recreateDirectory(newId(), parentsOf(previous), dot);
                entries.add(RepositoryWriter.Entry.of(v));
                changes.add(new EventLog.Change(
                        EventLog.Type.FOLDER_ADDED, entry.path().value()));
                directories++;
                continue;
            }
            String digest = entry.fingerprint().orElseThrow();
            Attributes attributes = Attributes.of(Map.of(
                    "mtime", Long.toString(entry.mtimeMillis()), "executable", Boolean.toString(entry.executable())));
            Content content = new Content(digest, entry.size());
            if (previous != null
                    && previous.kind() == Kind.FILE
                    && previous.content().equals(content)
                    && previous.attributes().equals(attributes)) {
                continue;
            }
            if (!stable(entry)) {
                unstable.add(entry.path().value());
                notes.add(stillChanging(entry.path().value()));
                continue;
            }
            Version v = previous == null
                    ? Operations.create(newId(), entry.path(), dot, content, attributes)
                    : Operations.resolve(newId(), parentsOf(previous), dot, content, attributes);
            entries.add(RepositoryWriter.Entry.file(
                    v, ByteSource.of(names.resolve(entry.path().value()))));
            // A date that moved over the same bytes is published, but nobody changed the file.
            boolean existed = previous != null && previous.kind() == Kind.FILE;
            if (!existed || !previous.content().equals(content)) {
                changes.add(new EventLog.Change(
                        existed ? EventLog.Type.FILE_CHANGED : EventLog.Type.FILE_ADDED,
                        entry.path().value()));
            }
            files++;
        }
        for (ScanResult.Problem problem : scan.problems()) {
            if (problem.reason() == ScanResult.Problem.Reason.INACCESSIBLE) {
                notes.add(problem.localPath() + ": cannot be read (" + problem.detail()
                        + "); no deletion is published until a scan reads the whole folder");
            }
        }
        if (scan.complete()) {
            Map<RepositoryPath, Integer> kept = new TreeMap<>();
            Map<RepositoryPath, Kind> tracked = new java.util.HashMap<>();
            applied.forEach((path, version) -> {
                if (version.kind() != Kind.TOMBSTONE && !scanned.containsKey(path)) tracked.put(path, version.kind());
            });
            for (var e : inventory.classify(tracked).entrySet()) {
                if (e.getValue() == ScanResult.Observation.UNDETERMINED) {
                    inventory.scope(e.getKey()).ifPresent(scope -> kept.merge(scope, 1, Integer::sum));
                }
                if (e.getValue() != ScanResult.Observation.ABSENT) continue;
                entries.add(RepositoryWriter.Entry.of(
                        Operations.resolve(newId(), parentsOf(applied.get(e.getKey())), dot, null, Attributes.none())));
                changes.add(new EventLog.Change(
                        EventLog.Type.FILE_DELETED, e.getKey().value()));
                tombstones++;
            }
            kept.forEach((scope, count) -> notes.add(scope + ": holds a link, a special file or colliding names; "
                    + count + " tracked paths there are not published as deleted"));
        }
        List<List<CopyEdit>> rounds = copyEdits(scanned.values(), applied, entries, seq, notes, unstable);
        List<ArtifactEdit> artifactEdits = new ArrayList<>();
        // An edited copy whose path has no other operation belongs to this commit.
        for (CopyEdit edit : rounds.getFirst()) {
            entries.add(edit.entry());
            artifactEdits.add(edit.artifact());
            changes.add(edit.change());
            files++;
        }
        List<List<CopyEdit>> later = rounds.subList(1, rounds.size());
        if (entries.isEmpty() && !later.isEmpty()) {
            throw new IllegalStateException("a later commit without a first one");
        }
        var batch = new BulkReview.Batch();
        if (!entries.isEmpty()) {
            for (Version before : applied.values()) if (before.kind() != Kind.TOMBSTONE) batch.population++;
            if (preview || batch.population > 0) {
                for (var entry : entries) batch.outgoing(entry.version(), applied);
                for (var round : later)
                    for (var edit : round) batch.outgoing(edit.entry().version(), applied);
            }
        }
        batch.complete = scan.complete() && unstable.isEmpty();
        batch.stillAbsent = () -> batch.removed.keySet().stream()
                .allMatch(path ->
                        java.nio.file.Files.notExists(names.resolve(path), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        return new Captured(
                entries,
                later,
                scanned,
                files,
                directories,
                tombstones,
                artifactEdits,
                notes,
                unstable,
                changes,
                batch);
    }

    /**
     * The edited conflict copies, by commit: element {@code n} goes with sequence {@code seq + n}.
     * {@code entries} are the operations the first commit already holds. Every parent is read
     * here, before any of these commits exists, so no edit of this capture descends from another.
     */
    private List<List<CopyEdit>> copyEdits(
            Iterable<ScanResult.Entry> scanned,
            Map<RepositoryPath, Version> applied,
            List<RepositoryWriter.Entry> entries,
            long seq,
            List<String> notes,
            List<String> unstable) {
        Map<RepositoryPath, Integer> operations = new java.util.HashMap<>();
        entries.forEach(e -> operations.put(e.version().path(), 1));
        List<List<CopyEdit>> rounds = new ArrayList<>();
        rounds.add(new ArrayList<>());
        for (ScanResult.Entry entry : scanned) {
            if (!entry.artifact()) {
                continue;
            }
            String file = entry.path().value();
            Optional<ConflictRepository.Row> row = ws.state().reader().artifact(file);
            Version source =
                    row.flatMap(r -> ws.state().reader().version(r.version())).orElse(null);
            // The mapping follows edits even before the next apply renames the copy to its new id.
            if (source == null
                    || source.kind() != entry.kind()
                    || !source.path().equals(row.get().path())
                    || !file.substring(0, file.lastIndexOf(".syncr-conflict-"))
                            .equals(source.path().value())) {
                notes.add(file + ": not captured; reserved conflict name without a matching source. "
                        + "Rename it to an ordinary name to synchronize it");
                continue;
            }
            if (entry.kind() != Kind.FILE) {
                continue;
            }
            String digest = entry.fingerprint().orElseThrow();
            if (source.content().digest().equals(digest)) {
                continue;
            }
            if (!stable(entry)) {
                unstable.add(file);
                notes.add(stillChanging(file));
                continue;
            }
            int round = operations.merge(row.get().path(), 1, Integer::sum) - 1;
            Attributes attributes = Attributes.of(Map.of(
                    "mtime", Long.toString(entry.mtimeMillis()), "executable", Boolean.toString(entry.executable())));
            Version v = Operations.resolve(
                    newId(),
                    parentsOfCopy(row.get(), source, applied),
                    new Dot(ws.actorId(), seq + round),
                    new Content(digest, entry.size()),
                    attributes);
            while (rounds.size() <= round) {
                rounds.add(new ArrayList<>());
            }
            rounds.get(round)
                    .add(new CopyEdit(
                            RepositoryWriter.Entry.file(v, ByteSource.of(names.resolve(file))),
                            new ArtifactEdit(entry.path(), row.get().path(), source.id(), v.id()),
                            entry,
                            new EventLog.Change(EventLog.Type.FILE_CHANGED, file)));
        }
        return rounds;
    }

    /**
     * The observation before hashing must still hold after it (LOCAL-STATE.md,
     * "Capture and publish" step 2): a file whose size or mtime moved meanwhile
     * was being written and is retried later rather than published half-way.
     */
    private boolean stable(ScanResult.Entry entry) {
        try {
            java.nio.file.attribute.BasicFileAttributes now = java.nio.file.Files.readAttributes(
                    names.resolve(entry.path().value()),
                    java.nio.file.attribute.BasicFileAttributes.class,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS);
            return now.isRegularFile()
                    && now.size() == entry.size()
                    && now.lastModifiedTime().toMillis() == entry.mtimeMillis();
        } catch (IOException e) {
            return false; // gone or unreadable: the next scan decides
        }
    }

    /**
     * A provider outage while comparing a parent must not interrupt freezing the new file.
     * Stop probing, finish staging fresh objects, then surface the original classified failure
     * with the job already READY. A bad object alone only disqualifies that reference.
     */
    private final class ParentReads implements ObjectFetcher {
        private final ProviderFetcher provider = ws.fetcher();
        private StorageException failure;
        private final Map<ObjectRef, byte[]> window = new java.util.concurrent.ConcurrentHashMap<>();

        // Only a run of successful comparisons warrants reading ahead. A full rewrite
        // keeps the packer's sparse probes. Join every worker before using its result.
        @Override
        public void prefetch(List<ManifestEntry> entries, int start) {
            // Retained publications never prefetch. Asking for width earlier opens an offline backend.
            int width = Transfers.width(ws.provider(), ws.config().size());
            if (width <= 1
                    || failure != null
                    || start >= entries.size()
                    || window.containsKey(entries.get(start).object())) return;
            window.clear();
            var candidates = entries.subList(start, Math.min(start + width, entries.size())).stream()
                    .map(ManifestEntry::object)
                    .distinct()
                    .toList();
            Transfers.all(candidates, width, ref -> {
                try {
                    window.put(ref, provider.fetchVerified(ref));
                } catch (StorageException | FormatException ignored) {
                    // A speculative failure is not evidence. Retry through the normal
                    // classified failure path only if this candidate is actually used.
                }
                return true;
            });
        }

        @Override
        public byte[] fetchVerified(ObjectRef ref) {
            byte[] prefetched = window.remove(ref);
            return prefetched == null ? ObjectFetcher.super.fetchVerified(ref) : prefetched;
        }

        @Override
        public byte[] fetch(String namespace, String name) {
            if (failure != null) throw new FormatException("parent reads suspended");
            try {
                return provider.fetch(namespace, name);
            } catch (StorageException e) {
                if (e.kind() != FailureKind.INTEGRITY_FAILURE) failure = e;
                throw new FormatException("cannot reuse parent object", e);
            }
        }
    }

    /**
     * What an ordinary, provider-backed edit can borrow from: this device's own latest version of the
     * path, never another device's. Only the device that uploaded an object may then depend on it, so
     * it can one day give the object up without asking anyone. Repair, export and retained publication
     * each need a self-contained fresh set of objects.
     */
    private Optional<DataPacker.Previous> previous(Tx tx, Version next, ParentReads reads) throws SQLException {
        if (ws.retainedStore().isPresent()
                || next.kind() != Kind.FILE
                || next.content().length() < ws.config().size().payloadCapacity()
                || next.parents().isEmpty()) return Optional.empty();
        VersionId id = tx.materialization()
                .get(next.path())
                .map(Materialization.Row::appliedVersion)
                .orElse(null);
        if (id == null || !next.parents().contains(id)) return Optional.empty();
        if (tx.versions().load(id).orElseThrow().kind() != Kind.FILE) return Optional.empty();
        Optional<VersionId> lender = tx.manifests().latestOwned(next.path(), ws.actorId());
        if (lender.isEmpty()) return Optional.empty();
        Version own = tx.versions().load(lender.get()).orElseThrow();
        FileManifest manifest = Indexer.fromRows(own, tx.manifests().load(own.id()));
        // Readers know who uploaded an object from its name. Names given by syncr 0.4 do not say.
        boolean named = manifest.entries().stream()
                .allMatch(entry ->
                        ws.sealer().uploadedBy(ws.actor(), entry.object().name()));
        return named ? Optional.of(new DataPacker.Previous(manifest, reads)) : Optional.empty();
    }

    private Outcome run(Captured captured) {
        try {
            hooks.at("before-reserve");
            long seq = ws.state().lastReserved() + 1;
            Optional<byte[]> previousHash = previousCommitHash(seq);
            ParentReads reads = new ParentReads();
            Map<VersionId, DataPacker.Previous> previous = new LinkedHashMap<>();
            Outbox.Job job = ws.state().transaction(tx -> {
                if (ws.retainedStore().isPresent()) PeerProgress.invalidate(tx);
                Outbox.Job j = tx.outbox().createIntent(captured.entries().size() + " entries");
                if (j.dot().sequence() != seq) {
                    throw new IllegalStateException("captured sequence drifted");
                }
                for (RepositoryWriter.Entry entry : captured.entries()) {
                    Version v = entry.version();
                    tx.versions().save(v);
                    ScanResult.Entry s = captured.scanned().get(v.path());
                    if (s != null && s.kind() == Kind.FILE) {
                        previous(tx, v, reads).ifPresent(parent -> previous.put(v.id(), parent));
                        tx.materialization()
                                .recordObserved(v.path(), s.fingerprint().orElseThrow(), s.size(), s.mtimeMillis());
                    }
                }
                for (ArtifactEdit a : captured.artifactEdits()) {
                    tx.conflicts().record(a.path(), a.source(), null, ConflictRepository.State.RESOLVED);
                    tx.conflicts()
                            .record(a.path(), a.successor(), a.artifactPath().value(), ConflictRepository.State.OPEN);
                }
                return j;
            });
            hooks.at("after-reserve");
            ws.retainedStore().ifPresent(store -> store.checkCaptureSpace(estimatedWireBytes(captured)));
            // Objects are frozen as they are sealed, so a publication of any size costs one object of
            // memory. The index that makes the spool complete is written last, once the manifests
            // the objects belong to are recorded; until then a restart releases the reservation.
            Spool spool = spool(seq);
            spool.discard();
            RepositoryWriter.Publication publication;
            try (Spool.Writer frozen = spool.open()) {
                publication = new RepositoryWriter(
                                ws.currentSealer(), ws.state().actorKey(), previous)
                        .write(
                                ws.config().repoId(),
                                ws.descriptor().epoch(),
                                ws.actor(),
                                seq,
                                previousHash,
                                captured.entries(),
                                System.currentTimeMillis(),
                                item -> {
                                    ws.requirePublishing();
                                    frozen.add(item);
                                });
                hooks.at("after-write");
                ws.state().transaction(tx -> {
                    for (io.fginc.syncr.format.ChangesetRecord record : publication.records()) {
                        if (record.manifest().isPresent()) {
                            tx.manifests()
                                    .save(
                                            record.version().id(),
                                            Indexer.toRows(record.manifest().get()));
                        }
                    }
                    return null;
                });
                frozen.complete();
            }
            reads.window.clear();
            hooks.at("after-spool");
            ws.state()
                    .transaction(tx -> tx.outbox()
                            .advance(job.id(), Outbox.State.READY, (publication.objects() - 1) + " objects"));
            hooks.at("after-ready");
            if (reads.failure != null) throw reads.failure;
            Outcome outcome =
                    drive(job.id(), seq, spool.read().orElseThrow(), Outbox.State.READY, publication.reused());
            return new Outcome(
                    outcome.seq(),
                    captured.files(),
                    captured.directories(),
                    captured.tombstones(),
                    outcome.state(),
                    java.util.stream.Stream.concat(captured.notes().stream(), outcome.notes().stream())
                            .toList(),
                    captured.unstable(),
                    captured.changes());
        } catch (IOException e) {
            throw new EngineException(
                    (ws.retainedStore().isPresent()
                                    ? "local retained publication failed; free disk space/check permissions and retry: "
                                    : "publication failed: ")
                            + e.getMessage(),
                    e);
        }
    }

    /** The hash of this actor's latest published commit below {@code seq}, from the local commit log; gaps are skipped. */
    private Optional<byte[]> previousCommitHash(long seq) {
        return ws.state().reader().commits(ws.actorId()).stream()
                .filter(e -> e.seq() < seq && e.state() == io.fginc.syncr.state.h2.CommitLog.State.INDEXED)
                .max(java.util.Comparator.comparingLong(io.fginc.syncr.state.h2.CommitLog.Entry::seq))
                .flatMap(e -> e.wireHash().map(Sha256::fromHex));
    }

    /**
     * What freezing this capture will take on disk, estimated before a byte is
     * sealed: one object per full P-byte segment and one per tail (tails pack,
     * so fewer in practice), changeset pages at a kibibyte per record, the root.
     * The check is a courtesy before the work starts; a disk that fills during
     * the freeze fails the write itself.
     */
    private long estimatedWireBytes(Captured captured) {
        int capacity = ws.config().size().payloadCapacity();
        long objects = 1;
        long recordBytes = 0;
        for (RepositoryWriter.Entry entry : captured.entries()) {
            recordBytes += 1024;
            if (entry.version().kind() == Kind.FILE) {
                long length = entry.version().content().length();
                objects += length / capacity + (length % capacity == 0 ? 0 : 1);
            }
        }
        objects += recordBytes / capacity + 1;
        return Math.multiplyExact(objects, ws.config().size().b());
    }

    /** Runs READY → UPLOADING → VERIFIED → PUBLISHING → PUBLISHED over a complete spool. */
    private Outcome drive(long jobId, long seq, List<Spool.Item> items, Outbox.State from, Set<ObjectRef> reused)
            throws IOException {
        if (ws.retainedStore().isPresent()) {
            return driveLocal(jobId, seq, items);
        }
        providerNotes.clear();
        Outbox.State state = from;
        Spool.Item root = items.getLast();
        List<Spool.Item> objects = items.subList(0, items.size() - 1);
        if (root.kind() != ObjectKind.COMMIT) {
            throw new EngineException("spool " + seq + " does not end with a commit root");
        }
        // Reuse already performed a byte-exact read from this provider in this pass.
        // That evidence is never persisted. Resume replays the full frozen spool instead.
        if (!reused.isEmpty()) {
            objects = objects.stream()
                    .filter(item -> item.kind() != ObjectKind.DATA
                            || !reused.contains(new ObjectRef(Identifier.parse(item.name()), item.hash())))
                    .toList();
        }
        if (state == Outbox.State.READY) {
            state = advance(jobId, Outbox.State.UPLOADING, "0/" + objects.size());
        }
        if (state == Outbox.State.UPLOADING) {
            // Objects are unordered among themselves: nothing names them until the root is put, and
            // the root waits for all of them to be read back.
            int width = Transfers.width(ws.provider(), ws.config().size());
            AtomicInteger done = new AtomicInteger();
            boolean uploaded;
            try (var task = ws.activity.start(
                    "backend",
                    "Uploading",
                    "objects",
                    objects.size(),
                    objects.stream().mapToLong(Spool.Item::length).sum())) {
                uploaded = Transfers.all(objects, width, item -> {
                    if (!upload(item)) {
                        return false;
                    }
                    task.finished(item, item.length());
                    hooks.at("after-object-" + done.incrementAndGet());
                    return true;
                });
            }
            if (!uploaded) return pending(seq, "UPLOADING");
            try (var check = ws.activity.start(
                    "backend",
                    "Verifying",
                    "objects",
                    objects.size(),
                    objects.stream().mapToLong(Spool.Item::length).sum())) {
                if (!Transfers.all(objects, width, item -> {
                    if (!readsBackIdentical(item)) return false;
                    check.finished(item, item.length());
                    return true;
                })) {
                    return pending(seq, "UPLOADING");
                }
            }
            state = advance(jobId, Outbox.State.VERIFIED, objects.size() + " objects verified");
            hooks.at("after-verified");
        }
        if (state == Outbox.State.VERIFIED) {
            state = advance(jobId, Outbox.State.PUBLISHING, "root put");
        }
        if (state == Outbox.State.PUBLISHING) {
            if (!upload(root)) {
                return pending(seq, "PUBLISHING");
            }
            hooks.at("after-root-put");
            markPublished(jobId, seq, root.hash());
            new Spool(Config.stateDirectory(ws.root()), seq).discard();
            state = Outbox.State.PUBLISHED;
        }
        return new Outcome(Optional.of(seq), 0, 0, 0, state.name());
    }

    private Outbox.State advance(long jobId, Outbox.State next, String detail) {
        return ws.state()
                .transaction(tx -> tx.outbox().advance(jobId, next, detail))
                .state();
    }

    private Spool spool(long seq) {
        return new Spool(
                Config.stateDirectory(ws.root()), seq, ws.retainedStore().isPresent());
    }

    private Outcome driveLocal(long jobId, long seq, List<Spool.Item> items) throws IOException {
        RetainedStore store = ws.retainedStore().orElseThrow();
        if (items.isEmpty() || items.getLast().kind() != ObjectKind.COMMIT) {
            throw new EngineException("frozen local publication does not end with its commit");
        }
        verifyFrozen(jobId, seq, items);
        List<RetainedStore.Ref> dependencies = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            ws.requirePublishing();
            Spool.Item item = items.get(i);
            byte[] bytes = java.nio.file.Files.readAllBytes(item.file());
            ws.sealer().open(item.kind(), item.namespace(), item.name(), bytes);
            RetainedStore.Ref ref = store.installExact(
                    new ObjectKey(item.namespace(), item.name()),
                    ws.config().size().b(),
                    Sha256.hex(item.hash()),
                    ReplayableSource.of(item.file()));
            dependencies.add(ref);
            hooks.at("after-local-object-" + (i + 1));
        }
        RetainedStore.Ref root = dependencies.getLast();
        // Verify every previously committed root's direct closure. All earlier ancestors,
        // conflicts and controls are retained; no checkpoint coverage substitutes for bytes.
        store.verifyRetained();
        dependencies.addAll(RetainedClosure.required(ws, store, seq));
        hooks.at("before-local-catalog");
        ws.requirePublishing();
        Optional<String> previous = previousCommitHash(seq).map(Sha256::hex);
        ws.state().transaction(tx -> {
            store.advertise(tx, root, dependencies);
            tx.outbox().advance(jobId, Outbox.State.LOCAL_COMMITTED, "pending-notification");
            markVersionsPublished(tx, seq);
            tx.commitLog()
                    .record(
                            ws.actorId(),
                            seq,
                            Optional.of(root.hash()),
                            io.fginc.syncr.state.h2.CommitLog.State.INDEXED,
                            Indexer.chainDetail(previous));
            return null;
        });
        hooks.at("after-local-catalog");
        return finishLocal(jobId, seq, false);
    }

    private Outcome finishLocal(long jobId, long seq, boolean verify) throws IOException {
        RetainedStore store = ws.retainedStore().orElseThrow();
        // Validate retained bytes before replaying an interrupted durable success notification.
        if (verify) {
            store.verifyRetained();
        }
        store.acknowledge();
        spool(seq).discard();
        hooks.at("before-local-return");
        ws.state().transaction(tx -> {
            try (var p = tx.connection()
                    .prepareStatement(
                            "UPDATE outbox SET detail='acknowledged' WHERE id=? AND state='LOCAL_COMMITTED'")) {
                p.setLong(1, jobId);
                p.executeUpdate();
            }
            return null;
        });
        return new Outcome(Optional.of(seq), 0, 0, 0, "LOCAL_COMMITTED");
    }

    /** The authenticated root, not a spool index, defines the required complete closure. */
    private void verifyFrozen(long jobId, long seq, List<Spool.Item> items) throws IOException {
        Map<ObjectKey, Spool.Item> byKey = new LinkedHashMap<>();
        for (Spool.Item item : items) {
            if (byKey.put(new ObjectKey(item.namespace(), item.name()), item) != null) {
                throw new EngineException("duplicate frozen object key; preserve intent " + jobId + " for repair");
            }
        }
        Set<ObjectKey> read = new java.util.HashSet<>();
        io.fginc.syncr.format.ObjectFetcher frozen = (namespace, name) -> {
            ObjectKey key = new ObjectKey(namespace, name);
            Spool.Item item = byKey.get(key);
            if (item == null) {
                throw new io.fginc.syncr.crypto.FormatException("frozen closure is missing " + key);
            }
            try {
                byte[] bytes = java.nio.file.Files.readAllBytes(item.file());
                if (bytes.length != ws.config().size().b() || !Arrays.equals(Sha256.of(bytes), item.hash())) {
                    throw new io.fginc.syncr.crypto.FormatException("frozen closure is corrupt: " + key);
                }
                read.add(key);
                return bytes;
            } catch (IOException e) {
                throw new io.fginc.syncr.crypto.FormatException("cannot read frozen closure " + key, e);
            }
        };
        var commit = ws.reader().readCommit(frozen, ws.actor(), seq).commit();
        if (!commit.repoId().equals(ws.config().repoId())
                || commit.epoch() < 1
                || commit.epoch() > ws.epoch()
                || !commit.previousHash()
                        .map(Sha256::hex)
                        .equals(previousCommitHash(seq).map(Sha256::hex))) {
            throw new EngineException("frozen root differs from its reserved repository/epoch/author chain");
        }
        for (var ref : commit.dependencies()) {
            frozen.fetchVerified(ref);
        }
        var records = ws.reader().readChangeset(frozen, commit);
        for (var record : records) {
            if (!record.version().dot().equals(new Dot(ws.actorId(), seq))
                    || !ws.state()
                            .transaction(
                                    tx -> tx.versions().load(record.version().id()))
                            .filter(record.version()::equals)
                            .isPresent()) {
                throw new EngineException("frozen version differs from its reserved snapshot");
            }
            if (record.manifest().isPresent()) {
                ws.reader().restore(frozen, record.manifest().get(), java.io.OutputStream.nullOutputStream());
            }
        }
        int expected = ws.state().transaction(tx -> {
            try (var p = tx.connection().prepareStatement("SELECT COUNT(*) FROM version WHERE actor_id=? AND seq=?")) {
                p.setString(1, ws.actorId().value());
                p.setLong(2, seq);
                try (var rs = p.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        });
        if (records.size() != expected || !read.equals(byKey.keySet())) {
            throw new EngineException("frozen bundle differs from the authenticated snapshot closure");
        }
    }

    private Outcome pending(long seq, String state) {
        return new Outcome(Optional.of(seq), 0, 0, 0, state, List.copyOf(providerNotes), List.of());
    }

    /** True when the object is confirmed present with the spooled bytes; false when it must be retried later. */
    private boolean upload(Spool.Item item) {
        ws.requirePublishing();
        ObjectKey key = new ObjectKey(item.namespace(), item.name());
        PutOutcome outcome;
        try {
            outcome = ws.provider().put(key, ReplayableSource.of(item.file()), item.length());
        } catch (StorageException e) {
            if (e.kind() == FailureKind.INTEGRITY_FAILURE) {
                quarantine(item, e);
            }
            if (e.kind() == FailureKind.RETRYABLE_TRANSPORT || e.kind() == FailureKind.NOT_FOUND) {
                providerNotes.add(e.getMessage());
                return false;
            }
            // Credentials, quota and throttling need the classified cause
            // and retry hint; the outbox and spool remain pending.
            throw e;
        }
        return switch (outcome) {
            case CONFIRMED -> true;
            case FAILED -> false;
            case UNKNOWN -> readsBackIdentical(item);
        };
    }

    private boolean readsBackIdentical(Spool.Item item) {
        try {
            byte[] stored = ws.provider()
                    .getBytes(
                            new ObjectKey(item.namespace(), item.name()),
                            ws.config().size().b());
            if (Arrays.equals(Sha256.of(stored), item.hash())) {
                return true;
            }
            if (stored.length < item.length()) {
                return false; // still uploading on a weak store; retry with identical bytes
            }
            quarantine(
                    item, new StorageException(FailureKind.INTEGRITY_FAILURE, "different bytes under " + item.name()));
            return false;
        } catch (StorageException e) {
            if (e.kind() == FailureKind.NOT_FOUND || e.kind() == FailureKind.RETRYABLE_TRANSPORT) {
                providerNotes.add(e.getMessage());
                return false;
            }
            throw e;
        }
    }

    private void quarantine(Spool.Item item, StorageException cause) {
        throw new EngineException(
                "object " + item.namespace() + "/" + item.name()
                        + " exists with different bytes; publication quarantined for review",
                cause);
    }

    private void markPublished(long jobId, long seq, byte[] rootHash) {
        Optional<String> previous = previousCommitHash(seq).map(Sha256::hex);
        ws.state().transaction(tx -> {
            tx.outbox().advance(jobId, Outbox.State.PUBLISHED, null);
            markVersionsPublished(tx, seq);
            // Our own commit is repository knowledge too; discovery skips what is already indexed.
            tx.commitLog()
                    .record(
                            ws.actorId(),
                            seq,
                            Optional.of(Sha256.hex(rootHash)),
                            io.fginc.syncr.state.h2.CommitLog.State.INDEXED,
                            Indexer.chainDetail(previous));
            return null;
        });
    }

    /** Versions of this commit become PUBLISHED and their paths' materialized state, in the same transaction. */
    private void markVersionsPublished(io.fginc.syncr.state.h2.Tx tx, long seq) throws SQLException {
        if (ws.retainedStore().isPresent()) PeerProgress.invalidate(tx);
        java.sql.Connection c = tx.connection();
        Map<String, String[]> rows = new LinkedHashMap<>();
        try (var select = c.prepareStatement(
                "SELECT id, path, kind, content_digest FROM version WHERE actor_id = ? AND seq = ?")) {
            select.setString(1, ws.actorId().value());
            select.setLong(2, seq);
            try (var rs = select.executeQuery()) {
                while (rs.next()) {
                    rows.put(rs.getString(1), new String[] {rs.getString(2), rs.getString(3), rs.getString(4)});
                }
            }
        }
        try (var update = c.prepareStatement(
                "UPDATE version SET publication_state = 'PUBLISHED' WHERE actor_id = ? AND seq = ?")) {
            update.setString(1, ws.actorId().value());
            update.setLong(2, seq);
            update.executeUpdate();
        }
        Materialization materialization = tx.materialization();
        for (Map.Entry<String, String[]> row : rows.entrySet()) {
            RepositoryPath path = new RepositoryPath(row.getValue()[0]);
            VersionId id = new VersionId(row.getKey());
            if (tx.conflicts()
                    .openByVersion(id)
                    .map(r -> r.artifactPath() != null)
                    .orElse(false)) {
                continue; // an edit of a conflict copy lives beside the path, not at it
            }
            String digest = row.getValue()[2];
            materialization.recordApplied(path, id, digest == null ? "" : digest);
        }
    }

    /** An edited conflict copy stands for its source again when the version minted for the edit is dropped. */
    private void reopenCopies(Tx tx, long seq) throws SQLException {
        List<Version> dropped = new ArrayList<>();
        try (var p = tx.connection()
                .prepareStatement(
                        "SELECT id FROM version WHERE actor_id = ? AND seq = ? AND publication_state = 'LOCAL'")) {
            p.setString(1, ws.actorId().value());
            p.setLong(2, seq);
            try (var rs = p.executeQuery()) {
                while (rs.next()) {
                    dropped.add(
                            tx.versions().load(new VersionId(rs.getString(1))).orElseThrow());
                }
            }
        }
        for (Version version : dropped) {
            Optional<ConflictRepository.Row> copy =
                    tx.conflicts().openByVersion(version.id()).filter(r -> r.artifactPath() != null);
            if (copy.isEmpty()) {
                continue;
            }
            // Every parent of the edit presents the state the copy had; the one with a row was its source.
            ConflictRepository.Row source = tx.conflicts().byPath(version.path()).stream()
                    .filter(r -> version.parents().contains(r.version()))
                    .min(java.util.Comparator.comparing(r -> r.artifactPath() != null))
                    .orElseThrow();
            tx.conflicts().record(version.path(), version.id(), null, ConflictRepository.State.RESOLVED);
            tx.conflicts()
                    .record(version.path(), source.version(), copy.get().artifactPath(), ConflictRepository.State.OPEN);
        }
    }

    /** Versions minted for a released reservation were never published; they leave with it. */
    private void dropUnpublishedVersions(java.sql.Connection c, long seq) throws SQLException {
        for (String sql : List.of(
                "DELETE FROM version_object WHERE version_id IN (SELECT id FROM version WHERE actor_id = ? AND seq = ? AND publication_state = 'LOCAL')",
                "DELETE FROM version_clock WHERE version_id IN (SELECT id FROM version WHERE actor_id = ? AND seq = ? AND publication_state = 'LOCAL')",
                "DELETE FROM version_parent WHERE child_id IN (SELECT id FROM version WHERE actor_id = ? AND seq = ? AND publication_state = 'LOCAL')",
                "DELETE FROM version WHERE actor_id = ? AND seq = ? AND publication_state = 'LOCAL'")) {
            try (var stmt = c.prepareStatement(sql)) {
                stmt.setString(1, ws.actorId().value());
                stmt.setLong(2, seq);
                stmt.executeUpdate();
            }
        }
    }

    private static VersionId newId() {
        return new VersionId(
                Identifier.random(io.fginc.syncr.crypto.RandomSource.secure()).encoded());
    }
}
