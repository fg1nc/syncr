package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Argon2;
import io.fginc.syncr.crypto.Bootstrap;
import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.KeyHierarchy;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.crypto.SecretBytes;
import io.fginc.syncr.format.MembershipRecord;
import io.fginc.syncr.format.ObjectSealer;
import io.fginc.syncr.format.RepositoryWriter;
import io.fginc.syncr.format.SealedObject;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.state.h2.CommitLog;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.StorageException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Membership epochs and retirement (SYN-027). The trust model is the shared
 * passphrase: whoever holds it is a member, so retiring a device means
 * moving the repository to a new epoch with an independently random epoch
 * root and a new passphrase. {@link #retire} writes the MEMBERSHIP record
 * for the new epoch (sealed under the new keys, carrying the old root so
 * members keep reading history), then a new bootstrap under the new
 * passphrase, then removes the old bootstraps where the provider allows.
 * The retired actor's accepted history ends at the fence recorded for it;
 * anything it publishes later is rejected by every member (Indexer), and
 * it cannot read anything sealed from the new epoch on. A member that
 * still runs with the old passphrase notices the new epoch on its next
 * poll and stops publishing until the passphrase is updated
 * ({@link #newerEpoch}); a member's commits sealed under the old epoch
 * before it noticed stay accepted, since the actor is not fenced.
 */
public final class Members {

    /** One actor as this client knows it. */
    public record Member(
            Identifier actor,
            boolean self,
            Optional<MembershipRecord.Retired> retirement,
            long commits,
            Optional<Integer> lastEpoch) {
        public String status() {
            if (retirement.isPresent()) {
                return "retired in epoch " + retirement.get().epoch() + ", history accepted up to "
                        + retirement.get().lastSeq();
            }
            return self ? "this device" : "member";
        }
    }

    public record Rotated(int epoch, List<Identifier> retired, List<Identifier> retained, List<String> notes) {}

    private final Workspace ws;

    public Members(Workspace ws) {
        this.ws = ws;
    }

    /** Every actor with commits on the store or in the log, plus this device, with its standing. */
    public List<Member> list() {
        Set<Identifier> actors = new LinkedHashSet<>();
        actors.add(ws.actor());
        actors.addAll(new Indexer(ws).actors());
        ws.membership().ifPresent(m -> {
            actors.addAll(m.retained());
            m.retired().forEach(r -> actors.add(r.actor()));
        });
        List<Member> out = new ArrayList<>();
        for (Identifier actor : actors) {
            ActorId id = new ActorId(actor.encoded());
            List<CommitLog.Entry> entries =
                    ws.state().transaction(tx -> tx.commitLog().byActor(id));
            long commits = entries.stream()
                    .filter(e -> e.state() == CommitLog.State.INDEXED)
                    .count();
            Optional<Integer> lastEpoch = entries.stream()
                    .filter(e -> e.state() == CommitLog.State.INDEXED)
                    .mapToLong(CommitLog.Entry::seq)
                    .max()
                    .stream()
                    .boxed()
                    .findFirst()
                    .flatMap(seq -> {
                        try {
                            return Optional.of(ws.reader()
                                    .readCommit(ws.fetcher(), actor, seq)
                                    .commit()
                                    .epoch());
                        } catch (FormatException | StorageException e) {
                            return Optional.empty();
                        }
                    });
            out.add(new Member(actor, actor.equals(ws.actor()), ws.retirement(actor), commits, lastEpoch));
        }
        return out;
    }

    /**
     * The next epoch with a membership record on the store when it is
     * beyond this workspace's, so a client that missed a rotation learns it
     * must not publish. Probed by name with one bounded fetch, so a listing that hides entries
     * cannot hide a rotation. Empty when the store is at this workspace's
     * epoch; a transient failure is reported as the exception it is.
     */
    public Optional<Integer> newerEpoch() {
        int epoch = ws.epoch();
        int observed = EpochAnchor.read(ws.root(), ws.config().repoId()).floor();
        if (observed > epoch) {
            return Optional.of(observed);
        }
        // The immediate successor is sufficient to fence this workspace. Do not let
        // arbitrary provider responses drive an unbounded scan or integer overflow.
        if (epoch < Integer.MAX_VALUE && recordExists(epoch + 1)) {
            ws.observeEpoch(epoch + 1);
            return Optional.of(epoch + 1);
        }
        return Optional.empty();
    }

    /** Destructive work fails closed when the next epoch cannot be checked. */
    void requireCurrentEpoch() {
        Optional<Integer> newer = newerEpoch();
        if (newer.isPresent()) {
            String reason = "repository moved to epoch " + newer.get() + "; reopen with the current passphrase";
            ws.fence(reason);
            throw new EngineException(reason);
        }
    }

    void requireCurrent() {
        Optional<String> refusal = ws.writeRefusal();
        if (refusal.isPresent()) {
            throw new EngineException(refusal.get());
        }
        requireCurrentEpoch();
        if (new Recreation(ws).pointer().isPresent()) {
            String reason = "repository was re-created; maintenance and publication into this one are stopped";
            ws.fence(reason);
            throw new EngineException(reason);
        }
    }

    private boolean recordExists(int epoch) {
        try {
            ws.provider()
                    .getBytes(
                            new ObjectKey(MembershipRecord.NAMESPACE, MembershipRecord.name(epoch)),
                            ws.config().size().b());
            return true;
        } catch (StorageException e) {
            if (e.kind() == FailureKind.NOT_FOUND) {
                return false;
            }
            throw e;
        }
    }

    /**
     * Checks the store and fences the workspace when it moved on; returns the
     * fence reason when it did. A provider that cannot answer leaves the
     * fence as it was: whatever the caller does next fails on its own terms.
     */
    public Optional<String> refreshFence() {
        Optional<Integer> newer;
        try {
            newer = newerEpoch();
        } catch (StorageException e) {
            if (!e.kind().isTransient()) {
                throw e;
            }
            return ws.fenced();
        }
        if (newer.isEmpty()) {
            Optional<io.fginc.syncr.format.RecreatedRecord.Pointer> moved;
            try {
                moved = new Recreation(ws).pointer();
            } catch (StorageException e) {
                if (!e.kind().isTransient()) {
                    throw e;
                }
                return ws.fenced();
            }
            if (moved.isPresent()) {
                String reason =
                        "the repository was re-created as " + moved.get().newRepoId()
                                + "; publication into this one is stopped: run 'syncr repo switch' to move this folder";
                ws.fence(reason);
                return Optional.of(reason);
            }
        }
        if (newer.isPresent()) {
            String reason = "the repository moved to epoch " + newer.get() + " (a device was retired and the"
                    + " passphrase changed); publication is stopped until the new passphrase is entered with"
                    + " 'syncr repo passphrase'";
            ws.fence(reason);
            return Optional.of(reason);
        }
        return ws.fenced();
    }

    /**
     * Moves the repository to the next epoch without {@code actors}. Polls
     * first so each fence is the latest history this client accepted. The
     * new passphrase array is wiped. The workspace keeps its old keys; the
     * caller reopens with the new passphrase.
     */
    public Rotated retire(List<Identifier> actors, char[] newPassphrase) {
        try {
            return retireChecked(actors, newPassphrase);
        } finally {
            java.util.Arrays.fill(newPassphrase, '\0');
        }
    }

    private Rotated retireChecked(List<Identifier> actors, char[] newPassphrase) {
        if (ws.epoch() >= Workspace.MAX_EPOCHS) {
            throw new EngineException(
                    "repository reached the supported epoch limit; re-create it before retiring another device");
        }
        if (actors.isEmpty()) {
            throw new EngineException("name at least one actor to retire");
        }
        for (Identifier actor : actors) {
            if (actor.equals(ws.actor())) {
                throw new EngineException("this device cannot retire itself; run the command on another member");
            }
            if (ws.retirement(actor).isPresent()) {
                throw new EngineException("actor " + actor + " is already retired");
            }
        }
        List<String> notes = new ArrayList<>();
        requireCurrent();
        Indexer.PollReport poll = new Indexer(ws).poll();
        requireCurrent();
        notes.addAll(poll.notes());
        if (poll.notes().stream().anyMatch(n -> n.startsWith("provider unavailable"))) {
            throw new EngineException("cannot retire while the provider is unavailable: "
                    + poll.notes().getFirst());
        }
        int epoch = ws.epoch() + 1;
        Map<ActorId, CommitLog.Entry> frontier = new Checkpoints(ws).frontier();
        List<MembershipRecord.Retired> retired =
                new ArrayList<>(ws.membership().map(MembershipRecord::retired).orElse(List.of()));
        for (Identifier actor : actors) {
            CommitLog.Entry last = frontier.get(new ActorId(actor.encoded()));
            retired.add(new MembershipRecord.Retired(
                    actor,
                    epoch,
                    last == null ? 0 : last.seq(),
                    last == null
                            ? new byte[Sha256.LENGTH]
                            : Sha256.fromHex(last.wireHash().orElseThrow())));
        }
        Set<Identifier> retainedSet = new LinkedHashSet<>();
        retainedSet.add(ws.actor());
        retainedSet.addAll(new Indexer(ws).actors());
        ws.membership().ifPresent(m -> retainedSet.addAll(m.retained()));
        retired.forEach(r -> retainedSet.remove(r.actor()));
        List<Identifier> retained = new ArrayList<>(retainedSet);

        RandomSource random = RandomSource.secure();
        try (SecretBytes newRoot = SecretBytes.adopt(random.bytes(32));
                SecretBytes newRootSecret = SecretBytes.adopt(random.bytes(32));
                SecretBytes previousRoot = currentEpochRoot()) {
            MembershipRecord record = new MembershipRecord(
                    ws.config().repoId(),
                    epoch,
                    ws.actor(),
                    previousRoot.reveal(),
                    retained,
                    retired,
                    System.currentTimeMillis());
            KeyHierarchy newKeys = KeyHierarchy.forEpoch(ws.config().repoId(), newRoot);
            try {
                writeRecordAndBootstrap(record, newKeys, newRoot, newRootSecret, newPassphrase, epoch, random);
            } finally {
                newKeys.close();
                java.util.Arrays.fill(record.previousEpochRoot(), (byte) 0);
            }
        }
        ws.observeEpoch(epoch);
        if (ws.provider().capabilities().delete()) {
            for (int old : Workspace.bootstrapEpochs(ws.provider())) {
                if (old < epoch) {
                    try {
                        ws.provider().delete(Workspace.bootstrapKey(old));
                    } catch (StorageException e) {
                        notes.add("old bootstrap for epoch " + old + " not removed: " + e.getMessage());
                    }
                }
            }
        } else {
            notes.add("the provider cannot delete: the old bootstrap stays, readable with the old passphrase but"
                    + " useless beyond epoch " + (epoch - 1));
        }
        ws.fence("this workspace moved the repository to epoch " + epoch + "; reopen it with the new passphrase");
        List<Identifier> newlyRetired = new ArrayList<>(actors);
        return new Rotated(epoch, newlyRetired, retained, notes);
    }

    private void writeRecordAndBootstrap(
            MembershipRecord record,
            KeyHierarchy newKeys,
            SecretBytes newRoot,
            SecretBytes newRootSecret,
            char[] newPassphrase,
            int epoch,
            RandomSource random) {
        SealedObject sealed = new RepositoryWriter(
                        new ObjectSealer(newKeys, ws.config().size(), random),
                        ws.state().actorKey())
                .writeMembership(record);
        Bootstrap.Descriptor descriptor = new Bootstrap.Descriptor(
                ws.descriptor().version(),
                epoch,
                ws.descriptor().pathPolicy(),
                ws.descriptor().attributeSet(),
                ws.descriptor().initialActor());
        byte[] bootstrap = Bootstrap.create(
                ws.config().size(),
                ws.config().repoId(),
                newRootSecret,
                newRoot,
                descriptor,
                newPassphrase,
                Argon2.Params.recommended(),
                Optional.empty(),
                random);
        // Construct both objects before publishing either one, then require exact readback
        // before old bootstraps may be removed or rotation reported as successful.
        PendingRotation.stage(ws.root(), ws.config(), epoch, sealed.bytes(), bootstrap);
        PendingRotation.resume(ws.root(), ws.config(), ws.provider());
    }

    /** A copy of the current epoch root: the record for the next epoch carries it so members keep reading history. */
    private SecretBytes currentEpochRoot() {
        return SecretBytes.adopt(ws.epochRoot().reveal());
    }
}
