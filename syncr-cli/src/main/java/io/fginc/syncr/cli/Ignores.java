package io.fginc.syncr.cli;

import io.fginc.syncr.engine.FolderSetup;
import io.fginc.syncr.filesystem.IgnoreRules;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Path;

/**
 * The line a folder's registration prints about what it will and will not sync. Registering is
 * the moment the size of a folder is still a choice, and the ignore file is the only place that
 * choice can be made — so both are stated once, where they can still be acted on.
 */
final class Ignores {

    private Ignores() {}

    static void report(PrintWriter out, Path root, boolean defaultsWritten) throws IOException {
        FolderSetup.Inventory inventory = FolderSetup.inventory(root);
        // An ignored directory counts once: the scan does not descend into it, which is the whole
        // point of the rule. Saying "and everything under them" keeps that from reading as three
        // stray files when it is a dependency tree.
        out.printf(
                "will sync %d files, %s; %s leaves out %s%n",
                inventory.files(),
                size(inventory.bytes()),
                IgnoreRules.FILE_NAME,
                inventory.ignored() == 1
                        ? "one path and everything under it"
                        : inventory.ignored() + " paths and everything under them");
        out.printf(
                "%sedit %s to change what is synced%n",
                defaultsWritten ? "written just now with syncr's defaults: " : "", root.resolve(IgnoreRules.FILE_NAME));
        if (!inventory.complete()) {
            out.printf("parts of the folder could not be read; 'syncr inspect %s' lists them%n", root);
        }
    }

    /** Whole units, as the rest of the CLI reports sizes, but never "0 MiB" for a real folder. */
    private static String size(long bytes) {
        if (bytes >= 1L << 30) {
            return (bytes >> 30) + " GiB";
        }
        if (bytes >= 1L << 20) {
            return (bytes >> 20) + " MiB";
        }
        if (bytes >= 1L << 10) {
            return (bytes >> 10) + " KiB";
        }
        return bytes + " bytes";
    }
}
