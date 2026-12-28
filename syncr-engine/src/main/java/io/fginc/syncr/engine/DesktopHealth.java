package io.fginc.syncr.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** A status poll never scans the provider or waits for a mounted volume to answer. */
final class DesktopHealth {
    private final String key = UUID.randomUUID().toString();
    private volatile Long free, backendFree;
    private volatile boolean held;
    private boolean sampling;
    private long next;
    private long failedSince = -1;

    private static Long available(Path root) {
        try {
            return Files.getFileStore(root).getUsableSpace();
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    private synchronized void sample(Workspace ws) {
        long now = System.currentTimeMillis();
        if (sampling || now < next) return;
        sampling = true;
        Thread.startVirtualThread(() -> {
            try {
                held = ws.bulkReview().pending().stream().anyMatch(h -> !h.approved());
                free = available(ws.root());
                var config = ws.config();
                if (config.hasBackend()
                        && config.providerId().equals("filesystem")
                        && config.providerConfig().containsKey("root")) {
                    backendFree = available(Path.of(config.providerConfig().get("root")));
                }
            } catch (IOException | RuntimeException ignored) {
                // A missing root is already reported separately.
            } finally {
                synchronized (DesktopHealth.this) {
                    next = System.currentTimeMillis() + 5000;
                    sampling = false;
                }
            }
        });
    }

    static boolean low(Long available) {
        return available != null && available < (512L << 20);
    }

    static boolean credentials(String error) {
        String text = error.toLowerCase(Locale.ROOT);
        return text.contains("auth")
                || text.contains("credential")
                || text.contains("passphrase")
                || text.contains("token expired")
                || text.contains("401");
    }

    synchronized List<String> conditions(
            List<Destination> copies, int conflicts, int failures, String error, long now) {
        List<String> kinds = new ArrayList<>();
        if (held) kinds.add("review");
        if (low(free) || low(backendFree)) kinds.add("space");
        if (conflicts > 0) kinds.add("conflict");
        boolean down = copies.stream()
                .anyMatch(d -> d.state() == Destination.State.FAILED
                        || d.state() == Destination.State.OFFLINE
                        || d.state() == Destination.State.NEEDS_ATTENTION);
        if (!down) failedSince = -1;
        else if (failedSince < 0) failedSince = now;
        if (credentials(error) || copies.stream().anyMatch(d -> d.detail() != null && credentials(d.detail())))
            kinds.add("access");
        else if (failures >= 3 || down && now - failedSince >= 60000 && conflicts == 0 && !held) kinds.add("failure");
        return kinds;
    }

    String fields(Workspace ws, RootSession.Status status, List<Destination> copies, List<String> notices) {
        sample(ws);
        var kinds = conditions(
                copies,
                status.conflicts(),
                status.remote().consecutiveFailures(),
                status.remote().lastError().orElse(""),
                System.currentTimeMillis());
        for (String kind : kinds) notices.add(kind + "-" + key);
        return ",\"freeBytes\":" + free + ",\"backendFreeBytes\":" + backendFree + ",\"lowSpace\":"
                + kinds.contains("space") + ",\"accessIssue\":" + kinds.contains("access") + ",\"progress\":"
                + ws.activity.json();
    }
}
