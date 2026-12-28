package io.fginc.syncr.cli;

import io.fginc.syncr.engine.StorePlacement;
import io.fginc.syncr.filesystem.IgnoreRules;
import io.fginc.syncr.filesystem.ScanResult;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.model.Kind;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

/** The first real command: what the scanner sees in a folder, before any repository exists. */
@Command(name = "inspect", description = "Scan a folder and report what syncr would inventory, ignore or refuse.")
final class Inspect implements Callable<Integer> {

    @Spec
    CommandSpec spec;

    @Parameters(index = "0", paramLabel = "<folder>")
    Path folder;

    @Option(names = "--list", description = "Print every inventoried path.")
    boolean list;

    @Option(names = "--no-hash", description = "Skip content hashing; metadata only.")
    boolean noHash;

    @Override
    public Integer call() throws IOException {
        PrintWriter out = spec.commandLine().getOut();
        PrintWriter err = spec.commandLine().getErr();
        IgnoreRules rules = StorePlacement.leavingOutStore(IgnoreRules.load(folder), folder);
        Scanner scanner = noHash ? Scanner.metadataOnly(folder, rules) : Scanner.fresh(folder, rules);
        ScanResult result = scanner.scan();
        if (!result.rootAccessible()) {
            err.println("inspect: " + folder + " is not a readable directory");
            err.flush();
            return Exit.FAILURE;
        }
        long files =
                result.entries().stream().filter(e -> e.kind() == Kind.FILE).count();
        long dirs = result.entries().size() - files;
        long bytes = result.entries().stream().mapToLong(ScanResult.Entry::size).sum();
        out.printf(
                "%s: %d files, %d directories, %d bytes, %d hashed, %d ignored, %d problems, scan %s%n",
                folder,
                files,
                dirs,
                bytes,
                result.hashed(),
                result.ignored(),
                result.problems().size(),
                result.complete()
                        ? "complete"
                        : "INCOMPLETE ("
                                + result.problems().stream()
                                        .filter(p -> p.reason() == ScanResult.Problem.Reason.INACCESSIBLE)
                                        .count()
                                + " unreadable scopes)");
        if (list) {
            for (ScanResult.Entry e : result.entries()) {
                out.printf(
                        "  %-4s %10d  %s%s%n",
                        e.kind() == Kind.FILE ? "file" : "dir", e.size(), e.path(), e.artifact() ? "  [artifact]" : "");
            }
        }
        for (ScanResult.Problem p : result.problems()) {
            out.printf("  ! %-20s %s  (%s)%n", p.reason(), p.localPath(), p.detail());
        }
        out.flush();
        return result.complete() ? Exit.OK : Exit.FAILURE;
    }
}
