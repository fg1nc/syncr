package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.format.ByteSource;
import io.fginc.syncr.format.Commit;
import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.format.ManifestEntry;
import io.fginc.syncr.format.ObjectRef;
import io.fginc.syncr.format.RepositoryWriter;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.Operations;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code syncr repair}: republish current files whose store objects are
 * missing or corrupt, using the local copies. Object names are immutable, so
 * a damaged object cannot be overwritten; a new version with new objects is
 * the repair. Older commits that still name the damaged objects stay in
 * history.
 */
public final class Repairer {

    public record Report(int repaired, int skipped, int failed, List<String> notes) {
        public boolean ok() {
            return failed == 0 && skipped == 0;
        }

        public String summary() {
            return repaired + " files republished, " + skipped + " skipped, " + failed + " failed";
        }

        public String finished() {
            return "repair finished: " + summary();
        }
    }

    private final Workspace ws;

    public Repairer(Workspace ws) {
        this.ws = ws;
    }

    public Report repair() throws IOException {
        return repair(false);
    }

    public Report repair(boolean dryRun) throws IOException {
        if (!dryRun) {
            new Publisher(ws).releaseUnfrozen();
        }
        Indexer.Index index = new Indexer(ws).snapshot();
        List<Map.Entry<RepositoryPath, Version>> broken = new ArrayList<>();
        Map<Dot, Boolean> metadataReadable = new HashMap<>();
        for (Map.Entry<RepositoryPath, Version> e : index.presented().entrySet()) {
            Version version = e.getValue();
            if (version.kind() != Kind.FILE) {
                continue;
            }
            FileManifest manifest = index.manifests().get(version.id());
            if (manifest == null) {
                continue;
            }
            boolean commitOk = metadataReadable.computeIfAbsent(version.dot(), this::commitMetadataReadable);
            if (!intact(manifest) || !commitOk) {
                broken.add(e);
            }
        }
        List<String> notes = new ArrayList<>();
        if (broken.isEmpty() && !latestCommitsReadable()) {
            notes.add("the latest commit's store objects are missing; republishing current files from local copies");
            for (Map.Entry<RepositoryPath, Version> e : index.presented().entrySet()) {
                if (e.getValue().kind() == Kind.FILE
                        && index.manifests().containsKey(e.getValue().id())) {
                    broken.add(e);
                }
            }
        }
        if (broken.isEmpty()) {
            return new Report(0, 0, 0, List.of("no missing or corrupt current files"));
        }
        List<RepositoryWriter.Entry> entries = new ArrayList<>();
        int skipped = 0;
        Publisher publisher = new Publisher(ws);
        Dot dot = publisher.nextDot();
        LocalNames names = LocalNames.load(ws);
        for (Map.Entry<RepositoryPath, Version> e : broken) {
            RepositoryPath path = e.getKey();
            Version version = e.getValue();
            Path local;
            try {
                local = names.resolve(path.value());
            } catch (RuntimeException ex) {
                skipped++;
                notes.add(path + ": " + ex.getMessage());
                continue;
            }
            if (!Files.isRegularFile(local, LinkOption.NOFOLLOW_LINKS)) {
                skipped++;
                notes.add(path + ": no local copy");
                continue;
            }
            if (!Scanner.fingerprint(local).equals(version.content().digest())) {
                skipped++;
                notes.add(path + ": local file differs from the presented version");
                continue;
            }
            if (dryRun) {
                notes.add(path + ": would republish");
                continue;
            }
            VersionId newId =
                    new VersionId(Identifier.random(RandomSource.secure()).encoded());
            Version next = Operations.resolve(newId, List.of(version), dot, version.content(), version.attributes());
            entries.add(RepositoryWriter.Entry.file(next, ByteSource.of(local)));
            notes.add(path + ": republished");
        }
        if (dryRun) {
            return new Report(broken.size() - skipped, skipped, 0, notes);
        }
        if (entries.isEmpty()) {
            return new Report(0, skipped, 0, notes);
        }
        try {
            Publisher.Outcome published = publisher.publishEntries(entries);
            if (!published.published()) {
                notes.add("publication did not finish (" + published.state() + ")");
                return new Report(0, skipped, entries.size(), notes);
            }
            return new Report(entries.size(), skipped, 0, notes);
        } catch (RuntimeException | IOException ex) {
            notes.add("publication failed: " + ex.getMessage());
            return new Report(0, skipped, entries.size(), notes);
        }
    }

    /** The commit that published this version still has a readable changeset. */
    private boolean commitMetadataReadable(Dot dot) {
        try {
            Identifier actor = Identifier.parse(dot.actor().value());
            Commit commit =
                    ws.reader().readCommit(ws.fetcher(), actor, dot.sequence()).commit();
            ws.reader().readChangeset(ws.fetcher(), commit);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean intact(FileManifest manifest) {
        try {
            for (ManifestEntry entry : manifest.entries()) {
                ws.fetcher().fetchVerified(entry.object());
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Latest commit per actor only — never walks superseded history. */
    private boolean latestCommitsReadable() {
        Indexer indexer = new Indexer(ws);
        for (Identifier actor : indexer.actors()) {
            long last = Verifier.latestSequence(indexer, actor);
            if (last == 0) {
                continue;
            }
            try {
                Commit commit =
                        ws.reader().readCommit(ws.fetcher(), actor, last).commit();
                ws.fetcher().fetchVerified(commit.changesetRoot());
                for (ObjectRef ref : commit.dependencies()) {
                    ws.fetcher().fetchVerified(ref);
                }
            } catch (RuntimeException e) {
                return false;
            }
        }
        return true;
    }
}
