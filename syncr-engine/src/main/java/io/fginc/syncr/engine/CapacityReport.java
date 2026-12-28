package io.fginc.syncr.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** One explicit observation. Logical data and per-destination ciphertext have different units. */
public record CapacityReport(
        long logical, long current, long history, int objectBytes, List<Destination> destinations) {
    public record Destination(
            String name,
            long used,
            Long available,
            Long overhead,
            Long week,
            Long month,
            Long daysLeft,
            boolean warning) {}

    public static long smallCommitPuts(int commits) {
        if (commits < 0) throw new IllegalArgumentException("negative commit count");
        return 3L * commits;
    }

    public static long smallCommitBytes(int size, int commits) {
        return Math.multiplyExact(size, smallCommitPuts(commits));
    }

    public static CapacityReport measure(RootSession session) throws IOException {
        session.enter();
        try {
            return measure(session.workspace());
        } finally {
            session.coordinatorLock().unlock();
        }
    }

    public static CapacityReport measure(Workspace ws) throws IOException {
        int size = ws.config().size().b();
        // Count each packed or reused object once. Any applied reference wins over history.
        long[] totals = ws.state().transaction(tx -> {
            try (var p = tx.connection().prepareStatement("""
                    SELECT (SELECT COALESCE(SUM(v.content_length),0) FROM version v
                             JOIN local_materialization m ON m.path=v.path AND m.applied_version_id=v.id WHERE v.kind='FILE'),
                           COALESCE(SUM(live),0), COUNT(*) FROM (
                      SELECT o.object_name, MAX(CASE WHEN m.path IS NULL THEN 0 ELSE 1 END) live
                      FROM version_object o JOIN version v ON v.id=o.version_id
                      JOIN remote_commit c ON c.actor_id=v.actor_id AND c.seq=v.seq AND c.state='INDEXED'
                      LEFT JOIN local_materialization m ON m.path=v.path AND m.applied_version_id=o.version_id
                      GROUP BY o.object_name
                    ) data_objects
                    """);
                    var rs = p.executeQuery()) {
                rs.next();
                return new long[] {
                    rs.getLong(1), Math.multiplyExact(rs.getLong(2), size), Math.multiplyExact(rs.getLong(3), size)
                };
            }
        });
        var rows = new ArrayList<Destination>();
        Path state = Config.stateDirectory(ws.root());
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        String id = ws.config().repoId().encoded();
        if (ws.retainedStore().isPresent()) {
            var store = ws.retainedStore().orElseThrow();
            var usage = store.usage();
            long free = usage.usableBytes();
            if (store.byteLimit() != Long.MAX_VALUE)
                free = Math.min(free, Math.max(0, store.byteLimit() - usage.retainedBytes()));
            rows.add(sample(
                    state.resolve("capacity-" + id + "-peer"),
                    today,
                    "Local retained",
                    usage.retainedBytes(),
                    free,
                    totals[2]));
        }
        if (ws.config().hasBackend()) {
            long used = RepositoryCapacity.observe(ws.provider(), size).bytes();
            Long free = null;
            if (ws.config().providerId().equals("filesystem")
                    && ws.config().providerConfig().containsKey("root")) {
                free = Files.getFileStore(Path.of(ws.config().providerConfig().get("root")))
                        .getUsableSpace();
            }
            rows.add(sample(
                    state.resolve("capacity-" + id + "-backend"), today, "Backend estimate", used, free, totals[2]));
        }
        return new CapacityReport(totals[0], totals[1], totals[2] - totals[1], size, List.copyOf(rows));
    }

    /** At most 31 observations per destination. Missing dates are never treated as zero. */
    static Destination sample(Path file, LocalDate today, String name, long used, Long free, long knownData)
            throws IOException {
        var series = new TreeMap<LocalDate, Long>();
        if (!Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 4096)
                throw new IOException("invalid capacity history");
            for (String line : Files.readAllLines(file)) {
                String[] parts = line.split(" ");
                if (parts.length != 2) continue;
                try {
                    LocalDate day = LocalDate.parse(parts[0]);
                    long bytes = Long.parseLong(parts[1]);
                    if (bytes >= 0 && !day.isBefore(today.minusDays(30)) && day.isBefore(today)) series.put(day, bytes);
                } catch (NumberFormatException | java.time.format.DateTimeParseException ignored) {
                    // Partial measurements are not evidence of growth.
                }
            }
        }
        series.put(today, used);
        StringBuilder text = new StringBuilder();
        series.forEach(
                (day, bytes) -> text.append(day).append(" ").append(bytes).append("\n"));
        PrivateFiles.write(file, text.toString());
        Long week = change(series, today, 7), month = change(series, today, 30);
        Long days = null;
        if (free != null) {
            if (free == 0) days = 0L;
            else if (month != null && month > 0) days = (long) Math.ceil(30.0 * free / month);
            else if (month == null && week != null && week > 0) days = (long) Math.ceil(7.0 * free / week);
        }
        boolean warning = free != null && (free == 0 || used >= 9.0 * free || days != null && days <= 7);
        return new Destination(
                name, used, free, used >= knownData ? used - knownData : null, week, month, days, warning);
    }

    private static Long change(TreeMap<LocalDate, Long> series, LocalDate today, int days) {
        Long previous = series.get(today.minusDays(days));
        return previous == null ? null : series.get(today) - previous;
    }
}
