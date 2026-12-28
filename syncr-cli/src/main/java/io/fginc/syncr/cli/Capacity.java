package io.fginc.syncr.cli;

import io.fginc.syncr.engine.BackendDelivery;
import io.fginc.syncr.engine.CapacityReport;
import io.fginc.syncr.engine.Workspace;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;

@Command(
        name = "capacity",
        description = "Count listed backend objects and report retained disk use. No objects are deleted.")
final class Capacity implements Callable<Integer> {
    @Spec
    CommandSpec spec;

    @Mixin
    SyncrCli.RepositoryOptions repository;

    @Option(
            names = "--warn-at-mib",
            description = "Exit 1 when the observed backend or retained bytes reach this many MiB.")
    Long warnAt;

    @Option(
            names = "--retained-limit-mib",
            description = "Set a persistent local P2P ciphertext ceiling in MiB. Zero clears it.")
    Long retainedLimit;

    @Option(
            names = "--small-commits",
            description = "Estimate additional storage for this many separate small, single-file commits.")
    int commits;

    private static String value(Long amount) {
        return amount == null ? "unknown" : amount.toString();
    }

    private static boolean invalid(Long mib) {
        return mib != null && (mib < 0 || mib > Long.MAX_VALUE / (1L << 20));
    }

    @Override
    public Integer call() throws IOException {
        PrintWriter err = spec.commandLine().getErr();
        PrintWriter out = spec.commandLine().getOut();
        if (repository.secrets.rejected()) {
            err.println(NoSecretArguments.MESSAGE);
            return Exit.USAGE;
        }
        if (invalid(warnAt) || invalid(retainedLimit) || commits < 0) {
            err.println("Expected non-negative counts and MiB values representable in bytes.");
            return Exit.USAGE;
        }
        try (Workspace ws = repository.open()) {
            int size = ws.config().size().b();
            if (retainedLimit != null && ws.retainedStore().isEmpty()) {
                err.println("--retained-limit-mib requires a P2P or hybrid folder");
                return Exit.USAGE;
            }
            long threshold = warnAt == null ? Long.MAX_VALUE : warnAt << 20;
            boolean reached = false;
            out.printf("Object size: %d bytes%n", size);
            if (ws.retainedStore().isPresent()) {
                var store = ws.retainedStore().get();
                var usage = store.usage();
                if (retainedLimit != null)
                    store.saveByteLimit(retainedLimit == 0 ? Long.MAX_VALUE : retainedLimit << 20);
                out.printf(
                        "Local retained: %d bytes, limit: %s, private state (including retained): %d bytes, free: %d bytes%n",
                        usage.retainedBytes(),
                        store.byteLimit() == Long.MAX_VALUE ? "unlimited" : store.byteLimit() + " bytes",
                        usage.privateStateBytes(),
                        usage.usableBytes());
                reached = usage.retainedBytes() >= threshold || usage.retainedBytes() >= store.byteLimit();
                if (ws.config().hybrid())
                    out.printf(
                            "Pending backend roots: %d%n",
                            new BackendDelivery(ws).status().pending());
            }
            var capacity = CapacityReport.measure(ws);
            out.printf(
                    "Applied files: %d logical bytes. Current data objects: %d bytes. History-only data objects: %d bytes. Shared objects counted once.%n",
                    capacity.logical(), capacity.current(), capacity.history());
            for (var report : capacity.destinations()) {
                if (report.name().equals("Backend estimate")) {
                    out.printf(
                            "Backend estimate: %d bytes (%d listed objects). Listings can be incomplete. This is not a provider quota.%n",
                            report.used(), report.used() / size);
                    reached |= report.used() >= threshold;
                }
                out.printf(
                        "%s: overhead and unclassified bytes %s, available bytes %s, 7-day change %s, 30-day change %s, projected days left %s%n",
                        report.name(),
                        value(report.overhead()),
                        value(report.available()),
                        value(report.week()),
                        value(report.month()),
                        value(report.daysLeft()));
                if (report.warning())
                    err.println("Capacity warning for " + report.name() + ". Check quota and preserve history.");
            }
            if (commits > 0)
                out.printf(
                        "Projection: %d additional bytes per destination for %d small commits at three objects each, excluding checkpoints.%n",
                        CapacityReport.smallCommitBytes(size, commits), commits);
            if (commits > 0)
                out.printf(
                        "Assumes %d logical PUTs (one data pack, one changeset and one commit per edit), before retries and verification. Grouping edits can reduce this cost.%n",
                        CapacityReport.smallCommitPuts(commits));
            if (reached)
                err.println("Capacity threshold reached. Review storage and pending work. History has been preserved.");
            return reached ? Exit.FAILURE : Exit.OK;
        }
    }
}
