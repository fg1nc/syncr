package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.format.Changeset;
import io.fginc.syncr.format.Commit;
import io.fginc.syncr.format.ObjectRef;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.StorageException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Reachability and candidate-age reporting (SYN-028). Every observed or durably
 * known commit and every readable checkpoint is a root. Unreadable roots make
 * the mark incomplete. SYN-031 disables physical deletion: elapsed time and
 * stale provider listings cannot prove that no writer still needs an object.
 */
public final class Collector {

    /** How long an object must stay unreferenced before it may be deleted. */
    public static final Duration GRACE = Duration.ofDays(7);

    /** A publication older than this re-uploads its spooled objects before publishing its root. */
    public static final Duration REVERIFY_AFTER = GRACE.dividedBy(2);

    public record Report(
            int commitsWalked,
            int checkpointsWalked,
            int unreadable,
            int objectsOnStore,
            int reachable,
            int candidates,
            int newCandidates,
            int deletable,
            int deleted,
            List<String> notes) {
        public long bytes(int objectSize, int count) {
            return (long) objectSize * count;
        }
    }

    private final Workspace ws;
    private final java.util.function.Supplier<Instant> clock;
    private final Duration grace;

    public Collector(Workspace ws) {
        this(ws, Instant::now, GRACE);
    }

    Collector(Workspace ws, java.util.function.Supplier<Instant> clock, Duration grace) {
        this.ws = ws;
        this.clock = clock;
        this.grace = grace;
    }

    /** Everything the store's commits and checkpoints reach, plus how many roots were walked or unreadable. */
    record Marked(Set<ObjectKey> reachable, int commits, int checkpoints, int unreadable, List<String> notes) {}

    Marked mark() {
        Set<ObjectKey> reachable = new HashSet<>();
        List<String> notes = new ArrayList<>();
        int commits = 0;
        int checkpoints = 0;
        int unreadable = 0;
        Indexer indexer = new Indexer(ws);
        for (Identifier actor : indexer.actors()) {
            for (long seq : indexer.commitSequences(actor)) {
                try {
                    Commit commit =
                            ws.reader().readCommit(ws.fetcher(), actor, seq).commit();
                    commit.dependencies().forEach(ref -> reachable.add(key(ref)));
                    Changeset.references(commit.changesetRoot(), ws.fetcher(), ws.sealer())
                            .forEach(ref -> reachable.add(key(ref)));
                    commits++;
                } catch (FormatException | StorageException e) {
                    unreadable++;
                    notes.add("commit " + actor.encoded().substring(0, 6) + "/" + seq + " not fully readable ("
                            + e.getMessage() + "); its objects are protected by the grace period only");
                }
            }
        }
        Checkpoints.Scan checkpointScan = new Checkpoints(ws).scan();
        unreadable += checkpointScan.unreadable();
        notes.addAll(checkpointScan.notes());
        List<Checkpoints.Available> all = checkpointScan.available();
        for (Checkpoints.Available a : all) {
            try {
                Changeset.references(a.checkpoint().changesetRoot(), ws.fetcher(), ws.sealer())
                        .forEach(ref -> reachable.add(key(ref)));
                checkpoints++;
            } catch (FormatException | StorageException e) {
                unreadable++;
                notes.add("checkpoint " + a.actor().encoded().substring(0, 6) + "/" + a.seq() + " not fully readable: "
                        + e.getMessage());
            }
        }
        return new Marked(reachable, commits, checkpoints, unreadable, notes);
    }

    private static io.fginc.syncr.state.h2.GcCandidates.Key stateKey(ObjectKey key) {
        return new io.fginc.syncr.state.h2.GcCandidates.Key(key.namespace(), key.name());
    }

    private static ObjectKey key(ObjectRef ref) {
        return new ObjectKey(ref.namespace(), ref.name().encoded());
    }

    /** Every object under {@code objects/} the store lists right now. */
    Set<ObjectKey> onStore() {
        Set<ObjectKey> onStore = new TreeSet<>(java.util.Comparator.comparing(ObjectKey::toString));
        for (String prefix : listAll("objects").childNamespaces()) {
            String namespace = "objects/" + prefix;
            listAll(namespace).names().forEach(name -> onStore.add(new ObjectKey(namespace, name)));
        }
        return onStore;
    }

    /** What is on the store and not reached by any commit or checkpoint, in listing order. */
    static Set<ObjectKey> unreachable(Set<ObjectKey> onStore, Marked marked) {
        Set<ObjectKey> candidates = new LinkedHashSet<>();
        for (ObjectKey key : onStore) {
            if (!marked.reachable().contains(key)) {
                candidates.add(key);
            }
        }
        return candidates;
    }

    /**
     * Reports reachability and candidate ages. Physical deletion is refused because
     * the provider contract cannot prove a complete membership view or quiescence.
     */
    public Report run(boolean delete) {
        if (delete) {
            if (ws.retainedStore().isPresent()) {
                throw new EngineException("P2P retains all history; physical garbage collection is refused");
            }
            throw DestructiveMaintenance.refused();
        }
        Marked marked = mark();
        Instant now = clock.get();
        Set<ObjectKey> onStore = onStore();
        Set<ObjectKey> candidates = unreachable(onStore, marked);
        Map<ObjectKey, Instant> known = new java.util.HashMap<>();
        ws.state()
                .transaction(tx -> tx.gcCandidates().all())
                .forEach((k, t) -> known.put(new ObjectKey(k.namespace(), k.name()), t));
        int fresh = 0;
        List<ObjectKey> deletable = new ArrayList<>();
        for (ObjectKey key : candidates) {
            Instant firstSeen = known.get(key);
            if (firstSeen == null) {
                fresh++;
            } else if (!firstSeen.plus(grace).isAfter(now)) {
                deletable.add(key);
            }
        }
        ws.state().transaction(tx -> {
            Set<io.fginc.syncr.state.h2.GcCandidates.Key> keys = new HashSet<>();
            candidates.forEach(c -> keys.add(stateKey(c)));
            tx.gcCandidates().retainOnly(keys);
            for (ObjectKey key : candidates) {
                tx.gcCandidates().noticed(stateKey(key), now);
            }
            return null;
        });
        List<String> notes = new ArrayList<>(marked.notes());
        return new Report(
                marked.commits(),
                marked.checkpoints(),
                marked.unreadable(),
                onStore.size(),
                marked.reachable().size(),
                candidates.size(),
                fresh,
                deletable.size(),
                0,
                notes);
    }

    private ListPage listAll(String namespace) {
        List<String> names = new ArrayList<>();
        List<String> children = new ArrayList<>();
        Optional<String> token = Optional.empty();
        do {
            ListPage page = ws.provider().list(namespace, token);
            names.addAll(page.names());
            children.addAll(page.childNamespaces());
            token = page.nextToken();
        } while (token.isPresent());
        return new ListPage(names, children, Optional.empty());
    }
}
