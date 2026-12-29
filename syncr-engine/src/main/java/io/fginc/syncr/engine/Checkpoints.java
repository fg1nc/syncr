package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.format.Changeset;
import io.fginc.syncr.format.ChangesetRecord;
import io.fginc.syncr.format.Checkpoint;
import io.fginc.syncr.format.ObjectRef;
import io.fginc.syncr.format.ObjectSealer;
import io.fginc.syncr.format.RepositoryReader;
import io.fginc.syncr.format.RepositoryWriter;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.InconsistentHistoryException;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.PathHistory;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.state.h2.AuthorHistory;
import io.fginc.syncr.state.h2.CommitLog;
import io.fginc.syncr.state.h2.ManifestRepository;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Checkpoints (SYN-026). Every device writes its own: the record of each
 * version it published, up to one of its commits. A client reads it in place
 * of the commits it covers, when it has indexed nothing yet or when the
 * storage no longer holds a commit that a later one follows.
 *
 * <p>A checkpoint speaks for its author alone and is signed by it. It is
 * checked against what this device already knows of that author, and refused
 * as a whole when anything differs. The commits it covers stay on the
 * storage, so a refused one costs a longer replay and nothing else.
 */
public final class Checkpoints {

    /** How many commits a device publishes before its next checkpoint is due. */
    public static final int COMMITS_BETWEEN_CHECKPOINTS = 50;

    /** Adoption writes one local row per covered commit; a longer history is replayed instead. */
    static final long MAX_COVERED_COMMITS = 100_000;

    /** Every checkpoint on the storage, those of syncr 0.4 included, for a walk over what is still in use. */
    record Scan(List<Available> available, Map<ObjectKey, ObjectRef> roots, int unreadable, List<String> notes) {}

    /** {@code objects} is zero when the latest checkpoint already covered everything this device published. */
    public record Written(Identifier actor, long number, long lastSeq, int versions, int objects) {}

    public record Available(Checkpoint checkpoint, String wireHash) {}

    /** A valid checkpoint with its versions, ready to be indexed. */
    private record Candidate(ActorId author, Checkpoint checkpoint, String wireHash, List<ChangesetRecord> records) {
        String label() {
            return Checkpoints.label(checkpoint.subject(), checkpoint.number());
        }
    }

    /** Why a checkpoint cannot stand in for the commits it covers. */
    private static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;

        Refused(String why) {
            super(why);
        }
    }

    private final Workspace ws;

    public Checkpoints(Workspace ws) {
        this.ws = ws;
    }

    private static String label(Identifier subject, long number) {
        return subject.encoded().substring(0, 6) + "/" + number;
    }

    /**
     * The history this client can vouch for: each actor's latest commit with nothing pending or refused
     * before it. A commit is indexed only after the predecessor it names, so a missing sequence number is
     * one its author never published. Commits known through a checkpoint carry no hash, and the frontier
     * passes over them to the ones that do.
     */
    Map<ActorId, CommitLog.Entry> frontier() {
        Map<ActorId, List<CommitLog.Entry>> byActor = new TreeMap<>(Comparator.comparing(ActorId::value));
        for (CommitLog.Entry e : ws.state().transaction(tx -> tx.commitLog().all())) {
            byActor.computeIfAbsent(e.actor(), a -> new ArrayList<>()).add(e);
        }
        Map<ActorId, CommitLog.Entry> out = new LinkedHashMap<>();
        byActor.forEach((actor, entries) -> last(entries).ifPresent(last -> out.put(actor, last)));
        return out;
    }

    /** {@code entries} is one actor's log, lowest sequence first. */
    private static Optional<CommitLog.Entry> last(List<CommitLog.Entry> entries) {
        CommitLog.Entry last = null;
        for (CommitLog.Entry e : entries) {
            if (e.state() != CommitLog.State.INDEXED) {
                break;
            }
            if (e.wireHash().isPresent()) {
                last = e;
            }
        }
        return Optional.ofNullable(last);
    }

    private Optional<CommitLog.Entry> lastPublished() {
        return last(ws.state().reader().commits(ws.actorId()));
    }

    private AuthorHistory.Entry known(ActorId author) {
        return ws.state().transaction(tx -> tx.authors().get(author));
    }

    /** True when this device published many commits since its latest checkpoint. Reads local state only. */
    public boolean due() {
        long covered = known(ws.actorId())
                .checkpoint()
                .map(AuthorHistory.Checkpoint::lastSeq)
                .orElse(0L);
        return lastPublished().map(CommitLog.Entry::seq).orElse(0L) - covered >= COMMITS_BETWEEN_CHECKPOINTS;
    }

    /** Writes a checkpoint when {@link #due()}; the daemon calls this after it published. */
    public Optional<Written> writeIfDue() {
        return due() ? write() : Optional.empty();
    }

    /**
     * Writes this device's next checkpoint, up to its last published commit; empty when it published nothing.
     * One that was interrupted is finished first, with the bytes it had already prepared.
     */
    public Optional<Written> write() {
        new Members(ws).requireCurrent();
        Optional<CommitLog.Entry> last = lastPublished();
        if (last.isEmpty()) {
            return Optional.empty();
        }
        Optional<AuthorHistory.Checkpoint> before = known(ws.actorId()).checkpoint();
        try {
            long number = before.isPresent() ? before.get().number() + 1 : firstNumber();
            Spool spool = spool(number);
            Optional<List<Spool.Item>> frozen = spool.read();
            if (frozen.isEmpty()) {
                if (before.filter(b -> b.lastSeq() >= last.get().seq()).isPresent()) {
                    return Optional.of(
                            new Written(ws.actor(), number - 1, before.get().lastSeq(), 0, 0));
                }
                requireUnused(new ObjectKey(Checkpoint.namespace(ws.actor()), Checkpoint.name(number)));
                long next = ws.state().lastReserved() + 1;
                requireUnused(
                        new ObjectKey(ObjectSealer.commitNamespace(ws.actor(), next), ObjectSealer.commitName(next)));
                RepositoryWriter.CheckpointSet set = ws.writer()
                        .writeCheckpoint(
                                ws.config().repoId(),
                                ws.descriptor().epoch(),
                                number,
                                before.map(b -> Sha256.fromHex(b.wireHash())),
                                last.get().seq(),
                                Sha256.fromHex(last.get().wireHash().orElseThrow()),
                                ownRecords(last.get().seq()),
                                System.currentTimeMillis());
                spool.discard();
                if (ws.retainedStore().isPresent()) {
                    ws.retainedStore()
                            .get()
                            .checkCaptureSpace(Math.multiplyExact(
                                    (long) set.uploadOrder().size(),
                                    ws.config().size().b()));
                }
                spool.freeze(set.uploadOrder());
                frozen = spool.read();
            }
            Written written = publish(number, before, frozen.orElseThrow());
            spool.discard();
            return Optional.of(written);
        } catch (IOException e) {
            throw new EngineException(
                    "checkpoint not written, what was prepared is kept; free some disk space and run it again", e);
        }
    }

    private Spool spool(long number) {
        return new Spool(
                Config.stateDirectory(ws.root())
                        .resolve("checkpoints")
                        .resolve(ws.actor().encoded()),
                number,
                ws.retainedStore().isPresent());
    }

    /**
     * The number of the first checkpoint: the one being prepared if there is one, else one. Names that syncr
     * 0.4 used under this device's identity are never written again, so it comes after those.
     */
    private long firstNumber() throws IOException {
        long highest = 0;
        for (long number : numbers(ws.actor())) {
            highest = Math.max(highest, number);
        }
        if (highest > 0) {
            if (spool(highest).read().isPresent()) return highest;
            if (ws.reader()
                    .readCheckpoint(ws.fetcher(), ws.actor(), highest)
                    .checkpoint()
                    .isPresent()) {
                throw unknownRecord(new ObjectKey(Checkpoint.namespace(ws.actor()), Checkpoint.name(highest)));
            }
        }
        long number = highest + 1;
        // The retained store can hold a checkpoint that was interrupted before it was offered to anyone.
        while (ws.retainedStore().isPresent()
                && ws.retainedStore()
                        .get()
                        .presence(new ObjectKey(Checkpoint.namespace(ws.actor()), Checkpoint.name(number)))
                        .isPresent()
                && spool(number).read().isEmpty()) {
            number++;
        }
        return number;
    }

    /** A record under a name this device has yet to use was written by it, before its state went back in time. */
    private void requireUnused(ObjectKey key) {
        if (ws.retainedStore().isPresent()) {
            if (ws.retainedStore().get().presence(key).isPresent()) throw unknownRecord(key);
            return;
        }
        try {
            ws.provider().getBytes(key, ws.config().size().b());
        } catch (StorageException e) {
            if (e.kind() == FailureKind.NOT_FOUND) return;
            throw e;
        }
        throw unknownRecord(key);
    }

    private static EngineException unknownRecord(ObjectKey key) {
        return new EngineException("this device published " + key
                + " and does not remember it, so its local state is older than its history; nothing was written."
                + " Run 'syncr repo rebuild <folder> --force' to continue under a new identity (its files stay)");
    }

    private List<ChangesetRecord> ownRecords(long lastSeq) {
        ActorId self = ws.actorId();
        return ws.state().transaction(tx -> {
            List<ChangesetRecord> out = new ArrayList<>();
            for (RepositoryPath path : tx.versions().paths()) {
                for (Version v : tx.versions().history(path).versions()) {
                    if (!v.dot().actor().equals(self) || v.dot().sequence() > lastSeq) {
                        continue;
                    }
                    if (v.kind() != Kind.FILE) {
                        out.add(ChangesetRecord.of(v));
                        continue;
                    }
                    List<ManifestRepository.Entry> rows = tx.manifests().load(v.id());
                    out.add(
                            rows.isEmpty() && v.content().length() != 0
                                    ? ChangesetRecord.withoutContent(v)
                                    : ChangesetRecord.of(v, Indexer.fromRows(v, rows)));
                }
            }
            return out;
        });
    }

    /** Sends the frozen objects, reads the checkpoint back as another device would, then remembers it. */
    private Written publish(long number, Optional<AuthorHistory.Checkpoint> before, List<Spool.Item> frozen)
            throws IOException {
        Spool.Item root = frozen.getLast();
        if (root.kind() != io.fginc.syncr.crypto.ObjectKind.CHECKPOINT
                || !root.namespace().equals(Checkpoint.namespace(ws.actor()))
                || !root.name().equals(Checkpoint.name(number))) {
            throw new EngineException("the prepared checkpoint is not number " + number + " of this device");
        }
        Optional<RetainedStore> store = ws.retainedStore();
        List<RetainedStore.Ref> closure = new ArrayList<>();
        for (Spool.Item item : frozen) {
            ObjectKey key = new ObjectKey(item.namespace(), item.name());
            if (store.isPresent()) {
                closure.add(store.get()
                        .installExact(
                                key,
                                ws.config().size().b(),
                                Sha256.hex(item.hash()),
                                io.fginc.syncr.storage.spi.ReplayableSource.of(item.file())));
            } else {
                ConfirmedWrites.put(
                        ws.provider(), key, Files.readAllBytes(item.file()), "checkpoint object " + item.name());
            }
        }
        RepositoryReader.ReadCheckpoint read = ws.reader().readCheckpoint(ws.fetcher(), ws.actor(), number);
        Checkpoint checkpoint = read.checkpoint().orElseThrow();
        if (!checkpoint.repoId().equals(ws.config().repoId())
                || checkpoint.epoch() > ws.epoch()
                || !checkpoint.previousHash().map(Sha256::hex).equals(before.map(AuthorHistory.Checkpoint::wireHash))) {
            throw new EngineException("the prepared checkpoint does not continue the history of this device");
        }
        int versions =
                ws.reader().readCheckpointRecords(ws.fetcher(), checkpoint).size();
        if (store.isPresent()) closure.addAll(retained(store.get(), checkpoint));
        ws.state().transaction(tx -> {
            if (store.isPresent()) {
                RetainedStore.Ref rootRef = closure.get(frozen.size() - 1);
                store.get().advertise(tx, rootRef, closure);
            }
            tx.authors()
                    .checkpoint(
                            ws.actorId(),
                            new AuthorHistory.Checkpoint(number, checkpoint.lastSeq(), Sha256.hex(read.wireHash())));
            return null;
        });
        store.ifPresent(RetainedStore::acknowledge);
        return new Written(ws.actor(), number, checkpoint.lastSeq(), versions, frozen.size());
    }

    /** What a peer needs besides the checkpoint's own pages: its data, the last covered commit, the control records. */
    private List<RetainedStore.Ref> retained(RetainedStore store, Checkpoint checkpoint) throws IOException {
        int b = ws.config().size().b();
        store.verifyRetained();
        List<RetainedStore.Ref> refs = new ArrayList<>();
        for (ObjectRef ref : Changeset.references(checkpoint.changesetRoot(), ws.fetcher(), ws.sealer())) {
            ws.fetcher().fetchVerified(ref);
            refs.add(new RetainedStore.Ref(
                    new ObjectKey(ref.namespace(), ref.name().encoded()), b, Sha256.hex(ref.hash())));
        }
        RetainedStore.Ref last = new RetainedStore.Ref(
                new ObjectKey(
                        ObjectSealer.commitNamespace(ws.actor(), checkpoint.lastSeq()),
                        ObjectSealer.commitName(checkpoint.lastSeq())),
                b,
                Sha256.hex(checkpoint.lastHash()));
        store.openExact(last).close();
        refs.add(last);
        refs.addAll(RetainedClosure.controls(ws, store));
        return refs;
    }

    /** Every checkpoint on the storage that covers one author, latest first for each. */
    public List<Available> available() {
        return scan().available();
    }

    /** Collection must see failed roots, even though adoption may skip them. */
    Scan scan() {
        int unreadable = 0;
        List<String> notes = new ArrayList<>();
        List<Available> out = new ArrayList<>();
        Map<ObjectKey, ObjectRef> roots = new LinkedHashMap<>();
        Set<Identifier> subjects;
        try {
            subjects = subjects();
        } catch (StorageException e) {
            return new Scan(out, roots, 1, List.of("checkpoint enumeration failed: " + e.getMessage()));
        }
        for (Identifier subject : subjects) {
            List<Long> numbers;
            try {
                numbers = numbers(subject);
            } catch (StorageException e) {
                unreadable++;
                notes.add("checkpoint enumeration failed for " + subject + ": " + e.getMessage());
                continue;
            }
            for (long number : numbers) {
                try {
                    RepositoryReader.ReadCheckpoint read = ws.reader().readCheckpoint(ws.fetcher(), subject, number);
                    roots.put(
                            new ObjectKey(Checkpoint.namespace(subject), Checkpoint.name(number)),
                            read.changesetRoot());
                    read.checkpoint()
                            .filter(c -> c.repoId().equals(ws.config().repoId()))
                            .ifPresent(c -> out.add(new Available(c, Sha256.hex(read.wireHash()))));
                } catch (FormatException | StorageException e) {
                    unreadable++;
                    notes.add("checkpoint " + label(subject, number) + " cannot be read: " + e.getMessage());
                }
            }
        }
        return new Scan(List.copyOf(out), roots, unreadable, List.copyOf(notes));
    }

    /** The authors with a checkpoint; none when the storage has no checkpoint at all. */
    private Set<Identifier> subjects() {
        Set<Identifier> out = new TreeSet<>(Comparator.comparing(Identifier::encoded));
        for (String child : listAll(Checkpoint.NAMESPACE).childNamespaces()) {
            try {
                out.add(Identifier.parse(child));
            } catch (FormatException ignored) {
                // not an actor directory; a provider-side stray
            }
        }
        return out;
    }

    /** The numbers under which the storage lists a checkpoint of {@code subject}, highest first. */
    private List<Long> numbers(Identifier subject) {
        TreeSet<Long> out = new TreeSet<>(Comparator.reverseOrder());
        for (String name : listAll(Checkpoint.namespace(subject)).names()) {
            try {
                out.add(Long.parseLong(name));
            } catch (NumberFormatException ignored) {
                // not a checkpoint name
            }
        }
        return List.copyOf(out);
    }

    private ListPage listAll(String namespace) {
        List<String> names = new ArrayList<>();
        List<String> children = new ArrayList<>();
        Optional<String> token = Optional.empty();
        try {
            do {
                ListPage page = ws.provider().list(namespace, token);
                names.addAll(page.names());
                children.addAll(page.childNamespaces());
                token = page.nextToken();
            } while (token.isPresent());
        } catch (StorageException e) {
            if (e.kind() != FailureKind.NOT_FOUND) throw e;
        }
        return new ListPage(names, children, Optional.empty());
    }

    /** For a client that has indexed nothing yet: starts from the checkpoint of every author that has one. */
    boolean adoptIfFresh(List<String> notes) {
        return ws.state().reader().latestSequences().isEmpty() && adopt(subjects(), notes);
    }

    /**
     * For a client that waits for commits the storage does not hold: indexes them from their author's
     * checkpoint. True when it did, and the commits above can then be read.
     */
    boolean adoptMissing(List<String> notes) {
        Set<Identifier> waiting = new TreeSet<>(Comparator.comparing(Identifier::encoded));
        for (CommitLog.Entry e : ws.state().transaction(tx -> tx.commitLog().all())) {
            if (e.state() == CommitLog.State.PENDING && Indexer.PREDECESSOR_MISSING.equals(e.detail())) {
                waiting.add(Identifier.parse(e.actor().value()));
            }
        }
        return adopt(waiting, notes);
    }

    private boolean adopt(Set<Identifier> subjects, List<String> notes) {
        List<Candidate> candidates = new ArrayList<>();
        for (Identifier subject : subjects) {
            candidate(subject, notes).ifPresent(candidates::add);
        }
        if (candidates.isEmpty()) {
            return false;
        }
        Map<RepositoryPath, PathHistory> histories =
                new HashMap<>(ws.state().reader().snapshot().histories());
        boolean adopted = false;
        for (Candidate candidate : candidates) {
            try {
                requireConsistent(histories, candidate);
            } catch (InconsistentHistoryException e) {
                notes.add("checkpoint " + candidate.label() + " ignored: " + e.getMessage());
                histories = new HashMap<>(ws.state().reader().snapshot().histories());
                continue;
            }
            index(candidate);
            adopted = true;
            notes.add("restored checkpoint " + candidate.label() + ": "
                    + candidate.records().size() + " versions, "
                    + candidate.checkpoint().lastSeq() + " commits covered");
        }
        return adopted;
    }

    /** The latest checkpoint of the author that is valid here and covers a commit this device has not indexed. */
    private Optional<Candidate> candidate(Identifier subject, List<String> notes) {
        ActorId author = new ActorId(subject.encoded());
        List<CommitLog.Entry> log = ws.state().reader().commits(author);
        AuthorHistory.Entry known = known(author);
        for (long number : numbers(subject)) {
            String label = label(subject, number);
            try {
                RepositoryReader.ReadCheckpoint read = ws.reader().readCheckpoint(ws.fetcher(), subject, number);
                if (read.checkpoint().isEmpty()) {
                    continue; // from syncr 0.4: the commits it covers are all there
                }
                Checkpoint checkpoint = read.checkpoint().get();
                long indexed = log.stream()
                        .filter(e -> e.seq() <= checkpoint.lastSeq() && e.state() == CommitLog.State.INDEXED)
                        .count();
                if (indexed == checkpoint.lastSeq()) {
                    return Optional.empty();
                }
                requireContinuous(checkpoint, read.wireHash(), known.checkpoint());
                requireAccepted(checkpoint, log, known);
                List<ChangesetRecord> records = ws.reader().readCheckpointRecords(ws.fetcher(), checkpoint);
                requireComplete(checkpoint, records);
                return Optional.of(new Candidate(author, checkpoint, Sha256.hex(read.wireHash()), records));
            } catch (Refused | EngineException | FormatException | StorageException e) {
                if (e instanceof StorageException s && s.kind().isTransient()) throw s;
                notes.add("checkpoint " + label + " ignored: " + e.getMessage());
            }
        }
        return Optional.empty();
    }

    /** Follows the numbers down to the checkpoint this device remembers, or to the one before when it has none. */
    private void requireContinuous(Checkpoint latest, byte[] hash, Optional<AuthorHistory.Checkpoint> remembered)
            throws Refused {
        long floor = remembered.map(AuthorHistory.Checkpoint::number).orElse(Math.max(1, latest.number() - 1));
        if (latest.number() < floor) {
            throw new Refused("this device already read checkpoint " + floor + " of the same author");
        }
        Checkpoint current = latest;
        byte[] currentHash = hash;
        while (current.number() > floor && current.previousHash().isPresent()) {
            RepositoryReader.ReadCheckpoint read;
            try {
                read = ws.reader().readCheckpoint(ws.fetcher(), current.subject(), current.number() - 1);
            } catch (FormatException | StorageException e) {
                if (e instanceof StorageException s && s.kind().isTransient()) throw s;
                throw new Refused("the one before it cannot be read (" + e.getMessage() + ")");
            }
            Checkpoint before = read.checkpoint()
                    .orElseThrow(() -> new Refused("the one before it does not cover the same history"));
            if (!Arrays.equals(read.wireHash(), current.previousHash().get())
                    || before.lastSeq() > current.lastSeq()
                    || before.ownObjectsFrom() < current.ownObjectsFrom()) {
                throw new Refused("it does not continue the one before it");
            }
            current = before;
            currentHash = read.wireHash();
        }
        if (remembered.isPresent()
                && (current.number() != floor
                        || !Sha256.hex(currentHash).equals(remembered.get().wireHash()))) {
            throw new Refused("it does not continue the checkpoint this device already read");
        }
    }

    private void requireAccepted(Checkpoint checkpoint, List<CommitLog.Entry> log, AuthorHistory.Entry known)
            throws Refused {
        if (!checkpoint.repoId().equals(ws.config().repoId())) {
            throw new Refused("it names another repository");
        }
        if (checkpoint.epoch() > ws.epoch()) {
            throw new Refused("it was written after a passphrase change this device has not received");
        }
        if (checkpoint.lastSeq() > MAX_COVERED_COMMITS) {
            throw new Refused("it covers more than " + MAX_COVERED_COMMITS + " commits; they are read one by one");
        }
        if (ws.retirement(checkpoint.subject())
                .filter(retired -> retired.fences(checkpoint.lastSeq(), checkpoint.lastHash()))
                .isPresent()) {
            throw new Refused("it covers commits published after its author was retired");
        }
        if (known.ownObjectsFrom()
                .filter(from -> checkpoint.ownObjectsFrom() > from)
                .isPresent()) {
            throw new Refused("it does not say whose data it uses where the commits do");
        }
        String last = Sha256.hex(checkpoint.lastHash());
        for (CommitLog.Entry e : log) {
            if (e.seq() > checkpoint.lastSeq()) break;
            if (e.state() == CommitLog.State.INVALID) {
                throw new Refused("it covers commit " + e.seq() + ", which was refused: " + e.detail());
            }
            if (e.seq() == checkpoint.lastSeq()
                    && e.wireHash().filter(hash -> !hash.equals(last)).isPresent()) {
                throw new Refused("it names another commit " + e.seq());
            }
        }
        Optional<byte[]> stored = ws.reader().commitHash(ws.fetcher(), checkpoint.subject(), checkpoint.lastSeq());
        if (stored.isPresent() && !Arrays.equals(stored.get(), checkpoint.lastHash())) {
            throw new Refused("the storage holds another commit " + checkpoint.lastSeq());
        }
    }

    /** Every version of the author that this device indexed must be there, unchanged, and every path must be safe. */
    private void requireComplete(Checkpoint checkpoint, List<ChangesetRecord> records) throws Refused {
        Map<VersionId, Version> covered = new HashMap<>();
        for (ChangesetRecord record : records) {
            LocalPaths.validate(record.version().path().value());
            covered.put(record.version().id(), record.version());
        }
        ActorId author = new ActorId(checkpoint.subject().encoded());
        for (Version version : ws.state().transaction(tx -> tx.versions().byAuthor(author, checkpoint.lastSeq()))) {
            if (!version.equals(covered.get(version.id()))) {
                throw new Refused(
                        "it leaves out or changes a version of " + version.path() + " that this device already has");
            }
        }
    }

    /** Adds the versions to {@code histories}, which throws when they contradict what is there. */
    private static void requireConsistent(Map<RepositoryPath, PathHistory> histories, Candidate candidate) {
        for (ChangesetRecord record : candidate.records()) {
            histories.computeIfAbsent(record.version().path(), PathHistory::new).add(record.version());
        }
    }

    private void index(Candidate candidate) {
        Checkpoint checkpoint = candidate.checkpoint();
        ws.state().transaction(tx -> {
            for (ChangesetRecord record : candidate.records()) {
                if (tx.versions().save(record.version()) && record.manifest().isPresent()) {
                    tx.manifests()
                            .save(
                                    record.version().id(),
                                    Indexer.toRows(record.manifest().get()));
                }
            }
            Map<Long, CommitLog.Entry> log = new HashMap<>();
            for (CommitLog.Entry e : tx.commitLog().byActor(candidate.author())) log.put(e.seq(), e);
            for (long seq = 1; seq <= checkpoint.lastSeq(); seq++) {
                CommitLog.Entry entry = log.get(seq);
                if (entry != null && entry.state() == CommitLog.State.INDEXED) continue;
                Optional<String> hash = seq == checkpoint.lastSeq()
                        ? Optional.of(Sha256.hex(checkpoint.lastHash()))
                        : entry == null ? Optional.empty() : entry.wireHash();
                tx.commitLog()
                        .record(
                                candidate.author(),
                                seq,
                                hash,
                                CommitLog.State.INDEXED,
                                "covered by checkpoint " + candidate.label());
            }
            tx.authors()
                    .checkpoint(
                            candidate.author(),
                            new AuthorHistory.Checkpoint(
                                    checkpoint.number(), checkpoint.lastSeq(), candidate.wireHash()));
            tx.authors().ownObjectsFrom(candidate.author(), checkpoint.lastSeq() + 1);
            return null;
        });
    }
}
