package io.fginc.syncr.model.reclaim;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * An explicit-state model of storage reclamation: every order in which up to three devices can
 * publish, read, tidy their own history, delete, crash, come back from a backup and be retired.
 * {@link #explore} visits each reachable state once and stops at the first one that loses data.
 *
 * <p>The model follows one path of one repository. A commit carries one version and creates one
 * data object; it may also borrow the objects of an earlier version. A device never has to take a
 * step, and reads one record at a time, so a device that is offline and a listing that hides or
 * delays anything are the runs in which the corresponding step does not happen. Reads by exact name
 * are truthful: that is the one property of the storage the protocol relies on.
 *
 * <p>{@link Flaw} removes one rule at a time. The tests use it to show that the search finds the
 * failure each rule prevents, and that its silence on the complete protocol means something.
 */
final class ReclaimModel {

    /** One rule of the protocol, taken away. */
    enum Flaw {
        /** Anyone deletes what no published commit refers to, once every author of one has agreed. */
        COLLECT_WHEN_KNOWN_AUTHORS_AGREE,
        /** The same with a perfect list of devices: all of them have agreed. */
        COLLECT_WHEN_ALL_AGREE,
        /** A commit borrows objects that another device uploaded; that device keeps what it knows to be borrowed. */
        BORROW_FROM_OTHERS,
        /** A commit borrows objects of a version its author has already given up. */
        BORROW_FROM_FREED,
        /** Objects are deleted before the checkpoint that gives them up is on the storage. */
        DELETE_BEFORE_CHECKPOINT,
        /** A device decides what its checkpoint gives up without looking for a new epoch. */
        NO_EPOCH_CHECK,
        /** A retirement cuts the history where the retiring device last saw it. */
        FENCE_FROM_OWN_VIEW,
        /** A device does not look on the storage for records of its own that it does not remember. */
        NO_IDENTITY_CHECK
    }

    /**
     * What a run may contain.
     *
     * @param commits how many commits may be started, over all devices; at most {@link #COMMITS}
     * @param checkpoints how many checkpoints may be started; at most {@link #CHECKPOINTS}
     * @param authors which devices may edit, as a bit mask. A device that does not edit, tidy or retire cannot
     *     change the storage and is left out of the run
     * @param established device 0's first commit is on the storage and known to devices 0 and 1
     * @param retirement device 1 may retire device 0
     * @param backup which device may be put back once to any earlier state of its own, or -1
     */
    record Scope(int commits, int checkpoints, int authors, boolean established, boolean retirement, int backup) {
        Scope {
            if (commits > COMMITS || checkpoints > CHECKPOINTS || backup >= DEVICES) {
                throw new IllegalArgumentException("scope exceeds the size of a state");
            }
        }
    }

    /** What went wrong and the steps that led there. */
    record Violation(String what, List<String> steps) {}

    /** @param violation empty when every reachable state was visited and none lost data */
    record Result(int states, Set<Step> taken, Optional<Violation> violation) {}

    /** The kinds of step, so that a test can check that a scope exercises what it is meant to. */
    enum Step {
        PREPARE,
        UPLOAD,
        CHECK,
        LAND,
        LEARN_COMMIT,
        LEARN_CHECKPOINT,
        APPLY,
        CHECKPOINT_START,
        CHECKPOINT_LAND,
        CONFIRM,
        DELETE_DATA,
        DELETE_ROOT,
        CRASH,
        SNAPSHOT,
        RESTORE,
        NEW_IDENTITY,
        CLOSE_EPOCH,
        FENCE,
        LEARN_FENCE,
        AGREE,
        COLLECT
    }

    static final int DEVICES = 3;
    static final int COMMITS = 5;
    static final int CHECKPOINTS = 3;
    private static final int RETIRED = 0;
    private static final int RETIRER = 1;
    private static final int NONE = -1;

    // A state is one byte array. Sets of commits, versions and data objects are bit masks: commit i
    // carries version i and creates object i.
    private static final int CREATED = 0;
    private static final int STORED = 1;
    private static final int EPOCH = 2; // 0 open, 1 a new epoch exists, 2 its fence exists too
    private static final int ACCEPTED = 3; // commits of the retired device inside the fence
    private static final int RESTORABLE = 4; // 0 no snapshot yet, 1 taken, 2 used
    private static final int COMMIT = 5;
    private static final int COMMIT_SIZE = 6;
    private static final int AUTHOR = 0;
    private static final int SEQ = 1;
    private static final int PREDECESSOR = 2;
    private static final int PARENTS = 3;
    private static final int REFS = 4;
    private static final int ROOT = 5; // bits: 1 landed, 2 deleted, 4 landed after the epoch closed

    private static final int CHECKPOINT = COMMIT + COMMITS * COMMIT_SIZE;
    private static final int CHECKPOINT_SIZE = 7;
    private static final int SIGNER = 0; // device + 1, 0 when the slot is free
    private static final int NUMBER = 1;
    private static final int SUBJECT = 2;
    private static final int COVERS = 3;
    private static final int KEEPS = 4;
    private static final int LANDED = 5;
    private static final int WRITTEN_IN = 6; // the epoch stage its signer had seen

    private static final int DEVICE = CHECKPOINT + CHECKPOINTS * CHECKPOINT_SIZE;
    private static final int DEVICE_SIZE = 11;
    private static final int KNOWN = 0;
    private static final int APPLIED = 1;
    private static final int LAST_SEQ = 2;
    private static final int LAST_NUMBER = 3;
    private static final int PENDING = 4;
    private static final int PENDING_STAGE = 5; // 1 prepared, 2 uploaded, 3 checked
    private static final int SWEEP = 6;
    private static final int SWEEP_STAGE = 7; // 1 decided, 2 landed, 3 confirmed
    private static final int SEEN_EPOCH = 8;
    private static final int GONE = 9;
    private static final int AGREED = 10;

    private static final int SAVED = DEVICE + DEVICES * DEVICE_SIZE;
    private static final int SIZE = SAVED + DEVICE_SIZE;

    private final Scope scope;
    private final Set<Flaw> flaws;

    ReclaimModel(Scope scope, Flaw... flaws) {
        this.scope = scope;
        this.flaws = flaws.length == 0 ? EnumSet.noneOf(Flaw.class) : EnumSet.copyOf(Arrays.asList(flaws));
    }

    // ---- exploration

    @FunctionalInterface
    private interface Sink {
        void next(byte[] state, Step step, String detail);
    }

    /** Breadth first, so a violation comes with a shortest run. Fails when {@code limit} states do not suffice. */
    Result explore(int limit) {
        States states = new States();
        Set<Step> taken = EnumSet.noneOf(Step.class);
        states.add(initial(), NONE);
        for (int at = 0; at < states.size(); at++) {
            byte[] state = states.get(at);
            Optional<String> problem = problem(state);
            if (problem.isPresent()) {
                return new Result(states.size(), taken, Optional.of(new Violation(problem.get(), trace(states, at))));
            }
            if (states.size() > limit) {
                throw new IllegalStateException("more than " + limit + " states in " + scope);
            }
            int parent = at;
            successors(state, (next, step, detail) -> {
                taken.add(step);
                states.add(next, parent);
            });
        }
        return new Result(states.size(), taken, Optional.empty());
    }

    private List<String> trace(States states, int last) {
        List<String> steps = new ArrayList<>();
        for (int at = last; states.parent(at) != NONE; at = states.parent(at)) {
            byte[] target = states.get(at);
            String[] found = new String[1];
            successors(states.get(states.parent(at)), (next, step, detail) -> {
                if (found[0] == null && Arrays.equals(next, target)) found[0] = step + " " + detail;
            });
            steps.add(found[0]);
        }
        Collections.reverse(steps);
        return steps;
    }

    private byte[] initial() {
        byte[] s = new byte[SIZE];
        for (int d = 0; d < DEVICES; d++) {
            clearDevice(s, DEVICE + d * DEVICE_SIZE);
        }
        clearDevice(s, SAVED);
        if (scope.established()) {
            s[CREATED] = 1;
            s[STORED] = 1;
            s[COMMIT + SEQ] = 1;
            s[COMMIT + PREDECESSOR] = NONE;
            s[COMMIT + REFS] = 1;
            s[COMMIT + ROOT] = 1;
            for (int d = 0; d < 2; d++) {
                s[device(d) + KNOWN] = 1;
                s[device(d) + APPLIED] = 0;
            }
            s[device(0) + LAST_SEQ] = 1;
        }
        return s;
    }

    private static void clearDevice(byte[] s, int at) {
        Arrays.fill(s, at, at + DEVICE_SIZE, (byte) 0);
        s[at + APPLIED] = NONE;
        s[at + PENDING] = NONE;
        s[at + SWEEP] = NONE;
    }

    // ---- what must hold in every state

    /** The first promise this state breaks. */
    private Optional<String> problem(byte[] s) {
        for (int i = 0; i < s[CREATED]; i++) {
            for (int j = i + 1; j < s[CREATED]; j++) {
                if (landed(s, i) && landed(s, j) && sameName(s, i, j)) {
                    return Optional.of("commits " + i + " and " + j + " were published under one name");
                }
            }
        }
        for (int k = 0; k < CHECKPOINTS; k++) {
            for (int j = k + 1; j < CHECKPOINTS; j++) {
                int a = checkpoint(k);
                int b = checkpoint(j);
                if (s[a + LANDED] == 1
                        && s[b + LANDED] == 1
                        && s[a + SIGNER] == s[b + SIGNER]
                        && s[a + NUMBER] == s[b + NUMBER]) {
                    return Optional.of("checkpoints " + k + " and " + j + " were published under one name");
                }
            }
        }
        // Before the fence is known, a commit that landed after the epoch closed may end up on either side of it.
        int all = accepted(s, true);
        Optional<String> problem = lost(s, all);
        return problem.isPresent() || s[EPOCH] != 1 ? problem : lost(s, accepted(s, false));
    }

    private Optional<String> lost(byte[] s, int accepted) {
        for (int v = 0; v < s[CREATED]; v++) {
            if (!in(accepted, v)) continue;
            if (!available(s, v)) {
                if (!supersededIn(s, accepted, v)) {
                    return Optional.of("version " + v + " is current and cannot be read any more");
                }
                if (!givenUp(s, v)) {
                    return Optional.of("version " + v + " is still referred to and cannot be read any more");
                }
            }
            if (!rootPresent(s, v) && !covered(s, v)) {
                return Optional.of("commit " + v + " is gone and no checkpoint stands for it");
            }
        }
        return Optional.empty();
    }

    /** Commits that count: landed, and inside the fence when their author is retired. */
    private int accepted(byte[] s, boolean late) {
        int set = 0;
        for (int i = 0; i < s[CREATED]; i++) {
            if (!landed(s, i)) continue;
            boolean retired = s[commit(i) + AUTHOR] == RETIRED;
            if (retired && s[EPOCH] == 2 && !in(s[ACCEPTED], i)) continue;
            if (retired && s[EPOCH] == 1 && !late && (s[commit(i) + ROOT] & 4) != 0) continue;
            set |= bit(i);
        }
        return set;
    }

    /** Its objects are stored, and a commit or a current checkpoint says which they are. */
    private boolean available(byte[] s, int v) {
        if (!subset(s[commit(v) + REFS], s[STORED])) return false;
        if (rootPresent(s, v)) return true;
        for (int c = 0; c < CHECKPOINTS; c++) {
            if (current(s, c) && in(s[checkpoint(c) + KEEPS], v)) return true;
        }
        return false;
    }

    private boolean givenUp(byte[] s, int v) {
        for (int c = 0; c < CHECKPOINTS; c++) {
            if (current(s, c) && in(s[checkpoint(c) + COVERS], v) && !in(s[checkpoint(c) + KEEPS], v)) return true;
        }
        return false;
    }

    private boolean covered(byte[] s, int v) {
        for (int c = 0; c < CHECKPOINTS; c++) {
            if (current(s, c) && in(s[checkpoint(c) + COVERS], v)) return true;
        }
        return false;
    }

    /** Landed, readable by members, and not replaced by its signer's next checkpoint of the same history. */
    private boolean current(byte[] s, int c) {
        int at = checkpoint(c);
        if (!readable(s, c)) return false;
        for (int other = 0; other < CHECKPOINTS; other++) {
            int o = checkpoint(other);
            if (readable(s, other)
                    && s[o + SIGNER] == s[at + SIGNER]
                    && s[o + SUBJECT] == s[at + SUBJECT]
                    && s[o + NUMBER] > s[at + NUMBER]) return false;
        }
        return true;
    }

    private boolean readable(byte[] s, int c) {
        int at = checkpoint(c);
        if (s[at + SIGNER] == 0 || s[at + LANDED] == 0) return false;
        // A checkpoint of a retired device that covers a commit beyond the fence is refused as a whole.
        return s[at + SUBJECT] != RETIRED || s[EPOCH] != 2 || subset(s[at + COVERS], s[ACCEPTED]);
    }

    // ---- what can happen next

    private void successors(byte[] s, Sink sink) {
        for (int d = 0; d < DEVICES; d++) {
            int at = device(d);
            if (s[at + GONE] != 0 || !takesPart(d)) continue;
            boolean writing = s[at + SWEEP_STAGE] == 1;
            if (s[at + PENDING] != NONE) {
                publish(s, d, sink);
            } else if (!writing) {
                prepare(s, d, sink);
                apply(s, d, sink);
            }
            if (s[at + SWEEP] != NONE) {
                sweep(s, d, sink); // deleting goes on while the device publishes
            } else if (s[at + PENDING] == NONE) {
                startCheckpoint(s, d, d, sink);
                if (d == RETIRER && s[at + SEEN_EPOCH] == 2) startCheckpoint(s, d, RETIRED, sink);
            }
            learn(s, d, sink);
            crash(s, d, sink);
            if (flaws.contains(Flaw.COLLECT_WHEN_KNOWN_AUTHORS_AGREE) || flaws.contains(Flaw.COLLECT_WHEN_ALL_AGREE)) {
                collect(s, d, sink);
            }
        }
        if (scope.retirement()) retire(s, sink);
        if (scope.backup() != NONE) backup(s, scope.backup(), sink);
    }

    private void prepare(byte[] s, int d, Sink sink) {
        int at = device(d);
        int id = s[CREATED];
        if (id == scope.commits() || !in(scope.authors(), d)) return;
        int own = own(s, d, s[at + KNOWN]);
        int heads = heads(s, s[at + KNOWN]);
        int applied = s[at + APPLIED] == NONE ? 0 : bit(s[at + APPLIED]);
        // An edit replaces what the folder shows; a resolved conflict replaces every version in it.
        boolean conflict = Integer.bitCount(heads) > 1;
        for (int parents : conflict ? new int[] {applied, heads} : new int[] {applied}) {
            borrow(s, d, id, parents, 0, "", sink);
            for (int lender = 0; lender < id; lender++) {
                boolean lends = in(own, lender) && (!freedBy(s, d, lender) || flaws.contains(Flaw.BORROW_FROM_FREED))
                        || in(parents, lender) && flaws.contains(Flaw.BORROW_FROM_OTHERS);
                int objects = s[commit(lender) + REFS];
                // Every borrowed object is read before it is used, so it is there at this moment.
                if (lends && subset(objects, s[STORED])) {
                    borrow(s, d, id, parents, objects, " borrowing from " + lender, sink);
                }
            }
        }
    }

    private void borrow(byte[] s, int d, int id, int parents, int objects, String how, Sink sink) {
        byte[] n = s.clone();
        int at = device(d);
        int c = commit(id);
        n[CREATED]++;
        n[c + AUTHOR] = (byte) d;
        n[c + SEQ] = ++n[at + LAST_SEQ];
        n[c + PREDECESSOR] = (byte) last(s, d);
        n[c + PARENTS] = (byte) parents;
        n[c + REFS] = (byte) (objects | bit(id));
        n[at + PENDING] = (byte) id;
        n[at + PENDING_STAGE] = 1;
        sink.next(n, Step.PREPARE, name(d) + " writes version " + id + " over " + set(parents) + how);
    }

    private void publish(byte[] s, int d, Sink sink) {
        int at = device(d);
        int id = s[at + PENDING];
        byte[] n = s.clone();
        switch (s[at + PENDING_STAGE]) {
            case 1 -> {
                n[STORED] |= (byte) bit(id);
                n[at + PENDING_STAGE] = 2;
                sink.next(n, Step.UPLOAD, name(d) + " uploads object " + id);
            }
            case 2 -> {
                if (closedFor(s, d)) return;
                if (forgotten(s, d, s[commit(id) + SEQ], id)) {
                    newIdentity(s, d, sink);
                    return;
                }
                n[at + PENDING_STAGE] = 3;
                sink.next(n, Step.CHECK, name(d) + " finds no new epoch");
            }
            default -> {
                for (int other = 0; other < s[CREATED]; other++) {
                    if (rootPresent(s, other) && sameName(s, id, other)) {
                        newIdentity(s, d, sink); // the name holds different bytes
                        return;
                    }
                }
                // Publishing again after a restored backup changes nothing.
                if (!landed(s, id)) n[commit(id) + ROOT] = (byte) (s[EPOCH] == 0 ? 1 : 5);
                n[commit(id) + ROOT] &= ~2;
                n[at + PENDING] = NONE;
                n[at + PENDING_STAGE] = 0;
                n[at + KNOWN] |= (byte) bit(id);
                n[at + APPLIED] = (byte) id;
                sink.next(n, Step.LAND, name(d) + " publishes commit " + id);
            }
        }
    }

    private void learn(byte[] s, int d, Sink sink) {
        int at = device(d);
        for (int i = 0; i < s[CREATED]; i++) {
            int c = commit(i);
            if (in(s[at + KNOWN], i) || !rootPresent(s, i) || !subset(s[c + REFS], s[STORED])) continue;
            if (s[c + PREDECESSOR] != NONE && !in(s[at + KNOWN], s[c + PREDECESSOR])) continue;
            if (s[at + SEEN_EPOCH] == 2 && s[c + AUTHOR] == RETIRED && !in(s[ACCEPTED], i)) continue;
            byte[] n = s.clone();
            n[at + KNOWN] |= (byte) bit(i);
            sink.next(n, Step.LEARN_COMMIT, name(d) + " reads commit " + i);
        }
        for (int k = 0; k < CHECKPOINTS; k++) {
            int c = checkpoint(k);
            if (s[c + SIGNER] == 0 || s[c + LANDED] == 0 || subset(s[c + COVERS], s[at + KNOWN])) continue;
            if (s[at + SEEN_EPOCH] == 2 && s[c + SUBJECT] == RETIRED && !subset(s[c + COVERS], s[ACCEPTED])) continue;
            if (s[at + SEEN_EPOCH] != 2 && s[c + WRITTEN_IN] == 2) continue; // sealed in an epoch it cannot open
            byte[] n = s.clone();
            n[at + KNOWN] |= s[c + COVERS];
            sink.next(n, Step.LEARN_CHECKPOINT, name(d) + " reads checkpoint " + k);
        }
    }

    private void apply(byte[] s, int d, Sink sink) {
        int at = device(d);
        int heads = heads(s, s[at + KNOWN]);
        for (int v = 0; v < s[CREATED]; v++) {
            if (!in(heads, v) || s[at + APPLIED] == v || !available(s, v)) continue;
            byte[] n = s.clone();
            n[at + APPLIED] = (byte) v;
            sink.next(n, Step.APPLY, name(d) + " applies version " + v);
        }
    }

    private void startCheckpoint(byte[] s, int d, int subject, Sink sink) {
        int at = device(d);
        int slot = 0;
        while (slot < scope.checkpoints() && s[checkpoint(slot) + SIGNER] != 0) slot++;
        if (slot == scope.checkpoints() || closedFor(s, d) && !flaws.contains(Flaw.NO_EPOCH_CHECK)) return;
        if (forgotten(s, d, s[at + LAST_SEQ] + 1, NONE)) {
            newIdentity(s, d, sink);
            return;
        }
        int covers = own(s, subject, s[at + KNOWN]);
        if (covers == 0 || d != subject && covers != s[ACCEPTED]) return;
        int freeable = 0;
        int heads = heads(s, s[at + KNOWN]);
        for (int v = 0; v < s[CREATED]; v++) {
            if (in(covers, v) && !in(heads, v) && replaced(s, d, heads, v)) freeable |= bit(v);
        }
        int already = 0;
        for (int v = 0; v < s[CREATED]; v++) {
            if (in(covers, v) && !available(s, v)) already |= bit(v);
        }
        // Keep every version there still is, or only the current ones.
        int all = covers & ~already;
        int few = all & ~freeable;
        for (int keeps : all == few ? new int[] {all} : new int[] {all, few}) {
            byte[] n = s.clone();
            int c = checkpoint(slot);
            n[c + SIGNER] = (byte) (d + 1);
            n[c + NUMBER] = ++n[at + LAST_NUMBER];
            n[c + SUBJECT] = (byte) subject;
            n[c + COVERS] = (byte) covers;
            n[c + KEEPS] = (byte) keeps;
            n[c + WRITTEN_IN] = s[at + SEEN_EPOCH];
            n[at + SWEEP] = (byte) slot;
            n[at + SWEEP_STAGE] = 1;
            sink.next(
                    n,
                    Step.CHECKPOINT_START,
                    name(d) + " prepares checkpoint " + slot + " of " + name(subject) + " covering " + set(covers)
                            + " and keeping " + set(keeps));
        }
    }

    private void sweep(byte[] s, int d, Sink sink) {
        int at = device(d);
        int slot = s[at + SWEEP];
        int c = checkpoint(slot);
        byte[] n = s.clone();
        int stage = s[at + SWEEP_STAGE];
        if (stage == 1) {
            n[c + LANDED] = 1;
            n[at + SWEEP_STAGE] = 2;
            sink.next(n, Step.CHECKPOINT_LAND, name(d) + " writes checkpoint " + slot);
            if (!flaws.contains(Flaw.DELETE_BEFORE_CHECKPOINT)) return;
        }
        if (stage == 2) {
            if (forgotten(s, d, s[at + LAST_SEQ] + 1, NONE)) {
                newIdentity(s, d, sink);
                return;
            }
            n[at + SWEEP_STAGE] = 3;
            sink.next(n, Step.CONFIRM, name(d) + " remembers everything that bears its name");
            return;
        }
        int dead = 0;
        for (int v = 0; v < s[CREATED]; v++) {
            if (in(s[c + COVERS], v)) dead |= s[commit(v) + REFS];
        }
        for (int v = 0; v < s[CREATED]; v++) {
            if (in(s[c + KEEPS], v)) dead &= ~s[commit(v) + REFS];
        }
        for (int i = 0; flaws.contains(Flaw.BORROW_FROM_OTHERS) && i < s[CREATED]; i++) {
            if (in(s[at + KNOWN], i) && s[commit(i) + AUTHOR] != s[c + SUBJECT]) dead &= ~s[commit(i) + REFS];
        }
        for (int i = 0; i < s[CREATED]; i++) {
            if (in(dead, i) && s[commit(i) + AUTHOR] == s[c + SUBJECT] && in(s[STORED], i)) {
                byte[] deleted = s.clone();
                deleted[STORED] &= (byte) ~bit(i);
                sink.next(deleted, Step.DELETE_DATA, name(d) + " deletes object " + i);
            }
            if (in(s[c + COVERS], i) && rootPresent(s, i)) {
                byte[] deleted = s.clone();
                deleted[commit(i) + ROOT] |= 2;
                sink.next(deleted, Step.DELETE_ROOT, name(d) + " deletes commit " + i);
            }
        }
        // Stopping here for good, with anything left over, is allowed at any point.
        if (stage == 3) {
            n[at + SWEEP] = NONE;
            n[at + SWEEP_STAGE] = 0;
            sink.next(n, Step.CONFIRM, name(d) + " stops deleting");
        }
    }

    /** What was only checked has to be checked again; everything recorded survives. */
    private void crash(byte[] s, int d, Sink sink) {
        int at = device(d);
        if (s[at + PENDING_STAGE] != 3 && s[at + SWEEP_STAGE] != 3) return;
        byte[] n = s.clone();
        n[at + PENDING_STAGE] = (byte) Math.min(s[at + PENDING_STAGE], 2);
        n[at + SWEEP_STAGE] = (byte) Math.min(s[at + SWEEP_STAGE], 2);
        sink.next(n, Step.CRASH, name(d) + " restarts");
    }

    private void retire(byte[] s, Sink sink) {
        int at = device(RETIRER);
        if (s[EPOCH] == 0 && s[at + PENDING] == NONE && s[at + SWEEP] == NONE) {
            byte[] n = s.clone();
            n[EPOCH] = 1;
            if (flaws.contains(Flaw.FENCE_FROM_OWN_VIEW)) n[ACCEPTED] = (byte) own(s, RETIRED, s[at + KNOWN]);
            sink.next(n, Step.CLOSE_EPOCH, name(RETIRER) + " opens a new epoch without " + name(RETIRED));
        }
        if (s[EPOCH] == 1) {
            byte[] n = s.clone();
            n[EPOCH] = 2;
            // Names follow one another, so asking for the next one until there is none finds every commit there is.
            if (!flaws.contains(Flaw.FENCE_FROM_OWN_VIEW)) {
                for (int i = 0; i < s[CREATED]; i++) {
                    if (landed(s, i) && s[commit(i) + AUTHOR] == RETIRED) n[ACCEPTED] |= (byte) bit(i);
                }
            }
            enter(n, RETIRER);
            sink.next(n, Step.FENCE, name(RETIRER) + " fences " + name(RETIRED) + " at " + set(n[ACCEPTED]));
        }
        for (int d = 0; d < DEVICES; d++) {
            if (s[EPOCH] != 2
                    || d == RETIRED
                    || !takesPart(d)
                    || s[device(d) + SEEN_EPOCH] == 2
                    || s[device(d) + GONE] != 0) continue;
            byte[] n = s.clone();
            enter(n, d);
            sink.next(n, Step.LEARN_FENCE, name(d) + " enters the new epoch");
        }
    }

    private static void enter(byte[] n, int d) {
        int at = device(d);
        n[at + SEEN_EPOCH] = 2;
        for (int i = 0; i < n[CREATED]; i++) {
            if (n[commit(i) + AUTHOR] != RETIRED || in(n[ACCEPTED], i)) continue;
            n[at + KNOWN] &= (byte) ~bit(i);
            if (n[at + APPLIED] == i) n[at + APPLIED] = NONE; // its content becomes an edit of this device
        }
    }

    private void backup(byte[] s, int d, Sink sink) {
        int at = device(d);
        if (s[at + GONE] != 0) return;
        if (s[RESTORABLE] == 0) {
            byte[] n = s.clone();
            System.arraycopy(s, at, n, SAVED, DEVICE_SIZE);
            n[SAVED + PENDING_STAGE] = (byte) Math.min(s[at + PENDING_STAGE], 2);
            n[SAVED + SWEEP_STAGE] = (byte) Math.min(s[at + SWEEP_STAGE], 2);
            n[RESTORABLE] = 1;
            sink.next(n, Step.SNAPSHOT, name(d) + " is backed up");
        } else if (s[RESTORABLE] == 1) {
            byte[] n = s.clone();
            System.arraycopy(s, SAVED, n, at, DEVICE_SIZE);
            clearDevice(n, SAVED);
            for (int k = 0; k < CHECKPOINTS; k++) {
                int c = checkpoint(k);
                // A checkpoint that never left the device is forgotten with the state that held it.
                if (s[c + SIGNER] == d + 1 && s[c + LANDED] == 0 && n[at + SWEEP] != k) {
                    Arrays.fill(n, c, c + CHECKPOINT_SIZE, (byte) 0);
                }
            }
            n[RESTORABLE] = 2;
            sink.next(n, Step.RESTORE, name(d) + " is put back to its backup");
        }
    }

    /** The device goes on under a new identity, which is a device that joins: the old one takes no more steps. */
    private static void newIdentity(byte[] s, int d, Sink sink) {
        byte[] n = s.clone();
        clearDevice(n, device(d));
        n[device(d) + GONE] = 1;
        sink.next(n, Step.NEW_IDENTITY, name(d) + " finds records it does not remember and gives up its identity");
    }

    /** The collector the protocol does not have: a grace period, agreement, then everything unreferenced. */
    private void collect(byte[] s, int d, Sink sink) {
        int at = device(d);
        if (s[at + AGREED] == 0 && s[at + PENDING] == NONE) {
            byte[] n = s.clone();
            n[at + AGREED] = 1;
            sink.next(n, Step.AGREE, name(d) + " has nothing unfinished and agrees");
        }
        for (int other = 0; flaws.contains(Flaw.COLLECT_WHEN_ALL_AGREE) && other < DEVICES; other++) {
            if (takesPart(other) && s[device(other) + AGREED] == 0) return;
        }
        int marked = 0;
        for (int i = 0; i < s[CREATED]; i++) {
            if (!landed(s, i)) continue;
            if (s[device(s[commit(i) + AUTHOR]) + AGREED] == 0) return;
            marked |= s[commit(i) + REFS];
        }
        if (s[at + AGREED] == 0) return;
        for (int i = 0; i < s[CREATED]; i++) {
            if (!in(s[STORED], i) || in(marked, i)) continue;
            byte[] n = s.clone();
            n[STORED] &= (byte) ~bit(i);
            sink.next(n, Step.COLLECT, name(d) + " collects object " + i + ", which no commit refers to");
        }
    }

    // ---- vocabulary

    private boolean takesPart(int d) {
        return in(scope.authors(), d) || d == 0 && scope.established() || d == RETIRER && scope.retirement();
    }

    /** A new epoch exists by name and this device has not entered it. The retired device never can. */
    private static boolean closedFor(byte[] s, int d) {
        return s[EPOCH] != 0 && s[device(d) + SEEN_EPOCH] != 2;
    }

    /** The storage holds a commit or checkpoint under a name this device is about to use for the first time. */
    private boolean forgotten(byte[] s, int d, int nextSeq, int pending) {
        if (flaws.contains(Flaw.NO_IDENTITY_CHECK)) return false;
        for (int i = 0; i < s[CREATED]; i++) {
            if (i != pending && rootPresent(s, i) && s[commit(i) + AUTHOR] == d && s[commit(i) + SEQ] == nextSeq) {
                return true;
            }
        }
        for (int k = 0; k < CHECKPOINTS; k++) {
            int c = checkpoint(k);
            if (s[c + SIGNER] == d + 1 && s[c + LANDED] == 1 && s[c + NUMBER] == s[device(d) + LAST_NUMBER] + 1) {
                return true;
            }
        }
        return false;
    }

    /** Something this device can read right now descends from {@code v}. */
    private boolean replaced(byte[] s, int d, int heads, int v) {
        int descendants = bit(v);
        for (int i = v + 1; i < s[CREATED]; i++) {
            if (in(s[device(d) + KNOWN], i) && (s[commit(i) + PARENTS] & descendants) != 0) descendants |= bit(i);
        }
        for (int h = 0; h < s[CREATED]; h++) {
            if (h != v && in(heads & descendants, h) && available(s, h)) return true;
        }
        return false;
    }

    /** {@code d}'s own newest checkpoint no longer keeps the content of {@code v}. */
    private static boolean freedBy(byte[] s, int d, int v) {
        int newest = NONE;
        for (int k = 0; k < CHECKPOINTS; k++) {
            int c = checkpoint(k);
            if (s[c + SIGNER] == d + 1
                    && s[c + SUBJECT] == d
                    && s[c + NUMBER] <= s[device(d) + LAST_NUMBER]
                    && (newest == NONE || s[c + NUMBER] > s[checkpoint(newest) + NUMBER])) newest = k;
        }
        return newest != NONE && in(s[checkpoint(newest) + COVERS], v) && !in(s[checkpoint(newest) + KEEPS], v);
    }

    private static int own(byte[] s, int author, int among) {
        int set = 0;
        for (int i = 0; i < s[CREATED]; i++) {
            if (in(among, i) && s[commit(i) + AUTHOR] == author) set |= bit(i);
        }
        return set;
    }

    private static int last(byte[] s, int d) {
        int last = NONE;
        for (int i = 0; i < s[CREATED]; i++) {
            if (in(own(s, d, s[device(d) + KNOWN]), i) && (last == NONE || s[commit(i) + SEQ] > s[commit(last) + SEQ]))
                last = i;
        }
        return last;
    }

    private static int heads(byte[] s, int among) {
        int heads = 0;
        for (int v = 0; v < s[CREATED]; v++) {
            if (in(among, v) && !supersededIn(s, among, v)) heads |= bit(v);
        }
        return heads;
    }

    private static boolean supersededIn(byte[] s, int among, int v) {
        for (int i = 0; i < s[CREATED]; i++) {
            if (in(among, i) && in(s[commit(i) + PARENTS], v)) return true;
        }
        return false;
    }

    private static boolean landed(byte[] s, int i) {
        return (s[commit(i) + ROOT] & 1) != 0;
    }

    private static boolean rootPresent(byte[] s, int i) {
        return (s[commit(i) + ROOT] & 3) == 1;
    }

    private static boolean sameName(byte[] s, int i, int j) {
        return i != j && s[commit(i) + AUTHOR] == s[commit(j) + AUTHOR] && s[commit(i) + SEQ] == s[commit(j) + SEQ];
    }

    private static int commit(int i) {
        return COMMIT + i * COMMIT_SIZE;
    }

    private static int checkpoint(int k) {
        return CHECKPOINT + k * CHECKPOINT_SIZE;
    }

    private static int device(int d) {
        return DEVICE + d * DEVICE_SIZE;
    }

    private static int bit(int i) {
        return 1 << i;
    }

    private static boolean in(int set, int i) {
        return (set & 1 << i) != 0;
    }

    private static boolean subset(int inner, int outer) {
        return (inner & ~outer) == 0;
    }

    private static String name(int d) {
        return "ABC".substring(d, d + 1);
    }

    private static String set(int mask) {
        List<Integer> members = new ArrayList<>();
        for (int i = 0; i < COMMITS; i++) {
            if (in(mask, i)) members.add(i);
        }
        return members.toString();
    }

    /** The visited states in order of discovery, each with the state it was reached from. */
    private static final class States {
        private byte[][] states = new byte[1 << 12][];
        private int[] parents = new int[1 << 12];
        private int[] table = new int[1 << 14]; // index + 1, open addressing
        private int size;

        int size() {
            return size;
        }

        byte[] get(int index) {
            return states[index];
        }

        int parent(int index) {
            return parents[index];
        }

        void add(byte[] state, int parent) {
            int slot = slot(table, state);
            if (table[slot] != 0) return;
            if (size == states.length) {
                states = Arrays.copyOf(states, size * 2);
                parents = Arrays.copyOf(parents, size * 2);
            }
            states[size] = state;
            parents[size] = parent;
            table[slot] = ++size;
            if (size * 2 > table.length) {
                int[] larger = new int[table.length * 2];
                for (int i = 0; i < size; i++) larger[slot(larger, states[i])] = i + 1;
                table = larger;
            }
        }

        private int slot(int[] in, byte[] state) {
            int hash = Arrays.hashCode(state);
            hash = (hash ^ hash >>> 15) * 0x9E3779B1;
            int slot = (hash ^ hash >>> 13) & in.length - 1;
            while (in[slot] != 0 && !Arrays.equals(states[in[slot] - 1], state)) slot = slot + 1 & in.length - 1;
            return slot;
        }
    }
}
