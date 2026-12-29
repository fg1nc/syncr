package io.fginc.syncr.engine;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;

/**
 * Operations allowed on the local control socket. Only the operation and its
 * non-secret arguments travel to the owner. Never forward a command line.
 * The same report is printed by a standalone command and a hosted one.
 */
public enum FolderAction {
    SYNC,
    WATCH,
    CONFLICTS,
    RESOLVE,
    DISCARD,
    HISTORY,
    RESTORE,
    SNAPSHOT,
    VERIFY,
    REPAIR,
    CHECKPOINT,
    CHECKPOINTS,
    PREVIEW,
    MEMBERS,
    GC;

    // Preserve spaces, newlines and absent arguments over the line-based socket.
    public static String encode(String field) {
        return field == null
                ? "-"
                : "." + Base64.getUrlEncoder().encodeToString(field.getBytes(StandardCharsets.UTF_8));
    }

    public static String decode(String field) {
        if (field.equals("-")) return null;
        if (!field.startsWith(".")) throw new EngineException("invalid folder argument");
        return new String(Base64.getUrlDecoder().decode(field.substring(1)), StandardCharsets.UTF_8);
    }

    public String request(Path root, String... args) {
        var line =
                new StringBuilder("folder-action ").append(name()).append(' ').append(encode(root.toString()));
        for (String arg : args) line.append(' ').append(encode(arg));
        return line.toString();
    }

    public boolean run(Workspace ws, PrintWriter out, String... args) throws IOException {
        return switch (this) {
            case SYNC, WATCH -> throw new EngineException("sync requires a coordinator");
            case CONFLICTS -> conflicts(ws, out, args);
            case RESOLVE -> resolve(ws, out, args);
            case DISCARD -> discard(ws, out, args);
            case HISTORY -> history(ws, out, args);
            case SNAPSHOT -> {
                var result = SnapshotRestore.run(
                        ws, java.time.Instant.parse(args[0]), Path.of(args[1]), Boolean.parseBoolean(args[2]), args[3]);
                out.println(result.report());
                out.println("Snapshot ID: " + result.revision());
                yield true;
            }
            case RESTORE -> restore(ws, out, args);
            case VERIFY -> verify(ws, out, args);
            case REPAIR -> repair(ws, out, args);
            case CHECKPOINT -> checkpoint(ws, out, args);
            case CHECKPOINTS -> checkpoints(ws, out, args);
            case PREVIEW -> {
                new Indexer(ws).poll();
                var plan = new Recreation(ws).plan(false);
                out.printf(
                        "Would export %d paths, %d versions, %d conflicts and %d skipped%n",
                        plan.paths(), plan.versions(), plan.conflicts(), plan.skipped());
                out.printf(
                        "Retained file versions total %d logical bytes. Object size is %d bytes.%n",
                        plan.bytes(), ws.config().size().b());
                out.println("A fresh repository ID gets its own namespace at the same storage location.");
                out.println(
                        "Allow room for both copies. Every exported version is checked before announcing the move.");
                plan.notes().forEach(out::println);
                yield true;
            }
            case MEMBERS -> members(ws, out, args);
            case GC -> gc(ws, out, args);
        };
    }

    private static boolean conflicts(Workspace ws, PrintWriter out, String[] args) throws IOException {

        java.util.List<Conflicts.Conflict> conflicts = new Conflicts(ws).list();
        if (conflicts.isEmpty()) {
            out.println("no conflicts");
            return true;
        }
        for (Conflicts.Conflict c : conflicts) {
            out.printf("%s: %d versions%n", c.path(), c.sides().size());
            for (Conflicts.Side side : c.sides()) {
                out.printf("  %s %s%n", side.presentedAtPath() ? "*" : " ", side.describe());
            }
        }
        out.println("resolve with: syncr conflicts resolve <path> --keep <version-id>; discard keeps the '*' version");
        return true;
    }

    private static boolean resolve(Workspace ws, PrintWriter out, String[] args) throws IOException {
        String path = args[0], keep = args[1];
        Resolver.Outcome o = new Resolver(ws)
                .resolve(new io.fginc.syncr.model.RepositoryPath(path), new io.fginc.syncr.model.VersionId(keep));
        out.printf(
                "resolved %s: version %s supersedes %d versions (commit %d)%n",
                o.path(), o.resolution(), o.parents(), o.seq());
        return true;
    }

    private static boolean discard(Workspace ws, PrintWriter out, String[] args) throws IOException {
        String path = args[0];
        Resolver.Outcome o = new Resolver(ws).discard(new io.fginc.syncr.model.RepositoryPath(path));
        out.printf(
                "discarded the other versions of %s: %s supersedes %d versions (commit %d)%n",
                o.path(), o.resolution(), o.parents(), o.seq());
        return true;
    }

    private static boolean history(Workspace ws, PrintWriter out, String[] args) throws IOException {
        String path = args[0];
        java.util.List<History.Entry> entries = new History(ws).list(new io.fginc.syncr.model.RepositoryPath(path));
        out.printf("%s: %d versions%n", path, entries.size());
        for (History.Entry e : entries) {
            String what = switch (e.kind()) {
                case TOMBSTONE -> "deleted";
                case DIRECTORY -> "directory";
                case FILE -> e.size() + " bytes";
            };
            String when = e.mtime()
                    .map(m -> java.time.Instant.ofEpochMilli(m).toString())
                    .orElse("");
            out.printf(
                    "%s %s  %-10s by %s #%d %s%s%s%n",
                    e.atPath() ? "*" : e.head() ? "+" : " ",
                    e.version().id(),
                    what,
                    e.actor().substring(0, 6),
                    e.sequence(),
                    when,
                    e.parents().isEmpty()
                            ? ""
                            : "  after "
                                    + String.join(
                                            ",",
                                            e.parents().stream()
                                                    .map(io.fginc.syncr.model.VersionId::value)
                                                    .toList()),
                    e.head() && !e.atPath() ? "  (current, as a conflict copy)" : "");
        }
        out.println(
                "* at the path, + another current version; restore with: syncr restore <path> --version <id> [--into <dir>]");
        return true;
    }

    private static boolean restore(Workspace ws, PrintWriter out, String[] args) throws IOException {
        String path = args[0], version = args[1];
        Path into = args[2] == null ? null : Path.of(args[2]);
        boolean dryRun = Boolean.parseBoolean(args[3]);
        // An older client sends four arguments and gets the safe default.
        boolean allowIncomplete = args.length > 4 && Boolean.parseBoolean(args[4]);
        if (path == null) {
            Restorer.Report r;
            try {
                r = new Restorer(ws).restore(into.toAbsolutePath().normalize(), dryRun, allowIncomplete);
            } catch (Restorer.IncompleteException e) {
                // The control socket flattens an exception to one line; a report keeps one line per gap.
                out.println(e.getMessage());
                return false;
            }
            out.printf(
                    "%s %d files and %d directories, %d bytes, into %s%n",
                    dryRun ? "plan: restore" : "restored", r.files(), r.directories(), r.bytes(), into);
            r.collisions().forEach(c -> out.println("  ! " + c));
            if (!r.gaps().none()) {
                out.println("  ! this is not the latest state; it goes up to "
                        + r.through().entrySet().stream()
                                .map(e -> "commit " + e.getValue() + " of device " + Gaps.label(e.getKey()))
                                .collect(java.util.stream.Collectors.joining(", ")));
                r.gaps().describe().forEach(line -> out.println("  ! " + line));
            }
            return true;
        }
        History history = new History(ws);
        io.fginc.syncr.model.RepositoryPath p = new io.fginc.syncr.model.RepositoryPath(path);
        io.fginc.syncr.model.VersionId id = new io.fginc.syncr.model.VersionId(version);
        java.util.Optional<Path> target =
                java.util.Optional.ofNullable(into).map(d -> d.toAbsolutePath().normalize());
        History.RestorePlan plan = history.plan(p, id, target);
        if (plan.inPlace()) {
            out.printf(
                    "%s: %s (%d bytes) would replace the current version %s at %s and be published as a new version%n",
                    dryRun ? "plan" : "restoring",
                    id,
                    plan.version().content().length(),
                    plan.parent().map(v -> v.id().value()).orElse("?"),
                    plan.destination());
        } else {
            out.printf(
                    "%s: %s (%d bytes) would be written to %s; history untouched%n",
                    dryRun ? "plan" : "extracting", id, plan.version().content().length(), plan.destination());
        }
        if (dryRun) {
            return true;
        }
        History.Outcome o =
                plan.inPlace() ? history.restoreInPlace(p, id) : history.extract(p, id, target.orElseThrow());
        out.printf(
                "restored %s to %s%s%n",
                id,
                o.destination(),
                o.published().map(n -> " and published it as version " + n).orElse(""));
        return true;
    }

    private static boolean verify(Workspace ws, PrintWriter out, String[] args) throws IOException {
        boolean full = Boolean.parseBoolean(args[0]);
        Verifier.Report r = new Verifier(ws).verify(full);
        if (full) {
            out.printf(
                    "%d actors, %d commits, %d objects checked, %d problems%n",
                    r.actors(), r.commits(), r.objectsChecked(), r.problems().size());
        } else {
            out.printf(
                    "local checksums: %d files, %d problems%n",
                    r.filesChecked(), r.problems().size());
        }
        r.problems().forEach(p -> out.println("  ! " + p));
        return r.ok();
    }

    private static boolean repair(Workspace ws, PrintWriter out, String[] args) throws IOException {
        boolean dryRun = Boolean.parseBoolean(args[0]);
        Repairer.Report r = new Repairer(ws).repair(dryRun);
        out.println(r.summary());
        r.notes().forEach(n -> out.println("  " + n));
        out.println(r.finished());
        return r.ok();
    }

    private static boolean checkpoint(Workspace ws, PrintWriter out, String[] args) throws IOException {

        java.util.Optional<Checkpoints.Written> w = new Checkpoints(ws).write();
        if (w.isEmpty()) {
            out.println("syncr repo checkpoint: this device has published nothing yet; run sync first");
            return false;
        }
        if (w.get().objects() == 0) {
            out.printf(
                    "checkpoint %s/%d already covers everything this device published (%d commits)%n",
                    w.get().actor(), w.get().number(), w.get().lastSeq());
            return true;
        }
        out.printf(
                "wrote checkpoint %s/%d: %d versions, %d commits covered, %d objects%n",
                w.get().actor(),
                w.get().number(),
                w.get().versions(),
                w.get().lastSeq(),
                w.get().objects());
        return true;
    }

    private static boolean checkpoints(Workspace ws, PrintWriter out, String[] args) throws IOException {

        java.util.List<Checkpoints.Available> all = new Checkpoints(ws).available();
        if (all.isEmpty()) {
            out.println("no checkpoints; 'syncr repo checkpoint' writes one");
            return true;
        }
        for (Checkpoints.Available a : all) {
            out.printf(
                    "%s/%d  %d versions, %d commits covered, %s%n",
                    a.checkpoint().subject(),
                    a.checkpoint().number(),
                    a.checkpoint().versionCount(),
                    a.checkpoint().lastSeq(),
                    java.time.Instant.ofEpochMilli(a.checkpoint().displayTimestamp()));
        }
        return true;
    }

    private static boolean members(Workspace ws, PrintWriter out, String[] args) throws IOException {

        new Indexer(ws).poll();
        out.printf("repository %s is in epoch %d%n", ws.config().repoId(), ws.epoch());
        for (Members.Member m : new Members(ws).list()) {
            out.printf(
                    "%s  %s, %d commits%s%n",
                    m.actor(),
                    m.status(),
                    m.commits(),
                    m.lastEpoch().map(e -> ", last published in epoch " + e).orElse(""));
        }
        return true;
    }

    private static boolean gc(Workspace ws, PrintWriter out, String[] args) throws IOException {

        int b = ws.config().size().b();
        Collector.Report r = new Collector(ws).run(false);
        out.printf(
                "walked %d commits and %d checkpoints (%d unreadable); %d objects on the store, %d reachable%n",
                r.commitsWalked(), r.checkpointsWalked(), r.unreadable(), r.objectsOnStore(), r.reachable());
        out.printf(
                "%d unreferenced (%d MiB): %d seen for the first time, %d unreferenced for over %d days%n",
                r.candidates(),
                r.bytes(b, r.candidates()) / (1024 * 1024),
                r.newCandidates(),
                r.deletable(),
                Collector.GRACE.toDays());
        out.printf(
                "Estimated potential savings from unreferenced objects alone: 0 to %d bytes (%d bytes per object).%n",
                r.bytes(b, r.candidates()), b);
        out.println(
                "This estimate depends on complete listings and readable history. Repacking and new writes can change the total. Nothing is freed by this report or by creating a second copy.");
        if (r.unreadable() > 0) out.println("Incomplete scan. No safe savings estimate is available.");
        r.notes().forEach(n -> out.println("  ! " + n));
        out.println("report only; automatic physical deletion is disabled. Retain the objects and "
                + "use this report for backup or export planning.");
        return true;
    }
}
