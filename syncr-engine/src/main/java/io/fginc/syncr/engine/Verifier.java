package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.format.ChangesetRecord;
import io.fginc.syncr.format.Commit;
import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.format.ManifestEntry;
import io.fginc.syncr.format.ObjectRef;
import io.fginc.syncr.format.ObjectSealer;
import io.fginc.syncr.format.RepositoryReader;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * {@code syncr verify} checks that each current file's objects are still
 * listed on the store and that the local file matches the checksum in the
 * remote changeset. {@code syncr verify --full} also downloads those
 * objects and reconstructs the file.
 */
public final class Verifier {

    public record Report(
            boolean full, int actors, int commits, int objectsChecked, int filesChecked, List<String> problems) {
        public boolean ok() {
            return problems.isEmpty();
        }
    }

    private final Workspace ws;

    public Verifier(Workspace ws) {
        this.ws = ws;
    }

    /** Local file checksums vs the remote changeset digest. Does not download file payloads. */
    public Report verify() {
        return verify(false);
    }

    public Report verify(boolean full) {
        RepositoryReader reader = ws.reader();
        Indexer indexer = new Indexer(ws);
        Indexer.Index index = indexer.snapshot();
        List<String> problems = new ArrayList<>();
        int actors = indexer.actors().size();
        int commits = 0;
        int objects = 0;
        Map<VersionId, String> remoteChecksums = Map.of();
        if (full) {
            for (Identifier actor : indexer.actors()) {
                long last = latestSequence(indexer, actor);
                if (last == 0) {
                    continue;
                }
                String name = actor.encoded().substring(0, 6) + "/" + ObjectSealer.commitName(last);
                Commit commit;
                try {
                    commit = reader.readCommit(ws.fetcher(), actor, last).commit();
                    commits++;
                } catch (FormatException | StorageException e) {
                    problems.add("commit " + name + ": " + e.getMessage());
                    continue;
                }
                for (ObjectRef ref : commit.dependencies()) {
                    try {
                        ws.fetcher().fetchVerified(ref);
                        objects++;
                    } catch (FormatException | StorageException e) {
                        problems.add("commit " + name + " dependency " + ref.name() + ": " + e.getMessage());
                    }
                }
                try {
                    ws.fetcher().fetchVerified(commit.changesetRoot());
                    objects++;
                    reader.readChangeset(ws.fetcher(), commit);
                } catch (FormatException | StorageException e) {
                    problems.add("commit " + name + " changeset: " + e.getMessage());
                }
            }
            for (Map.Entry<RepositoryPath, Version> e : index.presented().entrySet()) {
                Version version = e.getValue();
                if (version.kind() != Kind.FILE) {
                    continue;
                }
                FileManifest manifest = index.manifests().get(version.id());
                if (manifest == null) {
                    problems.add(e.getKey() + ": no indexed manifest; cannot check the remote file checksum");
                    continue;
                }
                try {
                    reader.restore(ws.fetcher(), manifest, OutputStream.nullOutputStream());
                    objects += Math.max(1, manifest.entries().size());
                } catch (FormatException | StorageException | IOException ex) {
                    problems.add(e.getKey() + ": " + ex.getMessage());
                }
            }
        } else {
            int[] tallies = new int[2];
            remoteChecksums = readRemoteChecksums(reader, index, problems, tallies);
            commits = tallies[0];
            objects = tallies[1];
            objects += checkRemotePresence(index, problems);
        }
        int files = checkLocalFiles(index, remoteChecksums, problems);
        return new Report(full, actors, commits, objects, files, problems);
    }

    /**
     * Checksums for current files from the remote changeset that published
     * them. Fetches commit + changeset metadata, not file data objects.
     */
    private Map<VersionId, String> readRemoteChecksums(
            RepositoryReader reader, Indexer.Index index, List<String> problems, int[] tallies) {
        Map<Dot, List<Version>> byCommit = new LinkedHashMap<>();
        for (Version version : index.presented().values()) {
            if (version.kind() == Kind.FILE) {
                byCommit.computeIfAbsent(version.dot(), d -> new ArrayList<>()).add(version);
            }
        }
        Map<VersionId, String> checksums = new HashMap<>();
        for (Map.Entry<Dot, List<Version>> group : byCommit.entrySet()) {
            Dot dot = group.getKey();
            Identifier actor = Identifier.parse(dot.actor().value());
            try {
                Commit commit =
                        reader.readCommit(ws.fetcher(), actor, dot.sequence()).commit();
                tallies[0]++;
                List<ChangesetRecord> records = reader.readChangeset(ws.fetcher(), commit);
                tallies[1]++;
                Map<VersionId, String> inCommit = new HashMap<>();
                for (ChangesetRecord record : records) {
                    if (record.version().kind() == Kind.FILE && record.version().content() != null) {
                        inCommit.put(
                                record.version().id(),
                                record.version().content().digest());
                    }
                }
                for (Version version : group.getValue()) {
                    String digest = inCommit.get(version.id());
                    if (digest == null) {
                        problems.add(version.path() + ": no checksum in the remote commit " + dot);
                    } else {
                        checksums.put(version.id(), digest);
                    }
                }
            } catch (FormatException | StorageException e) {
                for (Version version : group.getValue()) {
                    problems.add(version.path() + ": cannot read remote checksum (" + e.getMessage() + ")");
                }
            }
        }
        return checksums;
    }

    /**
     * Current files' data objects are still named on the store. Listing only;
     * the payload is not downloaded.
     */
    private int checkRemotePresence(Indexer.Index index, List<String> problems) {
        Map<String, Set<String>> listed = new HashMap<>();
        int checked = 0;
        for (Map.Entry<RepositoryPath, Version> e : index.presented().entrySet()) {
            Version version = e.getValue();
            if (version.kind() != Kind.FILE) {
                continue;
            }
            FileManifest manifest = index.manifests().get(version.id());
            if (manifest == null || manifest.entries().isEmpty()) {
                continue;
            }
            for (ManifestEntry entry : manifest.entries()) {
                ObjectRef ref = entry.object();
                checked++;
                try {
                    Set<String> names = listed.computeIfAbsent(ref.namespace(), this::listNames);
                    if (!names.contains(ref.name().encoded())) {
                        problems.add(e.getKey() + ": remote object " + ref.name() + " is not present on the store");
                    }
                } catch (StorageException ex) {
                    problems.add(e.getKey() + ": cannot list remote objects (" + ex.getMessage() + ")");
                }
            }
        }
        return checked;
    }

    /**
     * Asks where this root's history actually lives. For a hybrid root that is the retained store
     * rather than the backend: delivery to a server runs behind capture by design, so listing the
     * backend here reported every commit still owed as a missing object, and a folder waiting on a
     * slow or full server looked corrupt.
     */
    private Set<String> listNames(String namespace) {
        Set<String> names = new HashSet<>();
        Optional<String> token = Optional.empty();
        do {
            ListPage page = ws.history().list(namespace, token);
            names.addAll(page.names());
            token = page.nextToken();
        } while (token.isPresent());
        return names;
    }

    static long latestSequence(Indexer indexer, Identifier actor) {
        long last = 0;
        for (long seq : indexer.commitSequences(actor)) {
            last = seq;
        }
        return last;
    }

    private int checkLocalFiles(Indexer.Index index, Map<VersionId, String> remoteChecksums, List<String> problems) {
        int files = 0;
        LocalNames names = LocalNames.load(ws);
        for (Map.Entry<RepositoryPath, Version> e : index.presented().entrySet()) {
            Version version = e.getValue();
            Path local;
            try {
                local = names.resolve(e.getKey().value());
            } catch (RuntimeException ex) {
                problems.add(e.getKey() + ": " + ex.getMessage());
                continue;
            }
            try {
                if (!names.holds(e.getKey().value())) {
                    continue;
                }
            } catch (IOException ex) {
                problems.add(e.getKey() + ": cannot read local file (" + ex.getMessage() + ")");
                continue;
            }
            if (version.kind() == Kind.DIRECTORY) {
                if (!Files.isDirectory(local, LinkOption.NOFOLLOW_LINKS)) {
                    problems.add(e.getKey() + ": local path is not a directory");
                }
                continue;
            }
            if (version.kind() != Kind.FILE) {
                continue;
            }
            if (!Files.isRegularFile(local, LinkOption.NOFOLLOW_LINKS)) {
                problems.add(e.getKey() + ": local path is not a regular file");
                continue;
            }
            files++;
            String expected = remoteChecksums.get(version.id());
            if (expected == null) {
                if (version.content() == null) {
                    continue;
                }
                expected = version.content().digest();
            }
            try {
                if (!Scanner.fingerprint(local).equals(expected)) {
                    problems.add(e.getKey() + ": local file does not match the remote checksum");
                }
            } catch (IOException ex) {
                problems.add(e.getKey() + ": cannot read local file (" + ex.getMessage() + ")");
            }
        }
        return files;
    }
}
