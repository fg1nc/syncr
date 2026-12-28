package io.fginc.syncr.filesystem;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Recursive {@link WatchService} registration over a root (SYN-017). Events
 * are hints only: they mark paths in a {@link DirtyPaths}; the scanner
 * remains the source of truth. A new directory is registered and its
 * subtree marked, because files created before registration produce no
 * events; an overflow or an invalidated key marks the affected subtree.
 * When registration fails, for instance at the platform's watch limit, the
 * watcher drops to {@link Mode#SCAN_ONLY} and says so in its status rather
 * than watching a subset silently. The state directory and ignored
 * directories are never registered.
 */
public final class Watcher implements AutoCloseable {

    public enum Mode {
        WATCHING,
        SCAN_ONLY
    }

    /** Visible status: mode, registered directories, overflows seen, and what went wrong if anything. */
    public record Status(Mode mode, int directories, long overflows, Optional<String> problem) {}

    /** How a directory is registered; tests substitute a registrar that fails. */
    public interface Registrar {
        Registrar DEFAULT = (dir, service) -> dir.register(
                service,
                StandardWatchEventKinds.ENTRY_CREATE,
                StandardWatchEventKinds.ENTRY_DELETE,
                StandardWatchEventKinds.ENTRY_MODIFY);

        WatchKey register(Path dir, WatchService service) throws IOException;
    }

    private final Path root;
    private final IgnoreRules ignore;
    private final DirtyPaths dirty;
    private final Registrar registrar;
    private final Map<WatchKey, Path> keys = new ConcurrentHashMap<>();
    private final AtomicLong overflows = new AtomicLong();
    private volatile WatchService service;
    private volatile Mode mode = Mode.WATCHING;
    private volatile String problem;
    private volatile boolean running;
    private Thread thread;

    private Watcher(Path root, IgnoreRules ignore, DirtyPaths dirty, Registrar registrar) {
        this.root = root.toAbsolutePath().normalize();
        this.ignore = ignore;
        this.dirty = dirty;
        this.registrar = registrar;
    }

    public static Watcher start(Path root, IgnoreRules ignore, DirtyPaths dirty) {
        return start(root, ignore, dirty, Registrar.DEFAULT);
    }

    public static Watcher start(Path root, IgnoreRules ignore, DirtyPaths dirty, Registrar registrar) {
        Watcher watcher = new Watcher(root, ignore, dirty, registrar);
        watcher.begin();
        return watcher;
    }

    private void begin() {
        try {
            service = root.getFileSystem().newWatchService();
            registerTree(root);
        } catch (IOException | RuntimeException e) {
            scanOnly("cannot watch " + root + ": " + e.getMessage());
            return;
        }
        running = true;
        thread = new Thread(this::loop, "syncr-watch " + root.getFileName());
        thread.setDaemon(true);
        thread.start();
    }

    private void scanOnly(String why) {
        mode = Mode.SCAN_ONLY;
        problem = why;
        running = false;
        WatchService s = service;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // nothing else to release
            }
        }
        keys.clear();
    }

    /** Registers {@code dir} and every directory beneath it that the scanner would visit. */
    private void registerTree(Path dir) throws IOException {
        // A Windows directory stream can capture its first entries as soon as it opens.
        // Register before opening it. walkFileTree calls preVisitDirectory too late for
        // a child created between that snapshot and the start of event delivery.
        ArrayDeque<Path> pending = new ArrayDeque<>();
        pending.push(dir);
        while (!pending.isEmpty()) {
            Path current = pending.pop();
            if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS) || excluded(relative(current), true)) {
                continue;
            }
            keys.put(registrar.register(current, service), current);
            try (var children = Files.newDirectoryStream(current)) {
                for (Path child : children) {
                    if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) pending.push(child);
                }
            }
        }
    }

    private boolean excluded(String rel, boolean directory) {
        if (rel.isEmpty()) {
            return false;
        }
        String first = rel.contains("/") ? rel.substring(0, rel.indexOf('/')) : rel;
        return first.startsWith(IgnoreRules.STATE_DIRECTORY) || ignore.ignores(rel, directory);
    }

    private String relative(Path p) {
        return root.relativize(p.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    private void loop() {
        while (running) {
            WatchKey key;
            try {
                key = service.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (ClosedWatchServiceException e) {
                return;
            }
            Path dir = keys.get(key);
            if (dir == null) {
                key.reset();
                continue;
            }
            handle(dir, key.pollEvents());
            if (!key.reset()) {
                keys.remove(key);
                dirty.markSubtree(relative(dir), System.currentTimeMillis());
            }
        }
    }

    /** Applies one key's events; package-private so tests can feed synthetic events such as OVERFLOW. */
    void handle(Path dir, List<WatchEvent<?>> events) {
        long now = System.currentTimeMillis();
        for (WatchEvent<?> event : events) {
            if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                overflows.incrementAndGet();
                dirty.markSubtree(relative(dir), now);
                continue;
            }
            Path full = dir.resolve((Path) event.context());
            String rel = relative(full);
            boolean directory = Files.isDirectory(full, LinkOption.NOFOLLOW_LINKS);
            if (excluded(rel, directory)) {
                continue;
            }
            if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE && directory && mode == Mode.WATCHING) {
                try {
                    registerTree(full);
                } catch (IOException | RuntimeException e) {
                    scanOnly("cannot watch " + full + ": " + e.getMessage());
                }
                dirty.markSubtree(rel, now);
                continue;
            }
            dirty.mark(rel, now);
        }
    }

    public Status status() {
        return new Status(mode, keys.size(), overflows.get(), Optional.ofNullable(problem));
    }

    @Override
    public void close() {
        running = false;
        WatchService s = service;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // nothing else to release
            }
        }
        if (thread != null) {
            try {
                thread.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
