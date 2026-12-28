package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.format.MaintenanceRecord;
import io.fginc.syncr.format.SealedObject;
import io.fginc.syncr.state.h2.Outbox;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.StorageException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Maintenance intent and acknowledgement reporting (SYN-028). Known clients
 * acknowledge only when their outboxes are quiet. This remains diagnostic:
 * SYN-031 disables physical sweep because listings cannot prove that every
 * enrolled or newly joining client is known and quiescent.
 */
public final class Maintenance {

    /** Where a sweep stands: the newest intent, who acknowledged it, and who has not. */
    public record Status(
            Optional<MaintenanceRecord.Intent> pending,
            Set<Identifier> acknowledged,
            Set<Identifier> outstanding,
            Set<Identifier> retired) {
        public boolean ready() {
            return pending.isPresent() && outstanding.isEmpty();
        }
    }

    public record Proposed(long seq, int candidates, int candidatesLeftForNextRound, List<String> notes) {}

    public record Swept(
            long seq, int deleted, int becameReachable, int alreadyGone, int checkpointsRemoved, List<String> notes) {}

    private final Workspace ws;

    public Maintenance(Workspace ws) {
        this.ws = ws;
    }

    /** The members whose acknowledgment a sweep needs: everyone known, minus the retired. */
    Set<Identifier> members() {
        Set<Identifier> members = new LinkedHashSet<>();
        members.add(ws.actor());
        members.addAll(new Indexer(ws).actors());
        ws.state()
                .transaction(tx -> tx.commitLog().all())
                .forEach(e -> members.add(Identifier.parse(e.actor().value())));
        ws.membership().ifPresent(m -> members.addAll(m.retained()));
        ws.membership().ifPresent(m -> m.retired().forEach(r -> members.remove(r.actor())));
        return members;
    }

    private long newestIntentSeq() {
        long newest = 0;
        for (String name : listAll(MaintenanceRecord.INTENTS).names()) {
            newest = Math.max(newest, MaintenanceRecord.seqOf(name));
        }
        return newest;
    }

    public Status status() {
        long seq = newestIntentSeq();
        if (seq == 0) {
            return new Status(Optional.empty(), Set.of(), Set.of(), retired());
        }
        MaintenanceRecord.Intent intent;
        try {
            intent = ws.reader().readIntent(ws.fetcher(), seq);
        } catch (FormatException e) {
            throw new EngineException("maintenance intent " + seq + " cannot be read: " + e.getMessage(), e);
        }
        Set<Identifier> acked = new TreeSet<>(java.util.Comparator.comparing(Identifier::encoded));
        for (String name : listAll(MaintenanceRecord.acksNamespace(seq)).names()) {
            try {
                Identifier actor = Identifier.parse(name);
                MaintenanceRecord.Ack ack = ws.reader().readAck(ws.fetcher(), seq, actor);
                if (ack.intentTimestamp() == intent.displayTimestamp()) {
                    acked.add(actor);
                }
            } catch (FormatException ignored) {
                // a stray, damaged or earlier-intent ack counts for nothing
            }
        }
        Set<Identifier> outstanding = new TreeSet<>(java.util.Comparator.comparing(Identifier::encoded));
        for (Identifier member : members()) {
            if (!acked.contains(member)) {
                outstanding.add(member);
            }
        }
        return new Status(Optional.of(intent), acked, outstanding, retired());
    }

    private Set<Identifier> retired() {
        Set<Identifier> out = new LinkedHashSet<>();
        ws.membership().ifPresent(m -> m.retired().forEach(r -> out.add(r.actor())));
        return out;
    }

    /** Marks the store and records what is unreachable now as the next intent; refuses while one is pending. */
    public Proposed propose() {
        new Members(ws).requireCurrent();
        if (newestIntentSeq() != 0) {
            throw new EngineException("a sweep is already proposed; wait for its acknowledgments or sweep it");
        }
        if (ws.fenced().isPresent()) {
            throw new EngineException(ws.fenced().get());
        }
        Collector collector = new Collector(ws);
        Collector.Marked marked = collector.mark();
        List<String> notes = new ArrayList<>(marked.notes());
        if (marked.unreadable() > 0) {
            throw new EngineException("not proposing: " + marked.unreadable()
                    + " commits or checkpoints could not be read fully; fix or wait, then run again");
        }
        Set<ObjectKey> candidates = Collector.unreachable(collector.onStore(), marked);
        int capacity = MaintenanceRecord.capacity(ws.config().size().payloadCapacity());
        List<Identifier> named = new ArrayList<>();
        for (ObjectKey key : candidates) {
            if (named.size() >= capacity) {
                break;
            }
            named.add(Identifier.parse(key.name()));
        }
        long seq = highestEverProposed() + 1;
        MaintenanceRecord.Intent intent = new MaintenanceRecord.Intent(
                ws.config().repoId(), ws.epoch(), ws.actor(), seq, System.currentTimeMillis(), named);
        put(ws.writer().writeIntent(intent), "maintenance intent");
        return new Proposed(seq, named.size(), candidates.size() - named.size(), notes);
    }

    /**
     * Intents are numbered above every acknowledgment namespace ever seen,
     * so a resumed or repeated sweep never reuses a number whose acks a
     * slow member might still be writing.
     */
    private long highestEverProposed() {
        long newest = newestIntentSeq();
        for (String child : listAll(MaintenanceRecord.ACKS).childNamespaces()) {
            newest = Math.max(newest, MaintenanceRecord.seqOf(child));
        }
        return newest;
    }

    /**
     * Acknowledges the pending intent when this client has no publication
     * in flight; called after every poll and publication. Returns a note
     * when something was done or is holding the acknowledgment back.
     */
    public Optional<String> acknowledgeIfQuiet() {
        if (ws.writeRefusal().isPresent()) {
            return Optional.empty();
        }
        long seq;
        try {
            seq = newestIntentSeq();
        } catch (StorageException e) {
            if (e.kind().isTransient()) {
                return Optional.empty();
            }
            throw e;
        }
        if (seq == 0) {
            return Optional.empty();
        }
        ObjectKey mine =
                new ObjectKey(MaintenanceRecord.acksNamespace(seq), ws.actor().encoded());
        try {
            ws.provider().getBytes(mine, ws.config().size().b());
            return Optional.empty(); // already acknowledged
        } catch (StorageException e) {
            if (e.kind() != FailureKind.NOT_FOUND) {
                throw e;
            }
        }
        List<Outbox.Job> unfinished = ws.state().transaction(tx -> tx.outbox().unfinished());
        if (!unfinished.isEmpty()) {
            return Optional.of("sweep " + seq + " not acknowledged: publication "
                    + unfinished.getFirst().dot().sequence() + " is in flight ("
                    + unfinished.getFirst().state() + ")");
        }
        MaintenanceRecord.Intent intent;
        try {
            intent = ws.reader().readIntent(ws.fetcher(), seq);
        } catch (FormatException e) {
            return Optional.of(
                    "sweep " + seq + " not acknowledged: its intent cannot be read (" + e.getMessage() + ")");
        }
        MaintenanceRecord.Ack ack = new MaintenanceRecord.Ack(
                ws.config().repoId(),
                ws.epoch(),
                ws.actor(),
                seq,
                System.currentTimeMillis(),
                ws.state().lastReserved(),
                intent.displayTimestamp());
        put(ws.writer().writeAck(ack), "maintenance ack");
        return Optional.of("acknowledged sweep " + seq + ": nothing in flight here");
    }

    /**
     * Physical sweep is disabled until complete membership and all-writer
     * quiescence can be proven independently of provider listings.
     */
    public Swept sweep() {
        throw DestructiveMaintenance.refused();
    }

    private void put(SealedObject object, String what) {
        ObjectKey key = new ObjectKey(object.namespace(), object.name());
        ConfirmedWrites.put(ws.provider(), key, object.bytes(), what);
    }

    public static String names(Set<Identifier> actors) {
        List<String> out = new ArrayList<>();
        actors.forEach(a -> out.add(a.encoded().substring(0, 8)));
        return String.join(", ", out);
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
