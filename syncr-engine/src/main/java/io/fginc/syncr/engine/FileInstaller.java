package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.format.ObjectFetcher;
import io.fginc.syncr.format.RepositoryReader;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.state.h2.ApplyJournal;
import io.fginc.syncr.state.h2.ApplyJournal.State;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Drives the file path machine for a bounded set of siblings. Every phase is
 * durable before the next starts. No download or filesystem I/O runs inside
 * a transaction. A crash midway through the moves leaves all rows REPLACING:
 * recovery decides independently for each destination.
 */
final class FileInstaller {
    // At most 4 MiB staged together. Larger files and interrupted plans run alone.
    static final int MAX_FILES = 64;
    static final int SMALL_FILE_BYTES = 64 << 10;

    record Target(Version head, FileManifest manifest, String expected) {}

    record Result(Version head, State state) {}

    private final Workspace ws;
    private final LocalNames names;
    private final ObjectFetcher fetcher;
    private final Applier.Hooks hooks;
    private final List<String> deferred;
    private final Path stageDir;

    FileInstaller(Workspace ws, LocalNames names, ObjectFetcher fetcher, Applier.Hooks hooks, List<String> deferred) {
        this.ws = ws;
        this.names = names;
        this.fetcher = fetcher;
        this.hooks = hooks;
        this.deferred = deferred;
        this.stageDir = Config.stateDirectory(ws.root()).resolve("stage");
    }

    private static final class Job {
        final Target target;
        final long id;
        final Path staged;
        final Path destination;
        State state = State.PLANNED;
        long size;
        long mtime;
        /** The destination as the last content check read it; null when it was absent or moved during the check. */
        Displacement.Identity verified;

        Job(Target target, long id, Path stageDir, Path destination) {
            this.target = target;
            this.id = id;
            this.staged = stageDir.resolve(id + ".stage");
            this.destination = destination;
        }

        /** Records metadata of the verified bytes, so that any later write differs from it. */
        void observe(Path verified) throws IOException {
            size = Files.size(verified);
            mtime = Files.getLastModifiedTime(verified).toMillis();
        }
    }

    List<Result> install(List<Target> targets) throws IOException {
        List<Long> ids = ws.state().transaction(tx -> {
            if (ws.retainedStore().isPresent()) PeerProgress.invalidate(tx);
            List<Long> planned = new ArrayList<>();
            for (Target target : targets) {
                Version head = target.head();
                planned.add(tx.journal()
                        .plan(head.path(), head.id(), target.expected())
                        .id());
            }
            return planned;
        });
        hooks.at("after-plan");
        List<Job> jobs = new ArrayList<>();
        for (int i = 0; i < targets.size(); i++) {
            Target target = targets.get(i);
            jobs.add(new Job(
                    target,
                    ids.get(i),
                    stageDir,
                    names.resolve(target.head().path().value())));
        }
        drive(jobs);
        return jobs.stream()
                .map(job -> new Result(job.target.head(), job.state))
                .toList();
    }

    State retry(ApplyJournal.Entry entry, Version head, FileManifest manifest) throws IOException {
        Job job = new Job(
                new Target(head, manifest, entry.expectedPredecessorDigest()),
                entry.id(),
                stageDir,
                names.resolve(entry.path().value()));
        drive(List.of(job));
        return job.state;
    }

    /** Completes the bookkeeping of a destination that already holds the target. */
    State finish(ApplyJournal.Entry entry, Version head, Path destination) throws IOException {
        Job job = new Job(new Target(head, null, entry.expectedPredecessorDigest()), entry.id(), stageDir, destination);
        job.observe(destination);
        // Verified after its metadata was read: an edit in between must not be recorded as the target.
        job.state = Applier.destinationMatches(destination, head.content().digest())
                ? State.MATERIALIZED
                : State.LOCAL_CHANGED;
        commit(List.of(job));
        return job.state;
    }

    private void drive(List<Job> jobs) throws IOException {
        Files.createDirectories(stageDir);
        List<Job> staged = new ArrayList<>();
        try (var task = ws.activity.start(
                        ws.retainedStore().isPresent() ? "local" : "backend",
                        "Staging",
                        "files",
                        jobs.size(),
                        jobs.stream()
                                .mapToLong(j -> j.target.head().content().length())
                                .sum());
                var pack = ws.reader().packedRestore(fetcher)) {
            for (Job job : jobs) {
                if (stage(job, pack)) {
                    staged.add(job);
                    task.finished(job, job.target.head().content().length());
                }
            }
        }
        if (staged.isEmpty()) return;
        commit(staged);
        hooks.at("after-stage");

        for (Job job : staged) {
            if (unchanged(job)) job.state = State.CHECKED;
        }
        commit(staged);
        hooks.at("after-check");

        List<Job> checked =
                staged.stream().filter(job -> job.state == State.CHECKED).toList();
        if (checked.isEmpty()) return;
        for (Job job : checked) {
            if (unchanged(job)) job.state = State.REPLACING;
        }
        commit(checked);

        List<Job> replacing =
                checked.stream().filter(job -> job.state == State.REPLACING).toList();
        if (replacing.isEmpty()) return;
        for (Job job : replacing) {
            hooks.at("before-replace");
            // Another sibling's staging, preimage or move may have given a local edit time to land.
            if (jobs.size() > 1
                    && !Applier.destinationMatches(
                            job.staged, job.target.head().content().digest())) {
                throw new IOException("staged file changed before replacement: "
                        + job.target.head().path());
            }
            if (!unchanged(job)) continue;
            replace(job);
        }
        commit(replacing);
    }

    /**
     * Displaces the predecessor, gives the staged file the free name and then
     * hashes what was displaced, so the path is absent only between two
     * renames. When the displaced file is visibly not the one last checked it
     * is hashed first, and an edit goes back to its path. An edit found only
     * after the install, or whose path another file has taken, is kept as a
     * preimage with a note.
     */
    private void replace(Job job) throws IOException {
        Version head = job.target.head();
        String expected = job.target.expected();
        Applier.applyAttributes(job.staged, head);
        job.observe(job.staged);
        hooks.at("before-displace");
        Displacement displaced = new Displacement(ws, job.id, job.destination);
        boolean replacing = expected != null && !expected.isEmpty();
        if (replacing && !displaced.take()) {
            localChanged(job); // deleted here since the last check
            return;
        }
        hooks.at("after-displace");
        boolean installedFirst;
        try {
            installedFirst = replacing && displaced.is(job.verified);
            boolean installed = !replacing || installedFirst || displaced.holds(expected);
            if (installed) {
                hooks.at("before-install");
                LocalPaths.check(ws.root(), job.destination);
                Files.createDirectories(job.destination.getParent());
                try {
                    Displacement.moveNew(job.staged, job.destination);
                } catch (FileAlreadyExistsException e) {
                    installed = false;
                }
            }
            if (!installed) {
                displaced
                        .settle(expected)
                        .ifPresent(kept ->
                                deferred.add(Displacement.keptNote(head.path().value(), kept)));
                hooks.at("after-settle");
                localChanged(job);
                return;
            }
        } catch (IOException | EngineException e) {
            displaced.settleAfter(e, expected);
            throw e;
        }
        hooks.at("after-replace");
        LocalPaths.check(ws.root(), job.destination);
        if (installedFirst) {
            // The path holds the remote version either way, and that is what gets recorded for it.
            displaced
                    .keep(expected)
                    .ifPresent(kept ->
                            deferred.add(Displacement.keptNote(head.path().value(), kept)));
        } else if (replacing) {
            displaced.retain(expected);
        }
        hooks.at("after-retain");
        job.state = State.MATERIALIZED;
    }

    private static void localChanged(Job job) throws IOException {
        Files.deleteIfExists(job.staged);
        job.state = State.LOCAL_CHANGED;
    }

    private boolean stage(Job job, RepositoryReader.PackedRestore pack) throws IOException {
        try (OutputStream out = Files.newOutputStream(job.staged)) {
            pack.restore(job.target.manifest(), out);
        } catch (FormatException | StorageException e) {
            Files.deleteIfExists(job.staged);
            if (e instanceof StorageException se && !se.kind().isTransient()) throw e;
            deferred.add(job.target.head().path() + ": objects not readable yet (" + e.getMessage() + "); will retry");
            return false;
        } catch (IOException e) {
            Files.deleteIfExists(job.staged);
            throw e;
        }
        job.state = State.STAGED;
        return true;
    }

    private boolean unchanged(Job job) throws IOException {
        LocalPaths.check(ws.root(), job.destination);
        Displacement.Identity before = Displacement.Identity.of(job.destination);
        if (Applier.destinationMatches(job.destination, job.target.expected())) {
            boolean still = before != null && before.equals(Displacement.Identity.of(job.destination));
            job.verified = still ? before : null;
            return true;
        }
        localChanged(job);
        return false;
    }

    private void commit(List<Job> jobs) {
        ws.state().transaction(tx -> {
            for (Job job : jobs) {
                State state = job.state;
                if (state == State.LOCAL_CHANGED && ws.retainedStore().isPresent()) PeerProgress.invalidate(tx);
                boolean done = state == State.LOCAL_CHANGED || state == State.MATERIALIZED;
                tx.journal().advance(job.id, state, done ? null : job.staged.toString());
                if (state == State.MATERIALIZED) {
                    Version head = job.target.head();
                    tx.materialization()
                            .recordApplied(
                                    head.path(), head.id(), head.content().digest());
                    tx.materialization()
                            .recordObserved(head.path(), head.content().digest(), job.size, job.mtime);
                }
            }
            return null;
        });
    }
}
