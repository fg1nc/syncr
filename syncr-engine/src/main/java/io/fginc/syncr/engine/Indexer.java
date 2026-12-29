package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.UnsupportedFormatException;
import io.fginc.syncr.format.ChangesetRecord;
import io.fginc.syncr.format.Commit;
import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.format.ManifestEntry;
import io.fginc.syncr.format.ObjectFetcher;
import io.fginc.syncr.format.ObjectRef;
import io.fginc.syncr.format.ObjectSealer;
import io.fginc.syncr.format.RepositoryReader;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.InconsistentHistoryException;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.PathHistory;
import io.fginc.syncr.model.Projection;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.state.h2.CommitLog;
import io.fginc.syncr.state.h2.ManifestRepository;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.StorageException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;

/**
 * Discovery and ingestion of every actor's commits (STATE-MACHINES.md
 * section 2, commit machine; SYN-013). {@link #poll()} enumerates the
 * bucketed commit namespaces, authenticates each unknown commit, checks the
 * author chain by hash, waits for missing predecessors and dependencies,
 * validates that every record carries the commit's own dot, and indexes the
 * versions through the model in one transaction with the commit log entry.
 * Indexing changes repository knowledge only; materialized state is untouched
 * (INV-03).
 */
public final class Indexer {

    public record IndexedCommit(Identifier actor, long seq, String wireHash) {}

    /** Repository knowledge as this client holds it. */
    public record Index(
            Map<RepositoryPath, PathHistory> histories,
            Map<VersionId, FileManifest> manifests,
            List<IndexedCommit> commits) {
        /** The version presented at each path, content over tombstone, absent when the path is gone. */
        public Map<RepositoryPath, Version> presented() {
            return Indexer.presented(histories);
        }

        public Map<RepositoryPath, Set<String>> headsByPath() {
            Map<RepositoryPath, Set<String>> out = new TreeMap<>();
            histories.forEach((path, history) -> {
                Set<String> heads = new TreeSet<>();
                history.heads().forEach(v -> heads.add(v.id().value()));
                out.put(path, heads);
            });
            return out;
        }
    }

    /**
     * The counts are what this pass did; {@code gaps} is what is still missing after it, including
     * commits refused by an earlier pass.
     */
    public record PollReport(int discovered, int indexed, int pending, int invalid, List<String> notes, Gaps gaps) {}

    /** Why a commit waits when the storage does not hold the one before it; a checkpoint can stand in for that one. */
    static final String PREDECESSOR_MISSING = "an earlier commit of the same device is not here";

    private final Workspace ws;

    public Indexer(Workspace ws) {
        this.ws = ws;
    }

    /** Actors with visible or durably observed commits; a stale listing cannot erase known actors. */
    public Set<Identifier> actors() {
        return actors(why -> {});
    }

    /** {@code unchecked} is told when the answer rests on local knowledge because the storage gave none. */
    private Set<Identifier> actors(Consumer<String> unchecked) {
        Set<Identifier> actors = new LinkedHashSet<>();
        boolean listed = false;
        ws.state().reader().latestSequences().keySet().forEach(actor -> actors.add(Identifier.parse(actor.value())));
        try {
            for (String child : listAll("commits").childNamespaces()) {
                try {
                    actors.add(Identifier.parse(child));
                    listed = true;
                } catch (FormatException ignored) {
                    // not an actor directory; a provider-side stray
                }
            }
        } catch (StorageException e) {
            // A root that keeps its own history has already answered from the commit log above,
            // and a server that cannot be reached adds nothing rather than making the question
            // unanswerable: verifying a folder, or listing who wrote it, must not need a network.
            // What the server is owed is reported by delivery, which is where that belongs.
            boolean answerableLocally =
                    e.kind().isTransient() && ws.retainedStore().isPresent();
            if (e.kind() != FailureKind.NOT_FOUND && !answerableLocally) {
                throw e;
            }
            if (answerableLocally) {
                unchecked.accept(unreachable(e));
                return actors;
            }
        }
        // A disk that is not mounted lists as an empty directory, not as a failure.
        if (!listed && !actors.isEmpty() && storageHoldsCommits()) {
            unchecked.accept("the storage lists no commits, although this device knows some; check that it is there");
        }
        return actors;
    }

    private static String unreachable(StorageException e) {
        return "the storage cannot be reached (" + e.getMessage() + ")";
    }

    /** False for a folder without a storage, and for one whose storage has not been given anything yet. */
    private boolean storageHoldsCommits() {
        return ws.config().hasBackend()
                && (!BackendDelivery.applies(ws)
                        || new BackendDelivery(ws).status().delivered() > 0);
    }

    /**
     * A cheap probe of the commit namespace: the tokens of {@code commits}
     * (new actors), of every known actor's directory (new buckets) and of
     * each actor's latest bucket (new commits), joined. Empty when the
     * provider cannot tell without listing; then callers enumerate.
     */
    public Optional<String> changeToken() {
        StringBuilder sb = new StringBuilder();
        Optional<String> top = ws.provider().changeToken("commits");
        if (top.isEmpty()) {
            return Optional.empty();
        }
        sb.append("commits=").append(top.get());
        // A rotation creates or extends the membership namespace; a missing one is a stable "-".
        sb.append(";membership=")
                .append(ws.provider()
                        .changeToken(io.fginc.syncr.format.MembershipRecord.NAMESPACE)
                        .orElse("-"));
        Map<ActorId, Long> latest = ws.state().reader().latestSequences();
        for (Map.Entry<ActorId, Long> e : latest.entrySet()) {
            if (e.getKey().equals(ws.actorId())) {
                continue; // own commits are recorded when published
            }
            String actor = "commits/" + e.getKey().value();
            Optional<String> dir = ws.provider().changeToken(actor);
            Optional<String> bucket = ws.provider().changeToken(actor + "/" + (e.getValue() / 1000));
            if (dir.isEmpty() || bucket.isEmpty()) {
                return Optional.empty();
            }
            sb.append(';')
                    .append(e.getKey().value())
                    .append('=')
                    .append(dir.get())
                    .append('+')
                    .append(bucket.get());
        }
        return Optional.of(sb.toString());
    }

    /** Sequences of the actor's visible commits, lowest first. */
    public List<Long> commitSequences(Identifier actor) {
        return commitSequences(actor, ws.state().reader().commits(new ActorId(actor.encoded())));
    }

    private List<Long> commitSequences(Identifier actor, List<CommitLog.Entry> known) {
        TreeSet<Long> seqs = new TreeSet<>();
        for (var entry : known) seqs.add(entry.seq());
        for (String bucket : listAll("commits/" + actor.encoded()).childNamespaces()) {
            for (String name :
                    listAll("commits/" + actor.encoded() + "/" + bucket).names()) {
                try {
                    seqs.add(Long.parseLong(name));
                } catch (NumberFormatException ignored) {
                    // not a commit name
                }
            }
        }
        return new ArrayList<>(seqs);
    }

    private ListPage listAll(String namespace) {
        List<String> names = new ArrayList<>();
        Set<String> children = new LinkedHashSet<>();
        Optional<String> token = Optional.empty();
        do {
            ListPage page = ws.provider().list(namespace, token);
            names.addAll(page.names());
            children.addAll(page.childNamespaces());
            token = page.nextToken();
        } while (token.isPresent());
        return new ListPage(new ArrayList<>(new LinkedHashSet<>(names)), new ArrayList<>(children), Optional.empty());
    }

    /**
     * One discovery pass over every actor; returns what changed. Safe to
     * repeat. A transient provider failure ends the pass early with a note;
     * the next pass starts over, so nothing is skipped.
     */
    public PollReport poll() {
        ws.downloads().clear();
        int discovered = 0;
        int indexed = 0;
        int pending = 0;
        int invalid = 0;
        List<String> notes = new ArrayList<>();
        List<String> unchecked = new ArrayList<>();
        try {
            // The store may have moved to an epoch this client has no keys for (SYN-027): nothing new would
            // open, and nothing published now would be readable to the members, so the pass stops here.
            Optional<String> fence = new Members(ws).refreshFence();
            if (fence.isPresent()) {
                notes.add(fence.get());
                return new PollReport(0, 0, 1, 0, notes, Gaps.of(ws, fence));
            }
            // A folder that keeps its own history passes on the commits themselves, so it reads those and not
            // the checkpoints that cover them.
            boolean checkpoints = ws.retainedStore().isEmpty();
            // A client that has indexed nothing yet starts from the checkpoints and reads the commits above them.
            if (checkpoints) new Checkpoints(ws).adoptIfFresh(notes);
            do {
                pending = 0;
                for (Identifier actor : actors(unchecked::add)) {
                    ActorId actorId = new ActorId(actor.encoded());
                    List<CommitLog.Entry> entries = ws.state().reader().commits(actorId);
                    Map<Long, CommitLog.State> states = new HashMap<>();
                    for (var entry : entries) states.put(entry.seq(), entry.state());
                    for (long seq : commitSequences(actor, entries)) {
                        CommitLog.State known = states.get(seq);
                        if (known == CommitLog.State.INDEXED || known == CommitLog.State.INVALID) continue;
                        if (known == null) {
                            discovered++;
                        }
                        CommitLog.State result = ingest(actor, actorId, seq, notes);
                        switch (result) {
                            case INDEXED -> indexed++;
                            case INVALID -> invalid++;
                            default -> pending++;
                        }
                    }
                }
            } while (checkpoints && pending > 0 && new Checkpoints(ws).adoptMissing(notes));
        } catch (StorageException e) {
            if (!e.kind().isTransient()) {
                throw e;
            }
            notes.add("provider unavailable, will retry: " + e.getMessage());
            pending++;
            unchecked.add(unreachable(e));
        }
        // Parents are visible only after the indexing transaction. A crash here leaves
        // durable work, since the advertised catalog is independent of the commit log.
        if (RetainedMirror.applies(ws)) pending += new RetainedMirror(ws).retry(notes);
        return new PollReport(
                discovered,
                indexed,
                pending,
                invalid,
                notes,
                Gaps.of(ws, unchecked.stream().findFirst()));
    }

    /** Already indexed, still waiting to become transferable to peers. No network access. */
    public int pendingRetention() {
        return RetainedMirror.applies(ws) ? ws.state().transaction(RetainedMirror::pending) : 0;
    }

    private CommitLog.State ingest(Identifier actor, ActorId actorId, long seq, List<String> notes) {
        return ingest(actor, actorId, seq, notes, null);
    }

    private CommitLog.State ingest(
            Identifier actor, ActorId actorId, long seq, List<String> notes, RetainedStore.Ref peerRoot) {
        RepositoryReader reader = ws.reader();
        String label = actor.encoded().substring(0, 6) + "/" + seq;
        RepositoryReader.ReadCommit read;
        try {
            read = reader.readCommit(ws.fetcher(), actor, seq);
        } catch (FormatException e) {
            if (isAbsence(e)) {
                return record(
                        actorId, seq, Optional.empty(), CommitLog.State.DISCOVERED, "its record is not readable yet");
            }
            notes.add(label + ": " + e.getMessage());
            if (needsUpdate(e)) {
                return record(actorId, seq, Optional.empty(), CommitLog.State.PENDING, CommitLog.NEEDS_UPDATE);
            }
            return record(actorId, seq, Optional.empty(), CommitLog.State.INVALID, e.getMessage());
        }
        Commit commit = read.commit();
        String hash = Sha256.hex(read.wireHash());
        if (!commit.repoId().equals(ws.config().repoId())) {
            return invalid(actorId, seq, hash, notes, label, "commit names another repository");
        }
        // A retired actor's history is accepted up to the fence its retirement recorded, never beyond (SYN-027).
        Optional<io.fginc.syncr.format.MembershipRecord.Retired> retirement = ws.retirement(actor);
        if (retirement.isPresent() && retirement.get().fences(seq, read.wireHash())) {
            return invalid(
                    actorId,
                    seq,
                    hash,
                    notes,
                    label,
                    "published after the actor was retired in epoch "
                            + retirement.get().epoch() + " (accepted up to "
                            + retirement.get().lastSeq() + ")");
        }
        if (commit.epoch() > ws.epoch()) {
            return record(
                    actorId,
                    seq,
                    Optional.of(hash),
                    CommitLog.State.PENDING,
                    "it was published after a passphrase change this device has not received");
        }
        // Author chain: the predecessor named by hash must be indexed; two commits with one predecessor are a fork.
        Optional<String> previous = commit.previousHash().map(Sha256::hex);
        Optional<CommitLog.Entry> sibling = ws.state().reader().sibling(actorId, seq, chainDetail(previous));
        if (sibling.isPresent()) {
            return invalid(
                    actorId,
                    seq,
                    hash,
                    notes,
                    label,
                    "author chain fork: shares a predecessor with "
                            + sibling.get().seq());
        }
        if (previous.isPresent()) {
            Optional<CommitLog.Entry> predecessor = ws.state().reader().indexedByHash(actorId, previous.get());
            if (predecessor.isEmpty()) {
                return record(actorId, seq, Optional.of(hash), CommitLog.State.PENDING, PREDECESSOR_MISSING);
            }
            if (predecessor.get().seq() >= seq) {
                return invalid(actorId, seq, hash, notes, label, "predecessor has a later sequence");
            }
        }
        Optional<String> refused = chainRefusal(
                commit,
                previous.flatMap(p -> ws.state().reader().indexedByHash(actorId, p))
                        .map(CommitLog.Entry::seq));
        if (refused.isPresent()) {
            return invalid(actorId, seq, hash, notes, label, refused.get());
        }
        if (peerRoot != null) {
            return indexRetained(peerRoot, commit, actorId, seq, hash, previous, notes, label);
        }
        Optional<ObjectFetcher> checked = checkDependencies(reader, commit);
        if (checked.isEmpty()) {
            return record(
                    actorId,
                    seq,
                    Optional.of(hash),
                    CommitLog.State.PENDING,
                    "data it refers to is missing from the storage or damaged");
        }
        List<ChangesetRecord> records;
        try {
            records = reader.readChangeset(checked.orElseThrow(), commit);
        } catch (FormatException e) {
            if (isAbsence(e) || isDamage(e)) {
                return record(
                        actorId,
                        seq,
                        Optional.of(hash),
                        CommitLog.State.PENDING,
                        "data it refers to is missing from the storage or damaged");
            }
            if (needsUpdate(e)) {
                notes.add(label + ": " + e.getMessage());
                return record(actorId, seq, Optional.of(hash), CommitLog.State.PENDING, CommitLog.NEEDS_UPDATE);
            }
            return invalid(actorId, seq, hash, notes, label, "changeset: " + e.getMessage());
        }
        for (ChangesetRecord record : records) {
            Version v = record.version();
            try {
                LocalPaths.validate(v.path().value());
            } catch (EngineException e) {
                return invalid(actorId, seq, hash, notes, label, "unsafe repository path: " + e.getMessage());
            }
            if (!v.dot().actor().equals(actorId) || v.dot().sequence() != seq) {
                return invalid(
                        actorId,
                        seq,
                        hash,
                        notes,
                        label,
                        "record " + v.path() + " carries dot " + v.dot() + " in commit " + seq);
            }
        }
        try {
            ws.state().transaction(tx -> {
                for (ChangesetRecord record : records) {
                    tx.versions().save(record.version());
                    if (record.manifest().isPresent()) {
                        tx.manifests()
                                .save(
                                        record.version().id(),
                                        toRows(record.manifest().get()));
                    }
                }
                tx.commitLog().record(actorId, seq, Optional.of(hash), CommitLog.State.INDEXED, chainDetail(previous));
                if (commit.ownObjects()) tx.authors().ownObjectsFrom(actorId, seq);
                if (ws.retainedStore().isPresent()) PeerProgress.invalidate(tx);
                return null;
            });
        } catch (InconsistentHistoryException e) {
            return invalid(actorId, seq, hash, notes, label, "history: " + e.getMessage());
        }
        return CommitLog.State.INDEXED;
    }

    /**
     * Holds an author to what its earlier commits stated: once one says that it uses only its author's objects,
     * all the later ones say so, and their numbers follow each other. A history that syncr 0.4 began may miss
     * numbers up to that point.
     */
    private Optional<String> chainRefusal(Commit commit, Optional<Long> predecessor) {
        Optional<Long> from = ws.state()
                .transaction(tx -> tx.authors().get(new ActorId(commit.actor().encoded())))
                .ownObjectsFrom();
        if (from.isEmpty()) return Optional.empty();
        if (!commit.ownObjects()) {
            return commit.seq() < from.get()
                    ? Optional.empty()
                    : Optional.of("it does not say whose data it uses, and earlier commits of the same device do");
        }
        long before = predecessor.orElse(0L);
        return before >= from.get() && before != commit.seq() - 1
                ? Optional.of("it follows commit " + before + " and skips a number")
                : Optional.empty();
    }

    private Optional<ObjectFetcher> checkDependencies(RepositoryReader reader, Commit commit) {
        ObjectFetcher source = ws.fetcher();
        // Retained history has its own local read path and must not inherit the backend's width.
        if (ws.retainedStore().isPresent() || ws.config().providerId().equals("filesystem")) {
            return reader.dependenciesComplete(source, commit) ? Optional.of(source) : Optional.empty();
        }
        return ws.downloads()
                .verify(
                        source,
                        commit.dependencies(),
                        Transfers.width(ws.provider(), ws.config().size()));
    }

    private CommitLog.State indexRetained(
            RetainedStore.Ref root,
            Commit commit,
            ActorId actor,
            long sequence,
            String hash,
            Optional<String> previous,
            List<String> notes,
            String label) {
        PeerHistory history = new PeerHistory(ws);
        try {
            ws.state().transaction(tx -> {
                history.visitRecords(
                        tx,
                        root,
                        encoded -> sql(() -> {
                            Version version = encoded.version();
                            LocalPaths.validate(version.path().value());
                            if (!version.dot().actor().equals(actor)
                                    || version.dot().sequence() != sequence) {
                                throw new FormatException("version dot differs from retained author commit");
                            }
                            for (VersionId parentId : version.parents()) {
                                Version parent = tx.versions().load(parentId).orElseThrow(PendingParent::new);
                                Optional<CommitLog.Entry> authored = tx.commitLog()
                                        .get(parent.dot().actor(), parent.dot().sequence());
                                if (authored.isEmpty() || authored.get().state() != CommitLog.State.INDEXED)
                                    throw new PendingParent();
                                if (!parent.path().equals(version.path())
                                        || !parent.vector().isBefore(version.vector())
                                        || parent.vector().get(actor) >= sequence) {
                                    throw new InconsistentHistoryException(
                                            "path parent does not causally precede its child");
                                }
                            }
                            validateOperation(tx, version);
                            tx.versions().save(version);
                            if (version.kind() == Kind.FILE) {
                                tx.manifests()
                                        .saveStreaming(
                                                version.id(),
                                                sink -> history.visitSegments(
                                                        tx,
                                                        root,
                                                        version.id(),
                                                        entry -> sql(() -> sink.accept(entry))));
                            }
                        }));
                tx.commitLog()
                        .record(actor, sequence, Optional.of(hash), CommitLog.State.INDEXED, chainDetail(previous));
                if (commit.ownObjects()) tx.authors().ownObjectsFrom(actor, sequence);
                PeerProgress.invalidate(tx);
                return null;
            });
            return CommitLog.State.INDEXED;
        } catch (PendingParent e) {
            return record(
                    actor, sequence, Optional.of(hash), CommitLog.State.PENDING, "a commit it builds on is not here");
        } catch (InconsistentHistoryException | FormatException e) {
            return invalid(actor, sequence, hash, notes, label, "history: " + e.getMessage());
        }
    }

    private static final class PendingParent extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    /** The model's duplicate operation/vector checks, using bounded SQL cursors instead of a whole path history. */
    private static void validateOperation(io.fginc.syncr.state.h2.Tx tx, Version version) throws java.sql.SQLException {
        try (var p = tx.connection()
                .prepareStatement(
                        "SELECT id FROM version WHERE path=? AND actor_id=? AND seq=? AND id<>? FETCH FIRST 1 ROW ONLY")) {
            p.setString(1, version.path().value());
            p.setString(2, version.dot().actor().value());
            p.setLong(3, version.dot().sequence());
            p.setString(4, version.id().value());
            try (var rs = p.executeQuery()) {
                if (rs.next()) throw new InconsistentHistoryException("operation already has another version");
            }
        }
        try (var p = tx.connection()
                .prepareStatement("SELECT v.id FROM version v JOIN version_clock c ON c.version_id=v.id "
                        + "WHERE v.path=? AND c.actor_id=? AND c.counter=? AND v.id<>?")) {
            p.setString(1, version.path().value());
            p.setString(2, version.dot().actor().value());
            p.setLong(3, version.dot().sequence());
            p.setString(4, version.id().value());
            try (var rs = p.executeQuery()) {
                while (rs.next()) {
                    Version known =
                            tx.versions().load(new VersionId(rs.getString(1))).orElseThrow();
                    if (known.vector().equals(version.vector())) {
                        throw new InconsistentHistoryException("vector already belongs to another version");
                    }
                }
            }
        }
    }

    @FunctionalInterface
    private interface SqlAction {
        void run() throws java.sql.SQLException;
    }

    private static void sql(SqlAction action) {
        try {
            action.run();
        } catch (java.sql.SQLException e) {
            throw new EngineException("cannot index retained history", e);
        }
    }

    /** The detail an INDEXED entry carries: which predecessor it followed, so forks are visible. */
    static String chainDetail(Optional<String> previousHash) {
        return "after " + previousHash.orElse("(first)");
    }

    private CommitLog.State invalid(
            ActorId actor, long seq, String hash, List<String> notes, String label, String why) {
        notes.add(label + ": " + why);
        return record(actor, seq, Optional.of(hash), CommitLog.State.INVALID, why);
    }

    private CommitLog.State record(
            ActorId actor, long seq, Optional<String> hash, CommitLog.State state, String detail) {
        ws.state().transaction(tx -> {
            tx.commitLog().record(actor, seq, hash, state, detail);
            if (state == CommitLog.State.INVALID && ws.retainedStore().isPresent()) {
                PeerHistory.reject(tx, actor.value(), seq);
            }
            return null;
        });
        return state;
    }

    /** Missing or short objects are absence: the object may still be on its way, so nothing is judged. */
    private static boolean isAbsence(FormatException e) {
        Throwable cause = e.getCause();
        return cause instanceof StorageException se && se.kind() == FailureKind.NOT_FOUND
                || (e.getMessage() != null
                        && (e.getMessage().startsWith("missing object")
                                || e.getMessage().startsWith("incomplete object")));
    }

    /** Not damage and not an attack: a later version of syncr reads it, so it must stay eligible. */
    static boolean needsUpdate(FormatException e) {
        return e instanceof UnsupportedFormatException unsupported && unsupported.newer();
    }

    /** The commit vouches for other bytes than the storage returned: it is the copy that is wrong, not the commit. */
    private static boolean isDamage(FormatException e) {
        return e.getMessage() != null && e.getMessage().endsWith("does not match its referenced hash");
    }

    static List<ManifestRepository.Entry> toRows(FileManifest manifest) {
        List<ManifestRepository.Entry> rows = new ArrayList<>();
        for (ManifestEntry e : manifest.entries()) {
            rows.add(new ManifestRepository.Entry(
                    e.object().name().encoded(),
                    e.offset(),
                    e.length(),
                    Sha256.hex(e.object().hash())));
        }
        return rows;
    }

    static FileManifest fromRows(Version version, List<ManifestRepository.Entry> rows) {
        List<ManifestEntry> entries = new ArrayList<>();
        for (ManifestRepository.Entry r : rows) {
            entries.add(new ManifestEntry(
                    new ObjectRef(Identifier.parse(r.objectName()), Sha256.fromHex(r.objectHashHex())),
                    r.offset(),
                    r.length()));
        }
        return new FileManifest(
                version.content().length(), Sha256.fromHex(version.content().digest()), entries);
    }

    /** Polls once, then returns the knowledge held in the database. */
    public Index index() {
        poll();
        return snapshot();
    }

    static Map<RepositoryPath, Version> presented(Map<RepositoryPath, PathHistory> histories) {
        Map<RepositoryPath, Version> out = new TreeMap<>();
        histories.forEach((path, history) ->
                Projection.of(history.heads()).normalPath().ifPresent(head -> out.put(path, head.representative())));
        return out;
    }

    /** Fetch object addresses only for the file being restored, including zero-length files. */
    Optional<FileManifest> manifest(Version version) {
        List<ManifestRepository.Entry> rows = ws.state().reader().manifest(version.id());
        if (rows.isEmpty() && version.content().length() != 0) return Optional.empty();
        return Optional.of(fromRows(version, rows));
    }

    /** Complete retained history, including old file manifests, for operations that need it. */
    public Index snapshot() {
        var snapshot = ws.state().reader().snapshot();
        Map<VersionId, FileManifest> manifests = new HashMap<>();
        for (PathHistory history : snapshot.histories().values()) {
            for (Version v : history.versions()) {
                if (v.kind() == Kind.FILE) {
                    var rows = snapshot.manifests().getOrDefault(v.id(), List.of());
                    if (!rows.isEmpty() || v.content().length() == 0) {
                        manifests.put(v.id(), fromRows(v, rows));
                    }
                }
            }
        }
        List<IndexedCommit> commits = new ArrayList<>();
        for (CommitLog.Entry e : snapshot.commits()) {
            if (e.state() == CommitLog.State.INDEXED) {
                commits.add(new IndexedCommit(
                        Identifier.parse(e.actor().value()),
                        e.seq(),
                        e.wireHash().orElse("")));
            }
        }
        return new Index(snapshot.histories(), manifests, commits);
    }

    /** Ingests one complete retained commit without enumerating any peer or provider history. */
    @SuppressWarnings("try")
    public CommitLog.State ingestExact(RetainedStore.Ref ref) {
        RetainedStore retained = ws.retainedStore().orElseThrow(() -> new EngineException("peer root required"));
        if (!ref.key().namespace().startsWith("commits/")
                || ref.B() != ws.config().size().b()) {
            throw new EngineException("expected an exact retained commit reference");
        }
        Identifier actor = Identifier.parse(ref.key().namespace().split("/")[1]);
        long sequence = Long.parseLong(ref.key().name());
        // openExact admits only an eligible root, and verifies its immutable bytes.
        try (var ignored = retained.openExact(ref)) {
            Optional<CommitLog.Entry> existing = ws.state().reader().commit(new ActorId(actor.encoded()), sequence);
            if (existing.isPresent()) {
                CommitLog.Entry entry = existing.get();
                if (entry.wireHash().isPresent() && !entry.wireHash().get().equals(ref.hash())) {
                    throw new EngineException("different immutable commit already known");
                }
                if (entry.state() == CommitLog.State.INDEXED || entry.state() == CommitLog.State.INVALID) {
                    return entry.state();
                }
            }
            return ingest(actor, new ActorId(actor.encoded()), sequence, new ArrayList<>(), ref);
        } catch (java.io.IOException e) {
            throw new EngineException("cannot verify retained commit", e);
        }
    }

    static String commitName(long seq) {
        return ObjectSealer.commitName(seq);
    }
}
