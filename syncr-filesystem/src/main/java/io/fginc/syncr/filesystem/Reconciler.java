package io.fginc.syncr.filesystem;

import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Compares a scan with the previous inventory. Additions and modifications
 * come from what was seen; deletions come only from what a complete scope
 * failed to see (INV-07). A path the ignore rules leave out is reported as
 * excluded (NS-12), whether or not it is still on disk. Whatever
 * {@link ScanResult#isUndetermined} covers is reported as undetermined and
 * never as deleted.
 */
public final class Reconciler {

    public record Changes(
            List<ScanResult.Entry> added,
            List<ScanResult.Entry> modified,
            List<RepositoryPath> deleted,
            List<RepositoryPath> undetermined,
            List<RepositoryPath> excluded) {}

    private Reconciler() {}

    /**
     * @param previous the last inventory: path to fingerprint (directories carry an empty string)
     */
    public static Changes reconcile(ScanResult now, Map<RepositoryPath, String> previous) {
        List<ScanResult.Entry> added = new ArrayList<>();
        List<ScanResult.Entry> modified = new ArrayList<>();
        List<RepositoryPath> deleted = new ArrayList<>();
        List<RepositoryPath> undetermined = new ArrayList<>();
        List<RepositoryPath> excluded = new ArrayList<>();
        var inventory = now.inventory();
        var seen = inventory.seen();
        for (ScanResult.Entry entry : seen.values()) {
            String before = previous.get(entry.path());
            String fingerprint = entry.fingerprint().orElse("");
            if (before == null) {
                added.add(entry);
            } else if (!before.equals(fingerprint)) {
                modified.add(entry);
            }
        }
        Map<RepositoryPath, Kind> tracked = new java.util.HashMap<>();
        previous.forEach((path, digest) -> tracked.put(path, digest.isEmpty() ? Kind.DIRECTORY : Kind.FILE));
        inventory.classify(tracked).forEach((path, observation) -> {
            switch (observation) {
                case PRESENT -> {}
                case EXCLUDED -> excluded.add(path);
                case UNDETERMINED -> undetermined.add(path);
                case ABSENT -> deleted.add(path);
            }
        });
        return new Changes(added, modified, deleted, undetermined, excluded);
    }
}
