package io.fginc.syncr.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;

/**
 * Whether a folder's automatic work can start. Every worker of the folder shares one instance and
 * asks {@link #on()} while it holds the root's lock, before each step that publishes, downloads,
 * applies or delivers; work a person asks for does not ask. A step that has started finishes.
 *
 * <p>The state is a marker file beside the folder's other local state, so a pause lasts until its deadline or until it is
 * lifted, whatever closes and reopens the folder meanwhile.
 */
public final class Pause {

    static final String FILE_NAME = "paused";

    // A prepared session has a unique instance. Standalone workers start admitted.
    enum Phase {
        OPENING,
        ACTIVE,
        PAUSED,
        STOPPING,
        REMOVED
    }

    private volatile Phase phase = Phase.ACTIVE;

    void opening() {
        phase = Phase.OPENING;
    }

    void activate() {
        if (phase != Phase.OPENING) throw new IllegalStateException("stale activation");
        phase = Phase.ACTIVE;
    }

    Phase phase() {
        Phase current = phase;
        return current == Phase.ACTIVE && on() ? Phase.PAUSED : current;
    }

    boolean automaticAllowed() {
        return phase() == Phase.ACTIVE && inWindow();
    }

    void requireHosted() {
        if (phase != Phase.ACTIVE) throw new EngineException(marker.getParent().getParent() + " is no longer hosted");
    }

    synchronized void stopping() {
        if (phase != Phase.REMOVED) phase = Phase.STOPPING;
    }

    void removed() {
        phase = Phase.REMOVED;
    }

    private java.util.function.Supplier<SyncPolicy> policy = () -> SyncPolicy.DEFAULT;

    Pause(Workspace ws) {
        this(ws, Clock.systemDefaultZone());
    }

    Pause(Workspace ws, Clock clock) {
        this(ws.root(), clock);
        policy = ws::policy;
    }

    boolean inWindow() {
        return policy.get().open(ZonedDateTime.now(clock));
    }

    private final Path marker;
    private volatile boolean on;
    private static final String UNTIL = "until ";
    private volatile Instant until;
    private final Clock clock;
    private Runnable expired = () -> {};

    public static Instant deadline(String period, Clock clock) {
        return switch (period) {
            case "15m" -> clock.instant().plus(Duration.ofMinutes(15));
            case "1h" -> clock.instant().plus(Duration.ofHours(1));
            case "tomorrow" ->
                ZonedDateTime.now(clock)
                        .toLocalDate()
                        .plusDays(1)
                        .atStartOfDay(clock.getZone())
                        .toInstant();
            default -> throw new IllegalArgumentException("choose 15m, 1h or tomorrow");
        };
    }

    void onExpiry(Runnable callback) {
        this.expired = callback;
    }

    /** Paused from the start when {@code root} was left paused. */
    Pause(Path root) {
        this(root, Clock.systemDefaultZone());
    }

    Pause(Path root, Clock clock) {
        this.clock = clock;
        this.marker = marker(root);
        this.on = !Files.notExists(marker, LinkOption.NOFOLLOW_LINKS);
        if (on && Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
            try (var in = Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS)) {
                String value = new String(in.readNBytes(128), java.nio.charset.StandardCharsets.UTF_8).trim();
                if (value.startsWith(UNTIL)) until = Instant.parse(value.substring(UNTIL.length()));
            } catch (IOException | DateTimeParseException ignored) {
                // An unreadable, legacy or malformed marker stays paused until explicit resume.
            }
        }
    }

    /** Whether {@code root} was left paused, for a caller that has no session on it. */
    public static boolean recorded(Path root) {
        return new Pause(root).on();
    }

    private static Path marker(Path root) {
        return Config.stateDirectory(root).resolve(FILE_NAME);
    }

    boolean on() {
        Instant deadline = until;
        if (deadline != null && !clock.instant().isBefore(deadline)) expire(deadline);
        return on;
    }

    private synchronized void expire(Instant expected) {
        if (until != expected) return;
        // Never unlink a newer registration's marker. Its absolute timestamp is also
        // authoritative after restart, even if the daemon was down at expiry.
        until = null;
        on = false;
        expired.run();
    }

    synchronized void setUntil(Instant time) {
        requireHosted();
        if (!time.isAfter(clock.instant())) throw new EngineException("pause deadline has passed");
        if (on() && until == null) throw new EngineException("already paused indefinitely; resume first");
        try {
            PrivateFiles.write(marker, UNTIL + time + "\n");
        } catch (IOException e) {
            throw new EngineException("cannot save temporary pause: " + e.getMessage(), e);
        }
        on = true;
        until = time;
    }

    /** Holds automatic work from here on, even when it then fails because the state cannot be saved. */
    synchronized void set() {
        requireHosted();
        until = null;
        on = true;
        try {
            PrivateFiles.write(marker, "Synchronization is paused; 'syncr daemon resume' lifts it.\n");
        } catch (IOException e) {
            throw new EngineException(
                    "paused only until the folder is next opened: cannot write " + marker + " (" + e.getMessage() + ")",
                    e);
        }
    }

    /** Stays paused when it fails, so that what is running and what is saved agree. */
    synchronized void lift() {
        requireHosted();
        try {
            Files.deleteIfExists(marker);
        } catch (IOException e) {
            throw new EngineException("still paused: cannot remove " + marker + " (" + e.getMessage() + ")", e);
        }
        until = null;
        on = false;
    }
}
