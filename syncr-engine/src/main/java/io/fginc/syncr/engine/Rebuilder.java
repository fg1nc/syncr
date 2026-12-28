package io.fginc.syncr.engine;

import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.format.FileManifest;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Clean-client rebuild (SYN-026): a folder whose {@code .syncr} state is
 * lost or corrupt joins the repository again under a fresh actor (an old
 * incarnation is never reused), adopts the local files that already hold a
 * presented version so nothing is re-uploaded, installs what is missing,
 * and leaves every local file that differs in place: the next publication
 * makes it a sibling, never a loss.
 */
public final class Rebuilder {

    public record Report(int adopted, int installed, int deleted, int keptLocal, List<String> notes) {}

    private final Workspace ws;
    private final NamingRule naming;

    public Rebuilder(Workspace ws) {
        this(ws, NamingRule.of(Config.stateDirectory(ws.root())));
    }

    /** {@code naming} stands for the volume holding the root. */
    Rebuilder(Workspace ws, NamingRule naming) {
        this.ws = ws;
        this.naming = naming;
    }

    /** After a poll: records local files that match the presented head as applied, then applies the rest. */
    public Report rebuild() throws IOException {
        Indexer.Index index = new Indexer(ws).snapshot();
        Map<RepositoryPath, Version> presented = index.presented();
        List<String> notes = new ArrayList<>();
        int adopted = 0;
        DestinationPlan plan = DestinationPlan.of(presented, naming);
        LocalNames names = LocalNames.load(ws);
        names.adopt(plan);
        for (Map.Entry<RepositoryPath, Version> e : presented.entrySet()) {
            Path local = names.resolve(e.getKey().value());
            if (!names.holds(e.getKey().value())) {
                continue; // absent, or a sibling this volume gives the same name
            }
            Version head = e.getValue();
            if (head.kind() == Kind.DIRECTORY && Files.isDirectory(local, LinkOption.NOFOLLOW_LINKS)) {
                ws.state().transaction(tx -> {
                    tx.materialization().recordApplied(e.getKey(), head.id(), "");
                    return null;
                });
                adopted++;
            } else if (head.kind() == Kind.FILE && Files.isRegularFile(local, LinkOption.NOFOLLOW_LINKS)) {
                FileManifest manifest = index.manifests().get(head.id());
                if (manifest == null) {
                    continue;
                }
                String digest = Scanner.fingerprint(local);
                // The local bytes may be any side of a conflict, not only the one presented at the path
                // (which side that is depends on version identifiers, and a re-creation mints new ones).
                Version matching = null;
                if (digest.equals(head.content().digest())) {
                    matching = head;
                } else {
                    for (Version side : index.histories().get(e.getKey()).heads()) {
                        if (side.kind() == Kind.FILE
                                && side.content().digest().equals(digest)
                                && index.manifests().containsKey(side.id())) {
                            matching = side;
                            break;
                        }
                    }
                }
                if (matching != null) {
                    Version applied = matching;
                    long size = Files.size(local);
                    long mtime = Files.getLastModifiedTime(local).toMillis();
                    ws.state().transaction(tx -> {
                        tx.materialization().recordApplied(e.getKey(), applied.id(), digest);
                        tx.materialization().recordObserved(e.getKey(), digest, size, mtime);
                        return null;
                    });
                    adopted++;
                } else {
                    notes.add(
                            e.getKey() + ": local bytes differ from the current version; kept, published as a sibling");
                }
            }
        }
        Applier.Report applied = new Applier(ws, Applier.Hooks.NONE, naming).apply();
        notes.addAll(applied.notes());
        return new Report(
                adopted, applied.applied() + applied.directories(), applied.deleted(), applied.localChanges(), notes);
    }
}
