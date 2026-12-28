package io.fginc.syncr.engine;

import io.fginc.syncr.format.Sha256;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/** A device-local rule for publishing local edits, applying indexed history and starting automatic work. */
final class SyncPolicy {
    enum Direction {
        BOTH,
        SEND_ONLY,
        RECEIVE_ONLY
    }

    static final SyncPolicy DEFAULT = new SyncPolicy(Direction.BOTH, List.of());
    private final Direction direction;
    private final List<Window> windows;

    private record Window(LocalTime start, LocalTime end) {
        boolean contains(LocalTime now) {
            return start.isBefore(end)
                    ? !now.isBefore(start) && now.isBefore(end)
                    : !now.isBefore(start) || now.isBefore(end);
        }

        @Override
        public String toString() {
            return start + "-" + end;
        }
    }

    private SyncPolicy(Direction direction, List<Window> windows) {
        this.direction = direction;
        this.windows = List.copyOf(windows);
    }

    static SyncPolicy parse(String direction, String hours) {
        List<Window> windows = new ArrayList<>();
        if (!hours.isBlank()) {
            for (String part : hours.split(",", -1)) {
                String range = part.trim();
                if (windows.size() >= 16
                        || !range.matches("([01][0-9]|2[0-3]):[0-5][0-9]-([01][0-9]|2[0-3]):[0-5][0-9]"))
                    throw new IllegalArgumentException("Use up to 16 daily ranges such as 09:00-17:00, 21:00-01:00.");
                var window = new Window(LocalTime.parse(range.substring(0, 5)), LocalTime.parse(range.substring(6)));
                if (window.start.equals(window.end))
                    throw new IllegalArgumentException("Start and end must differ. Leave blank for all day.");
                windows.add(window);
            }
        }
        return new SyncPolicy(Direction.valueOf(direction), windows);
    }

    private static Path file(Path root) {
        return Config.stateDirectory(root).resolve("sync-policy");
    }

    static SyncPolicy load(Path root) {
        Path path = file(root);
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return DEFAULT;
        try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            String[] fields = new String(in.readNBytes(513), StandardCharsets.UTF_8).split("\n", -1);
            if (fields.length == 4 && fields[0].equals("1") && fields[3].isEmpty()) return parse(fields[1], fields[2]);
        } catch (IllegalArgumentException | IOException e) {
            throw new EngineException("Cannot read local sync policy. Repair .syncr/sync-policy before syncing.", e);
        }
        throw new EngineException("Invalid local sync policy. Repair .syncr/sync-policy before syncing.");
    }

    void save(Path root) throws IOException {
        PrivateFiles.write(file(root), encode());
    }

    private String encode() {
        return "1\n" + direction + "\n" + hours() + "\n";
    }

    private String hours() {
        return String.join(", ", windows.stream().map(Window::toString).toList());
    }

    boolean sends() {
        return direction != Direction.RECEIVE_ONLY;
    }

    boolean receives() {
        return direction != Direction.SEND_ONLY;
    }

    void requireBoth() {
        if (direction != Direction.BOTH)
            throw new EngineException(
                    "This operation changes both copies. Review the folder direction and switch to two-way first.");
    }

    boolean open(ZonedDateTime now) {
        if (windows.isEmpty()) return true;
        for (Window w : windows) if (w.contains(now.toLocalTime())) return true;
        return false;
    }

    /** Walk actual minutes, including both occurrences during a fall-back and none in a gap. */
    ZonedDateTime next(ZonedDateTime now) {
        if (open(now)) return now;
        ZonedDateTime candidate = now.truncatedTo(ChronoUnit.MINUTES);
        do {
            candidate = candidate.plusMinutes(1);
        } while (!open(candidate));
        return candidate;
    }

    String json(ZonedDateTime now) {
        boolean available = open(now);
        String next = available ? "Now" : next(now).format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm xxx"));
        return "{\"direction\":" + Daemon.quote(direction.name()) + ",\"windows\":" + Daemon.quote(hours())
                + ",\"open\":" + available + ",\"next\":" + Daemon.quote(next)
                + ",\"zone\":" + Daemon.quote(now.getZone().getId()) + "}";
    }

    RootSession.PolicyPreview preview(Workspace ws) throws IOException {
        var before = ws.policy();
        StringBuilder text = new StringBuilder("Direction: ")
                .append(before.direction)
                .append(" → ")
                .append(direction)
                .append("\nDaily hours: ")
                .append(windows.isEmpty() ? "all day" : hours())
                .append("\nNext eligible time: ")
                .append(next(ZonedDateTime.now()).format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm xxx")))
                .append(" (a pause still wins)\n");
        String state = ws.root() + "\n" + ws.config().repoId().encoded() + "\n" + before.encode() + encode();
        if (before.direction != direction) {
            if (!ws.state().reader().unfinishedApplies().isEmpty()
                    || !ws.state().reader().unfinishedPublications().isEmpty())
                throw new EngineException("Finish interrupted sync work before changing direction.");
            var outgoing = new Publisher(ws).preview();
            if (!outgoing.complete)
                throw new EngineException("Wait for a complete, stable scan before changing direction.");
            var incoming = incoming(ws);
            state += outgoing.signature() + incoming.signature();
            summarize(text, sends() ? "Eligible to publish" : "Stays local", outgoing);
            summarize(text, receives() ? "Eligible to apply" : "Stays in history", incoming);
            text.append("\nBased on local files and indexed history. Offline devices may have more changes. ")
                    .append("This rule also covers future edits and deletions. Concurrent edits may create conflicts. ")
                    .append("Back up wanted changes before confirming.");
        }
        return new RootSession.PolicyPreview(
                Sha256.hex(Sha256.of(state.getBytes(StandardCharsets.UTF_8))), text.toString());
    }

    static BulkReview.Batch incoming(Workspace ws) throws IOException {
        var projection = ws.state().reader().projection();
        return BulkReview.incomingBatch(projection, Indexer.presented(projection.histories()), ws.ignoreRules());
    }

    private static void summarize(StringBuilder text, String label, BulkReview.Batch batch) {
        text.append("\n")
                .append(label)
                .append(": ")
                .append(batch.actions.size())
                .append(" paths including ")
                .append(batch.removed.size())
                .append(" deletions\n");
        batch.actions.keySet().stream()
                .limit(100)
                .forEach(action -> text.append(action).append('\n'));
        if (batch.actions.size() > 100) text.append("(first 100 shown)\n");
    }
}
