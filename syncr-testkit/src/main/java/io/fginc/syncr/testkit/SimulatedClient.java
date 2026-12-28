package io.fginc.syncr.testkit;

import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.Attributes;
import io.fginc.syncr.model.Content;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.LocalAuthor;
import io.fginc.syncr.model.Operations;
import io.fginc.syncr.model.PathHistory;
import io.fginc.syncr.model.Projection;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * One client playing PROTOCOL.md sections 6 and 7 at the model level:
 * versions descend from the presented head the client materialized, each
 * version is frozen into a commit object before upload, uploads retry with
 * identical bytes after an ambiguous outcome, discovery lists the whole
 * namespace and skips nothing it cannot yet read, and every durable step is a
 * crash point. Fields marked durable survive a crash; the rest is recomputed.
 */
public class SimulatedClient {

    public static final String COMMITS = "commits";
    /** Commits in the simulation are small; anything larger is a fault. */
    private static final int MAX_COMMIT_BYTES = 1 << 20;

    protected final int id;
    protected final ActorId actor;
    protected final LocalAuthor author;
    protected final StorageProvider provider;
    protected final CrashPoints crashPoints;

    // Durable state.
    protected final Map<RepositoryPath, PathHistory> histories = new TreeMap<>();
    protected final Set<String> seenCommits = new TreeSet<>();
    protected final Deque<PendingCommit> outbox = new ArrayDeque<>();
    private final Random names;

    /** A frozen commit awaiting publication: its bytes never change across retries. */
    protected record PendingCommit(ObjectKey key, byte[] bytes) {}

    /** Decides whether the client dies at a named durable boundary. */
    public interface CrashPoints {
        void maybeCrash(String point);
    }

    public SimulatedClient(int id, StorageProvider provider, CrashPoints crashPoints, long seed) {
        this.id = id;
        this.actor = new ActorId("c" + id);
        this.author = new LocalAuthor(actor);
        this.provider = provider;
        this.crashPoints = crashPoints;
        this.names = new Random(seed);
    }

    public int id() {
        return id;
    }

    public Map<RepositoryPath, Set<String>> headsByPath() {
        Map<RepositoryPath, Set<String>> out = new LinkedHashMap<>();
        histories.forEach((path, history) -> {
            if (history.versions().isEmpty()) {
                return; // a no-op delete or resolve may have touched the path without a version
            }
            Set<String> heads = new TreeSet<>();
            history.heads().forEach(v -> heads.add(v.id().value()));
            out.put(path, heads);
        });
        return out;
    }

    /** A fingerprint of durable state, used to detect quiescence. */
    public String signature() {
        int versions =
                histories.values().stream().mapToInt(h -> h.versions().size()).sum();
        return versions + "/" + seenCommits.size() + "/" + outbox.size();
    }

    public boolean hasPendingPublication() {
        return !outbox.isEmpty();
    }

    private PathHistory history(RepositoryPath path) {
        return histories.computeIfAbsent(path, PathHistory::new);
    }

    private Optional<Projection.PresentedHead> materialized(RepositoryPath path) {
        Set<Version> heads = history(path).heads();
        if (heads.isEmpty()) {
            return Optional.empty();
        }
        Projection projection = Projection.of(heads);
        return projection
                .normalPath()
                .or(() -> Optional.of(projection.presented().getFirst()));
    }

    /** Edits the presented normal-path state, or creates the path. */
    public void edit(RepositoryPath path, String text) {
        Content content = new Content("sha256:" + text, text.length());
        Optional<Projection.PresentedHead> base = materialized(path);
        Version version;
        if (base.isEmpty()) {
            version = Operations.create(nextId(), path, author.reserve(), content, Attributes.none());
        } else {
            version = Operations.resolve(
                    nextId(), base.get().members(), reserveAbove(base.get().members()), content, Attributes.none());
        }
        record(version);
    }

    /** Deletes the presented normal-path state; a no-op when nothing is there. */
    public void delete(RepositoryPath path) {
        Optional<Projection.PresentedHead> base = materialized(path);
        if (base.isEmpty() || base.get().isTombstone()) {
            return;
        }
        Version version = Operations.resolve(
                nextId(), base.get().members(), reserveAbove(base.get().members()), null, Attributes.none());
        record(version);
    }

    /** Explicit resolution naming every head of the path. */
    public void resolve(RepositoryPath path, String text) {
        Set<Version> heads = history(path).heads();
        if (heads.size() < 2) {
            return;
        }
        Content content = new Content("sha256:" + text, text.length());
        Version version = Operations.resolve(nextId(), heads, reserveAbove(heads), content, Attributes.none());
        record(version);
    }

    private Dot reserveAbove(Set<Version> parents) {
        for (Version parent : parents) {
            author.observe(parent.vector());
        }
        return author.reserve();
    }

    private VersionId nextId() {
        return new VersionId(
                actor.value() + "-" + (author.lastReserved() + 1) + "-" + Long.toHexString(names.nextLong()));
    }

    private void record(Version version) {
        history(version.path()).add(version);
        outbox.add(
                new PendingCommit(new ObjectKey(COMMITS, version.id().value()), CommitCodec.encode(List.of(version))));
        crashPoints.maybeCrash("after-record");
    }

    /** Publishes pending commits in order; stops at the first one the provider cannot take yet. */
    public void publish() {
        while (!outbox.isEmpty()) {
            PendingCommit pending = outbox.peek();
            PutOutcome outcome;
            try {
                outcome = provider.put(pending.key(), pending.bytes());
            } catch (StorageException e) {
                return;
            }
            if (outcome == PutOutcome.FAILED) {
                return;
            }
            if (outcome == PutOutcome.UNKNOWN && !readsBackIdentical(pending)) {
                return;
            }
            crashPoints.maybeCrash("after-put");
            outbox.remove();
            seenCommits.add(pending.key().name());
        }
    }

    private boolean readsBackIdentical(PendingCommit pending) {
        try {
            byte[] stored = provider.getBytes(pending.key(), MAX_COMMIT_BYTES);
            if (Arrays.equals(stored, pending.bytes())) {
                return true;
            }
            if (stored.length < pending.bytes().length
                    && Arrays.equals(stored, Arrays.copyOf(pending.bytes(), stored.length))) {
                return false; // still uploading; retry with identical bytes
            }
            throw new StorageException(
                    FailureKind.INTEGRITY_FAILURE,
                    "client bug or hostile store: different bytes under " + pending.key());
        } catch (StorageException e) {
            return false;
        }
    }

    /** Discovers and indexes every commit it can read; unreadable ones stay unseen for the next poll. */
    public void poll() {
        Set<String> names = new LinkedHashSet<>();
        Optional<String> token = Optional.empty();
        try {
            do {
                ListPage page = provider.list(COMMITS, token);
                names.addAll(page.names());
                token = page.nextToken();
            } while (token.isPresent());
        } catch (StorageException e) {
            return;
        }
        for (String name : names) {
            if (seenCommits.contains(name)) {
                continue;
            }
            Optional<List<Version>> decoded;
            try {
                decoded = fetch(new ObjectKey(COMMITS, name));
            } catch (StorageException e) {
                return; // transient failure mid-poll: the next poll starts over
            }
            if (decoded.isEmpty()) {
                continue;
            }
            index(name, decoded.get());
        }
    }

    protected Optional<List<Version>> fetch(ObjectKey key) {
        try {
            return CommitCodec.decode(provider.getBytes(key, MAX_COMMIT_BYTES));
        } catch (StorageException e) {
            if (e.kind() == FailureKind.NOT_FOUND) {
                return Optional.empty();
            }
            throw e;
        }
    }

    /** Indexing the versions and marking the commit seen is one durable step. */
    protected void index(String name, List<Version> versions) {
        crashPoints.maybeCrash("before-index");
        List<Runnable> adds = new ArrayList<>();
        for (Version v : versions) {
            adds.add(() -> history(v.path()).add(v));
        }
        adds.forEach(Runnable::run);
        seenCommits.add(name);
    }
}
