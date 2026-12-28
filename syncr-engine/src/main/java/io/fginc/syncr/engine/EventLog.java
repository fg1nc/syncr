package io.fginc.syncr.engine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * What happened to this user's folders, one entry per file, kept across restarts in
 * {@code events.log} beside the registry. It names files, so only the owner can read it.
 *
 * <p>It is a record for people: nothing in syncr decides what to sync from it, and a disk that refuses
 * to store it never stops a sync. The last {@value #KEPT} entries stay.
 */
public final class EventLog {

    public enum Type {
        STARTED,
        STOPPED,
        SYNC_ADDED,
        SYNC_REMOVED,
        PAUSED,
        RESUMED,
        UNREACHABLE,
        REACHABLE,
        PROBLEM,
        DEVICE_ADDED,
        DEVICE_REMOVED,
        SETTING,
        CHECKED,
        REPAIRED,
        FILE_ADDED,
        FILE_CHANGED,
        FILE_DELETED,
        FOLDER_ADDED,
        /** The rest of a batch too large to name file by file; the detail is how many. */
        MORE_FILES,
        CONFLICT,
        RESOLVED,
        RESTORED
    }

    /** What a page can ask for. */
    public enum Group {
        ALL,
        FILES,
        SYNCS,
        PROBLEMS;

        boolean has(Type type) {
            return switch (this) {
                case ALL -> true;
                case FILES -> type.ordinal() >= Type.FILE_ADDED.ordinal();
                case SYNCS -> type.ordinal() < Type.FILE_ADDED.ordinal();
                case PROBLEMS -> type == Type.PROBLEM || type == Type.UNREACHABLE || type == Type.CONFLICT;
            };
        }
    }

    /** One file of a publication or of an apply pass. */
    public record Change(Type type, String path, String detail) {
        public Change(Type type, String path) {
            this(type, path, "");
        }
    }

    /**
     * @param id orders the entries of one daemon run; it is not kept across restarts
     * @param root the synced folder, or empty when the entry is about syncr itself
     * @param remote whether the change came from another device
     */
    public record Event(long id, Instant at, Type type, String root, String path, boolean remote, String detail) {}

    public record Page(List<Event> events, boolean more) {}

    static final String FILE = "events.log";
    static final int KEPT = 10_000;
    /** A first sync can hold a hundred thousand files; naming them all would push everything else out. */
    static final int NAMED_PER_BATCH = 1_000;

    private static final String KNOWN = "known";

    private final Path file;
    private final ArrayDeque<Event> events = new ArrayDeque<>();
    private final Set<String> known = new LinkedHashSet<>();
    private long next = 1;
    private volatile Instant lastRestore;

    Instant lastRestore() {
        return lastRestore;
    }
    /** Lines in the file; so many that the next entry rewrites it, when the file cannot be trusted. */
    private int lines = Integer.MAX_VALUE;

    public EventLog(Path configDir) {
        this.file = configDir.resolve(FILE);
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                // Not Files.readAllLines: a crash can cut a line in the middle of a character.
                new String(Files.readAllBytes(file), StandardCharsets.UTF_8)
                        .lines()
                        .forEach(this::read);
            }
        } catch (IOException e) {
            // An unreadable log starts again; the folders are what matters.
        }
    }

    /** The folders that sync here according to the log, so that one added while syncr was stopped is noticed. */
    public synchronized List<String> known() {
        return List.copyOf(known);
    }

    public void add(Type type, Path root, String path, String detail) {
        store(List.of(event(type, root, path, false, detail)));
    }

    public void add(Path root, List<Change> changes, boolean remote) {
        if (changes.isEmpty()) return;
        List<Event> batch = new ArrayList<>();
        for (Change c : changes.subList(0, Math.min(changes.size(), NAMED_PER_BATCH))) {
            batch.add(event(c.type(), root, c.path(), remote, c.detail()));
        }
        int rest = changes.size() - batch.size();
        if (rest > 0) batch.add(event(Type.MORE_FILES, root, "", remote, Integer.toString(rest)));
        store(batch);
    }

    /** The newest entries first. {@code root} and {@code text} may be empty. */
    public synchronized Page page(Group group, String root, String text, int limit) {
        String wanted = text.toLowerCase(Locale.ROOT);
        List<Event> found = new ArrayList<>();
        for (Iterator<Event> it = events.descendingIterator(); it.hasNext(); ) {
            Event e = it.next();
            boolean asked = group.has(e.type())
                    && (root.isEmpty() || e.root().equals(root))
                    && (wanted.isEmpty()
                            || (e.path() + "\n" + e.root() + "\n" + e.detail())
                                    .toLowerCase(Locale.ROOT)
                                    .contains(wanted));
            if (!asked) continue;
            if (found.size() == limit) return new Page(found, true);
            found.add(e);
        }
        return new Page(found, false);
    }

    private static Event event(Type type, Path root, String path, boolean remote, String detail) {
        return new Event(
                0,
                Instant.now(),
                type,
                root == null ? "" : root.toString(),
                path == null ? "" : path,
                remote,
                detail == null ? "" : detail);
    }

    private synchronized void store(List<Event> batch) {
        StringBuilder added = new StringBuilder();
        for (Event e : batch) {
            keep(e);
            if (e.type() == Type.RESTORED) lastRestore = e.at();
            added.append(line(e));
        }
        try {
            if (lines > 2 * KEPT) {
                StringBuilder all = new StringBuilder();
                known.forEach(root ->
                        all.append(KNOWN).append('\t').append(escape(root)).append('\n'));
                events.forEach(e -> all.append(line(e)));
                PrivateFiles.write(file, all.toString());
                lines = known.size() + events.size();
            } else {
                // Not created here: only the rewrite above gives the file its owner-only access.
                Files.write(
                        file,
                        added.toString().getBytes(StandardCharsets.UTF_8),
                        StandardOpenOption.WRITE,
                        StandardOpenOption.APPEND,
                        LinkOption.NOFOLLOW_LINKS);
                lines += batch.size();
            }
        } catch (IOException | RuntimeException e) {
            // Still readable on the page until syncr stops. The next entry writes the whole log again.
            lines = Integer.MAX_VALUE;
        }
    }

    private void keep(Event e) {
        if (e.type() == Type.SYNC_ADDED) known.add(e.root());
        if (e.type() == Type.SYNC_REMOVED) known.remove(e.root());
        events.addLast(new Event(next++, e.at(), e.type(), e.root(), e.path(), e.remote(), e.detail()));
        if (events.size() > KEPT) events.removeFirst();
    }

    private void read(String line) {
        String[] f = line.split("\t", -1);
        if (f.length == 2 && f[0].equals(KNOWN)) {
            known.add(unescape(f[1]));
            return;
        }
        if (f.length != 6) return;
        try {
            keep(new Event(
                    0,
                    Instant.parse(f[0]),
                    Type.valueOf(f[1]),
                    unescape(f[2]),
                    unescape(f[3]),
                    f[4].equals("remote"),
                    unescape(f[5])));
        } catch (DateTimeParseException | IllegalArgumentException e) {
            // Cut short by a crash, or written by a newer syncr.
        }
    }

    private static String line(Event e) {
        return e.at() + "\t" + e.type() + "\t" + escape(e.root()) + "\t" + escape(e.path()) + "\t"
                + (e.remote() ? "remote" : "here") + "\t" + escape(e.detail()) + "\n";
    }

    /** A file name may hold a tab or a line break on Linux and macOS. */
    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r");
    }

    private static String unescape(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 == s.length()) {
                out.append(c);
                continue;
            }
            char escaped = s.charAt(++i);
            out.append(escaped == 't' ? '\t' : escaped == 'n' ? '\n' : escaped == 'r' ? '\r' : escaped);
        }
        return out.toString();
    }
}
