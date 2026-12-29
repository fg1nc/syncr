package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.format.ByteSource;
import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.format.RecreatedRecord;
import io.fginc.syncr.format.RepositoryWriter;
import io.fginc.syncr.format.SealedObject;
import io.fginc.syncr.model.Attributes;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.Operations;
import io.fginc.syncr.model.PathHistory;
import io.fginc.syncr.model.Projection;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Repository re-creation and migration (SYN-035): the guaranteed
 * reclamation path and the way to change the wire size or the keys of a
 * repository. {@link #recreate} creates a fresh repository (a new random
 * namespace beneath the same provider location, a new identifier, its own
 * bootstrap under the given passphrase, epoch 1 and no retired actors)
 * and exports into it, as commits of an exporter actor, every retained
 * version of every path with its parent structure, so heads, retained
 * conflicts, history and tombstones come out as they were. Objects are
 * re-read from the old repository and re-uploaded, which is what re-keys
 * and re-sizes them. Then it leaves a RECREATED pointer in the old
 * repository: members that see it stop publishing there and
 * {@linkplain #switchFolder switch}, joining the new repository under a
 * fresh actor and acknowledging in the old one. {@link #finish} reports
 * known acknowledgements; physical deletion is disabled because a complete
 * all-client roster cannot be proved. A retired device cannot join the new repository
 * when the passphrase changed with it.
 */
public final class Recreation {

    /** Versions per exported commit; bounds the spool and the temporary files of one batch. */
    public static final int BATCH = 256;

    static final String STAGING = "recreate";
    static final String PREVIOUS = "previous.properties";

    public record Plan(
            int paths, int versions, int files, long bytes, int conflicts, int skipped, List<String> notes) {}

    public record Result(
            Config target, Identifier exporter, int commits, int versions, long bytes, List<String> notes) {}

    public record Switched(
            Config target,
            Identifier actor,
            Indexer.PollReport indexed,
            Rebuilder.Report rebuilt,
            Publisher.Outcome published,
            Path previousState) {}

    public record Finished(Set<Identifier> members, Set<Identifier> outstanding, int deleted, boolean done) {}

    private final Workspace ws;

    public Recreation(Workspace ws) {
        this.ws = ws;
    }

    /** The pointer left by a re-creation, if this repository was re-created. */
    public Optional<RecreatedRecord.Pointer> pointer() {
        try {
            RecreatedRecord.Pointer pointer = ws.currentReader().readRecreated(ws.fetcher());
            if (!pointer.repoId().equals(ws.config().repoId()) || pointer.epoch() != ws.epoch()) {
                throw new EngineException("the re-creation pointer belongs to another repository or epoch");
            }
            ws.observeRecreation(pointer.newRepoId());
            return Optional.of(pointer);
        } catch (FormatException e) {
            if (e.getCause() instanceof StorageException se && se.kind() == FailureKind.NOT_FOUND
                    || e.getMessage() != null && e.getMessage().startsWith("missing object")) {
                return Optional.empty();
            }
            throw new EngineException("the re-creation pointer cannot be read: " + e.getMessage(), e);
        }
    }

    /** What an export would carry; {@code headsOnly} drops history and tombstones, keeping every presented head. */
    public Plan plan(boolean headsOnly) {
        Indexer.Index index = new Indexer(ws).snapshot();
        List<String> notes = new ArrayList<>();
        int paths = 0;
        int versions = 0;
        int files = 0;
        long bytes = 0;
        int conflicts = 0;
        int skipped = 0;
        for (Map.Entry<RepositoryPath, PathHistory> e : index.histories().entrySet()) {
            List<Version> chosen = selected(e.getValue(), headsOnly);
            if (chosen.isEmpty()) {
                continue;
            }
            paths++;
            if (!Projection.of(e.getValue().heads()).isSettled()) {
                conflicts++;
            }
            for (Version v : chosen) {
                if (v.kind() == Kind.FILE && index.manifests().get(v.id()) == null) {
                    skipped++;
                    notes.add(e.getKey() + ": version " + v.id() + " has no content any more; not exported");
                    continue;
                }
                versions++;
                if (v.kind() == Kind.FILE) {
                    files++;
                    bytes += v.content().length();
                }
            }
        }
        return new Plan(paths, versions, files, bytes, conflicts, skipped, notes);
    }

    /** The versions of one path to export, parents before children; with {@code headsOnly} the presented heads as roots. */
    static List<Version> selected(PathHistory history, boolean headsOnly) {
        if (headsOnly) {
            List<Version> heads = new ArrayList<>();
            for (Version h : History.causalOrder(history.heads())) {
                if (h.kind() != Kind.TOMBSTONE) {
                    heads.add(h);
                }
            }
            return heads;
        }
        return History.causalOrder(history.versions());
    }

    /**
     * Creates the new repository and exports into it, then points the old
     * one at it. {@code configDir} holds the registry of the folders the new
     * repository must stay out of. The passphrase becomes the new
     * repository's; it is wiped.
     * The caller's folder still runs on the old repository afterwards and
     * {@linkplain #switchFolder switches} like every other member.
     */
    public Result recreate(
            Path configDir,
            char[] passphrase,
            WireSize size,
            boolean headsOnly,
            Providers providers,
            Credentials credentials)
            throws IOException {
        checkCancellation();
        if (ws.retainedStore().isPresent()) {
            throw new EngineException("P2P repository recreation is unsupported; retained history must be preserved");
        }
        Optional<String> refusal = ws.writeRefusal();
        if (refusal.isPresent()) {
            throw new EngineException(refusal.get());
        }
        if (pointer().isPresent()) {
            throw new EngineException("this repository was already re-created; switch this folder instead");
        }
        Path staging = Config.stateDirectory(ws.root()).resolve(STAGING);
        if (Files.exists(staging)) {
            throw new EngineException(
                    staging + " exists from an earlier attempt; remove it (its repository on the store is abandoned)");
        }
        Indexer.PollReport poll = new Indexer(ws).poll();
        List<String> notes = new ArrayList<>(poll.notes());
        if (poll.pending() > 0 || poll.invalid() > 0 || !poll.gaps().none()) {
            throw new EngineException("cannot re-create an incomplete repository view: " + poll.pending()
                    + " pending and " + poll.invalid() + " invalid commits; repair or finish indexing first");
        }
        if (plan(headsOnly).skipped() > 0) {
            throw new EngineException("cannot re-create while selected versions have missing manifests");
        }
        Map<String, String> parent = Workspace.unscope(
                ws.config().providerId(),
                ws.config().providerConfig(),
                ws.config().repoId());
        StorePlacement.requireApart(configDir, ws.root(), ws.config().providerId(), parent, Optional.empty());
        Indexer.Index index = new Indexer(ws).snapshot();
        Path tmp = Files.createTempDirectory(staging.getParent(), STAGING + "-tmp-");
        int commits = 0;
        int versions = 0;
        long bytes = 0;
        Config target;
        Identifier exporter;
        char[] verifyPass = passphrase.clone();
        try (Workspace out =
                Workspace.init(staging, ws.config().providerId(), parent, passphrase, size, providers, credentials)) {
            target = out.config();
            requireDistinct(ws.config(), target);
            exporter = out.actor();
            Publisher publisher = new Publisher(out);
            // A version must carry a sequence above its parent's, so a child never shares a commit with its
            // parent: the export goes in generations, roots first, each generation as one or more commits.
            Map<VersionId, Version> minted = new HashMap<>();
            Set<VersionId> selectedIds = new java.util.HashSet<>();
            List<Map.Entry<RepositoryPath, Version>> remaining = new ArrayList<>();
            for (Map.Entry<RepositoryPath, PathHistory> e : new java.util.TreeMap<>(index.histories()).entrySet()) {
                for (Version v : selected(e.getValue(), headsOnly)) {
                    if (v.kind() == Kind.FILE && index.manifests().get(v.id()) == null) {
                        notes.add(e.getKey() + ": version " + v.id() + " has no content any more; not exported");
                        continue;
                    }
                    selectedIds.add(v.id());
                    remaining.add(Map.entry(e.getKey(), v));
                }
            }
            while (!remaining.isEmpty()) {
                checkCancellation();
                List<Map.Entry<RepositoryPath, Version>> generation = new ArrayList<>();
                for (Map.Entry<RepositoryPath, Version> e : remaining) {
                    boolean ready = e.getValue().parents().stream()
                            .allMatch(pid -> !selectedIds.contains(pid) || minted.containsKey(pid));
                    if (ready) {
                        generation.add(e);
                    }
                }
                if (generation.isEmpty()) {
                    throw new EngineException("the version graph has a cycle; nothing more can be exported");
                }
                remaining.removeAll(generation);
                // One version per path per commit (a commit holds one operation per path), siblings in turn.
                while (!generation.isEmpty()) {
                    List<Map.Entry<RepositoryPath, Version>> batchSource = new ArrayList<>();
                    Set<RepositoryPath> taken = new java.util.HashSet<>();
                    for (Map.Entry<RepositoryPath, Version> e : generation) {
                        if (batchSource.size() < BATCH && taken.add(e.getKey())) {
                            batchSource.add(e);
                        }
                    }
                    generation.removeAll(batchSource);
                    List<RepositoryWriter.Entry> batch = new ArrayList<>();
                    List<Path> temps = new ArrayList<>();
                    Map<VersionId, Version> mintedThisBatch = new HashMap<>();
                    Dot dot = publisher.nextDot();
                    for (Map.Entry<RepositoryPath, Version> e : batchSource) {
                        Version v = e.getValue();
                        List<Version> parents = new ArrayList<>();
                        for (VersionId pid : v.parents()) {
                            Version m = minted.get(pid);
                            if (m != null) {
                                parents.add(m);
                            }
                        }
                        Version fresh;
                        Optional<ByteSource> source = Optional.empty();
                        switch (v.kind()) {
                            case FILE -> {
                                FileManifest manifest = index.manifests().get(v.id());
                                Path temp = tmp.resolve(newId().value());
                                try (OutputStream o = Files.newOutputStream(temp)) {
                                    ws.reader().restore(ws.fetcher(), manifest, o);
                                }
                                temps.add(temp);
                                source = Optional.of(ByteSource.of(temp));
                                fresh = parents.isEmpty()
                                        ? Operations.create(newId(), e.getKey(), dot, v.content(), v.attributes())
                                        : Operations.resolve(newId(), parents, dot, v.content(), v.attributes());
                                bytes += v.content().length();
                            }
                            case DIRECTORY ->
                                fresh = Operations.createDirectory(newId(), e.getKey(), dot, v.attributes());
                            case TOMBSTONE -> {
                                if (parents.isEmpty()) {
                                    continue; // a deletion of nothing exported carries nothing
                                }
                                fresh = Operations.resolve(newId(), parents, dot, null, Attributes.none());
                            }
                            default -> throw new IllegalStateException(v.kind().name());
                        }
                        mintedThisBatch.put(v.id(), fresh);
                        batch.add(new RepositoryWriter.Entry(fresh, source));
                        versions++;
                    }
                    if (!batch.isEmpty()) {
                        commits++;
                        publish(publisher, batch, temps, commits);
                    }
                    minted.putAll(mintedThisBatch);
                }
            }
            // Verify using a clean index, never the state that created the export.
            verifyCopy(tmp, target, verifyPass, providers, credentials, minted.values(), commits);
            notes.add(
                    "Verified " + versions + " exported versions in a distinct repository before publishing the move.");
        } finally {
            java.util.Arrays.fill(verifyPass, (char) 0);
            deleteTree(tmp);
        }
        var finalPoll = new Indexer(ws).poll();
        if (!finalPoll.gaps().none()
                || finalPoll.invalid() != 0
                || finalPoll.pending() != 0
                || !Set.copyOf(index.commits())
                        .equals(Set.copyOf(new Indexer(ws).snapshot().commits()))) {
            throw new EngineException("Source changed during export. No move announced. Stop other writers and retry.");
        }
        checkCancellation();
        new Members(ws).requireCurrent();
        RecreatedRecord.Pointer pointer = new RecreatedRecord.Pointer(
                ws.config().repoId(),
                ws.epoch(),
                ws.actor(),
                System.currentTimeMillis(),
                target.repoId(),
                target.size().b(),
                target.providerId(),
                target.providerConfig());
        put(ws, ws.writer().writeRecreated(pointer), "re-creation pointer");
        ws.observeRecreation(pointer.newRepoId());
        ws.fence("this repository was re-created as " + target.repoId() + "; switch this folder");
        return new Result(target, exporter, commits, versions, bytes, notes);
    }

    private static void requireDistinct(Config source, Config target) {
        if (source.repoId().equals(target.repoId())
                || source.providerId().equals(target.providerId())
                        && source.providerConfig().equals(target.providerConfig())) {
            throw new EngineException("The destination must be a separate repository");
        }
    }

    private static void checkCancellation() throws java.io.InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("Move cancelled");
    }

    private static void verifyCopy(
            Path parent,
            Config target,
            char[] pass,
            Providers providers,
            Credentials credentials,
            java.util.Collection<Version> expected,
            int expectedCommits)
            throws IOException {
        Path scratch = Files.createTempDirectory(parent, "verify-");
        try (Workspace check = Workspace.rejoin(scratch, target, pass, providers, credentials)) {
            var indexer = new Indexer(check);
            var report = indexer.poll();
            if (!report.gaps().none()
                    || report.pending() != 0
                    || report.invalid() != 0
                    || check.fenced().isPresent()) {
                throw new EngineException("Destination history is incomplete or inactive. No switch made.");
            }
            var index = indexer.snapshot();
            if (expectedCommits >= 0 && index.commits().size() != expectedCommits)
                throw new EngineException("Missing or unexpected destination commits");
            for (Version wanted : expected) {
                var history = index.histories().get(wanted.path());
                // Other devices only know old identities, which change during re-keying.
                boolean present = history != null
                        && (expectedCommits >= 0
                                ? history.version(wanted.id())
                                        .filter(wanted::equals)
                                        .isPresent()
                                : history.versions().stream().anyMatch(wanted::samePresentedState));
                if (!present) throw new EngineException("Destination is missing a version of " + wanted.path());
            }
            for (var history : index.histories().values()) {
                for (Version v : history.versions()) {
                    checkCancellation();
                    if (v.kind() != Kind.FILE) continue;
                    var manifest = index.manifests().get(v.id());
                    if (manifest == null) throw new EngineException("Missing destination manifest for " + v.path());
                    check.reader().restore(check.fetcher(), manifest, OutputStream.nullOutputStream());
                }
            }
        } finally {
            java.util.Arrays.fill(pass, (char) 0);
            deleteTree(scratch);
        }
    }

    private static void publish(Publisher publisher, List<RepositoryWriter.Entry> batch, List<Path> temps, int commit)
            throws IOException {
        Publisher.Outcome outcome = publisher.publishEntries(List.copyOf(batch));
        if (!outcome.published()) {
            throw new EngineException(
                    "the export stopped at commit " + commit + ": " + outcome.state() + " " + outcome.notes());
        }
        batch.clear();
        for (Path temp : temps) {
            Files.deleteIfExists(temp);
        }
        temps.clear();
    }

    /**
     * Moves a folder from the re-created repository to the new one: reads
     * the pointer, checks the new passphrase opens the new repository,
     * acknowledges in the old one, sets the old state aside and joins the
     * new repository under a fresh actor, adopting the local files that
     * already hold the presented versions. Both passphrase arrays are wiped.
     * A paused folder stays paused in the new repository, and its local edits
     * are published there when it is resumed.
     */
    public static Switched switchFolder(
            Path configDir,
            Path root,
            char[] oldPassphrase,
            char[] newPassphrase,
            Providers providers,
            Credentials credentials)
            throws IOException {
        Config previous;
        Config target;
        try (Workspace old = Workspace.open(root, oldPassphrase, providers, credentials)) {
            if (old.retainedStore().isPresent()) {
                throw new EngineException("P2P repository switching is unsupported; explicit recovery is required");
            }
            RecreatedRecord.Pointer p = new Recreation(old)
                    .pointer()
                    .orElseThrow(() -> new EngineException("this repository was not re-created; nothing to switch to"));
            target = new Config(p.newRepoId(), new WireSize(p.objectSize()), p.providerId(), p.providerConfig());
            StorePlacement.requireApart(configDir, root, target);
            requireDistinct(old.config(), target);
            var known = new Indexer(old)
                    .snapshot().histories().values().stream()
                            .flatMap(history -> selected(history, true).stream())
                            .toList();
            verifyCopy(Config.stateDirectory(root), target, newPassphrase.clone(), providers, credentials, known, -1);
            checkCancellation();
            put(
                    old,
                    old.writer()
                            .writeRecreatedAck(new RecreatedRecord.Ack(
                                    old.config().repoId(),
                                    old.epoch(),
                                    old.actor(),
                                    System.currentTimeMillis(),
                                    p.newRepoId())),
                    "re-creation acknowledgment");
            previous = old.config();
        }
        boolean paused = Pause.recorded(root);
        SyncPolicy policy = SyncPolicy.load(root);
        Path state = Config.stateDirectory(root);
        Path aside = root.resolve(Config.STATE_DIRECTORY + ".recreated-" + System.currentTimeMillis());
        Files.move(state, aside);
        try (Workspace fresh = Workspace.rejoin(root, target, newPassphrase, providers, credentials)) {
            if (paused) new Pause(root).set();
            if (policy != SyncPolicy.DEFAULT) fresh.changePolicy(policy);
            previous.saveFile(Config.stateDirectory(root).resolve(PREVIOUS));
            Indexer.PollReport poll = new Indexer(fresh).poll();
            Rebuilder.Report rebuilt = new Rebuilder(fresh).rebuild();
            Publisher.Outcome published = paused
                    ? new Publisher.Outcome(Optional.empty(), 0, 0, 0, "PAUSED")
                    : new Publisher(fresh).publish();
            return new Switched(target, fresh.actor(), poll, rebuilt, published, aside);
        }
    }

    /** The configuration of the repository a switched folder came from, kept beside its new state. */
    public static Optional<Config> previous(Path root) {
        Path file = Config.stateDirectory(root).resolve(PREVIOUS);
        return Files.isRegularFile(file)
                ? Optional.of(Config.loadFile(file, file + " is not a configuration"))
                : Optional.empty();
    }

    /**
     * Reports known members that have not switched, on a workspace opened on
     * the old repository. Physical deletion is refused: absence from a provider
     * listing cannot establish that every client has switched.
     */
    public Finished finish(boolean delete) {
        if (delete) {
            throw DestructiveMaintenance.refused();
        }
        RecreatedRecord.Pointer pointer =
                pointer().orElseThrow(() -> new EngineException("this repository was not re-created"));
        Set<Identifier> members = new TreeSet<>(java.util.Comparator.comparing(Identifier::encoded));
        members.addAll(new Indexer(ws).actors());
        ws.state()
                .transaction(tx -> tx.commitLog().all())
                .forEach(e -> members.add(Identifier.parse(e.actor().value())));
        ws.membership().ifPresent(m -> members.addAll(m.retained()));
        ws.membership().ifPresent(m -> m.retired().forEach(r -> members.remove(r.actor())));
        // A scratch actor has no commits and is absent already. A real member
        // running this method must still acknowledge switching before deletion.
        Set<Identifier> acked = new LinkedHashSet<>();
        for (String name : listAll(RecreatedRecord.ACKS).names()) {
            try {
                Identifier actor = Identifier.parse(name);
                if (ws.reader()
                        .readRecreatedAck(ws.fetcher(), actor)
                        .newRepoId()
                        .equals(pointer.newRepoId())) {
                    acked.add(actor);
                }
            } catch (FormatException ignored) {
                // a stray or damaged acknowledgment counts for nothing
            }
        }
        Set<Identifier> outstanding = new TreeSet<>(java.util.Comparator.comparing(Identifier::encoded));
        members.stream().filter(m -> !acked.contains(m)).forEach(outstanding::add);
        return new Finished(members, outstanding, 0, false);
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static void put(Workspace ws, SealedObject object, String what) {
        ConfirmedWrites.put(ws.provider(), new ObjectKey(object.namespace(), object.name()), object.bytes(), what);
    }

    private static VersionId newId() {
        return new VersionId(Identifier.random(RandomSource.secure()).encoded());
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
            if (e.kind() != FailureKind.NOT_FOUND) {
                throw e;
            }
        }
        return new ListPage(names, children, Optional.empty());
    }
}
