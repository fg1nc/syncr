package io.fginc.syncr.filesystem;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * The {@link IgnoreRules#FILE_NAME} a new root starts with. A folder that syncs everything under
 * it carries build output, dependency trees and version-control state it will never need on
 * another device, and nothing in the flow used to suggest any of it could be left out.
 *
 * <p>The defaults are written into the folder rather than compiled into the scanner, so they are
 * visible where they apply and a line can simply be deleted. A root that already has the file
 * keeps it untouched.
 */
public final class IgnoreDefaults {

    /**
     * Written verbatim. Every rule carries the reason it is there, because the cost of a wrong
     * default is a file that silently never syncs, and the reader deciding whether to keep it has
     * only this file to go on.
     */
    public static final String TEXT = """
            # What syncr leaves out of this folder, in the gitignore dialect that
            # docs/LOCAL-STATE.md describes. Delete a line to start syncing those paths,
            # add your own, or delete this file to sync everything. It is never synced
            # itself, so each device decides for its own copy.

            # Version control state. A live repository's index and pack files do not
            # survive two devices writing them at once, and a conflict copy inside .git
            # breaks the repository rather than preserving anything; the history is on
            # its remote already.
            .git/
            .hg/
            .svn/

            # Operating system and editor state: rewritten constantly, meaningless on
            # another machine.
            .DS_Store
            Thumbs.db
            desktop.ini
            .idea/
            .vscode/

            # Build and dependency output, rebuilt from the sources beside it and usually
            # the largest thing in a project folder. Delete a line here if you keep real
            # content under that name.
            node_modules/
            build/
            target/
            dist/
            .gradle/
            .venv/
            venv/
            __pycache__/
            """;

    private IgnoreDefaults() {}

    /**
     * Writes the defaults into {@code root}, unless it already has an ignore file: an existing
     * one is the user's, whatever it holds.
     *
     * @return whether the file was written
     */
    public static boolean writeIfAbsent(Path root) throws IOException {
        Path file = root.resolve(IgnoreRules.FILE_NAME);
        if (Files.exists(file)) {
            return false;
        }
        Files.writeString(file, TEXT, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        return true;
    }

    /** What the defaults exclude, for a preview that does not touch the folder. */
    public static IgnoreRules rules() {
        return IgnoreRules.parse(TEXT);
    }
}
