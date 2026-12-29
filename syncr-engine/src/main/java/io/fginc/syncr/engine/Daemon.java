package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Argon2;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * One daemon per user session hosting every registered root (ADR-020,
 * SYN-019): a {@link RootSession} per root, and a control channel on a
 * Unix-domain socket in the user's configuration directory, which the
 * directory's owner-only permissions restrict to that user. The protocol is
 * one request line, then a reply of lines ending with an empty line; the
 * first reply line is {@code OK} or {@code ERROR <why>}. Requests include
 * status, pause, resume, sync, verify, repair, add, remove, ping and stop.
 */
public final class Daemon implements AutoCloseable {

    public static final String SOCKET = "daemon.sock";
    public static final String PID = "daemon.pid";

    /** How a root's passphrase is obtained when the registry names no file; empty skips the root. */
    public interface PassphraseSource {
        PassphraseSource NONE = entry -> Optional.empty();

        Optional<char[]> passphrase(Roots.Entry entry);
    }

    /** A root the daemon could not open, kept visible in status. */
    public record Unopened(Path root, String reason) {}

    private final Path configDir;
    private final Roots roots;
    private final PassphraseSource passphrases;
    // Roots are opened on a background thread while the control socket is already
    // answering, so both of these are read from more than one thread. They change only under
    // this daemon's monitor, which is never held while a passphrase is asked for or a folder
    // is opened by a start, an add or a retry.
    // Sorted by path rather than insertion order, which keeps status output stable.
    private final Map<Path, RootSession> sessions = new java.util.concurrent.ConcurrentSkipListMap<>();
    private final List<Unopened> unopened = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * One act of registering a folder; its identity is what an open is checked against, so a folder
     * removed and added again with the same files is a different registration.
     */
    private static final class Registration {
        private final Path key;
        private final Roots.Entry entry;

        private Registration(Roots.Entry entry) {
            this.key = Roots.canonical(entry.root());
            this.entry = entry;
        }
    }

    /** The registration in force for each folder. Guarded by this daemon's monitor. */
    private final Map<Path, Registration> registrations = new java.util.HashMap<>();

    /** Removed sessions that are still finishing; whoever opens the folder next waits for them. */
    private final Map<Path, RootSession> leaving = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * One lock per folder, held while its workspace is opened or replaced, because its database
     * takes one owner. Taken before the daemon's monitor, never while holding it.
     */
    private final Map<Path, ReentrantLock> gates = new java.util.concurrent.ConcurrentHashMap<>();

    /** Set once the sessions are being closed; nothing is hosted or listened for after it. */
    private boolean closed;

    /** Roots still being opened; a status that hid this would look like an empty daemon. */
    private volatile int opening;

    // A login can precede connectivity. A session that never opened has no RemoteSync loop yet.
    private final ScheduledExecutorService reopen = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("syncr-reopen").factory());

    /**
     * Whether start-up has finished. This is not "opening == 0": that counter reaches zero on the
     * last root, while the peer runtime starts afterwards, so a waiter could see readiness and
     * then find no P2P.
     */
    private volatile boolean ready;

    private final Instant started = Instant.now();
    private final ServerSocketChannel server;
    private final Path socketPath;
    /** What the socket file was when this daemon bound it; see {@link #removeWhatIsStillOurs()}. */
    private final Object socketKey;

    private final RootSession.Listener listener;
    private final EventLog log;
    private boolean stopLogged;
    private final java.util.ArrayDeque<String> events = new java.util.ArrayDeque<>();
    private static final int EVENTS_KEPT = 200;
    private final LocalSync.Settings localSettings;
    private final RemoteSync.Settings remoteSettings;
    private volatile PeerRuntime peerRuntime;

    /**
     * Answering "who is here" outlives a peer reload deliberately. Approving a device reloads the
     * runtime, and an armed offer that died at that moment would take the second device's own
     * browse down with it, mid-pairing.
     */
    private io.fginc.syncr.engine.peer.Discovery discovery;

    private volatile List<String> secretWarnings = List.of();
    private static volatile String programVersion = "";
    private volatile String updateNote;
    private volatile boolean running = true;
    private final Thread acceptor;

    private Daemon(
            Path configDir,
            Roots roots,
            PassphraseSource passphrases,
            LocalSync.Settings localSettings,
            RemoteSync.Settings remoteSettings,
            RootSession.Listener listener)
            throws IOException {
        this.configDir = Roots.ensureConfigDirectory(configDir);
        this.roots = roots;
        this.passphrases = passphrases;
        this.log = new EventLog(this.configDir);
        this.listener = remembering(listener);
        this.localSettings = localSettings;
        this.remoteSettings = remoteSettings;
        this.socketPath = configDir.resolve(SOCKET);
        if (connect(configDir).isPresent()) {
            throw new EngineException("a daemon is already running (socket " + socketPath + ")");
        }
        if (Files.exists(socketPath) && Files.isRegularFile(configDir.resolve(PID))) {
            try {
                long pid =
                        Long.parseLong(Files.readString(configDir.resolve(PID)).trim());
                if (ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isPresent())
                    throw new EngineException("existing daemon is busy or closing");
            } catch (NumberFormatException stale) {
                // Incomplete pid file from an interrupted startup.
            }
        }
        Files.deleteIfExists(socketPath);
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            server.bind(UnixDomainSocketAddress.of(socketPath));
        } catch (IOException | RuntimeException e) {
            // A Unix-domain address is a bounded filesystem path, so a deep configuration
            // directory is a configuration problem the user can fix, not a runtime fault.
            server.close();
            throw new EngineException(
                    "cannot open the daemon control socket at " + socketPath + " (" + e.getMessage()
                            + "); choose a shorter configuration directory with XDG_CONFIG_HOME or -Dsyncr.config",
                    e);
        }
        try {
            Files.setPosixFilePermissions(
                    socketPath, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException ignored) {
            // Windows: the profile directory's ACL protects it
        }
        this.socketKey = identityOf(socketPath);
        Files.writeString(
                configDir.resolve(PID), Long.toString(ProcessHandle.current().pid()));
        // Answer before doing any work. Opening a root scans and hashes it, which on a large
        // folder takes minutes, and the socket was already bound: a client could connect and
        // then wait for the whole scan with nothing to tell it why. `syncr status` now replies
        // straight away and says how many roots are still opening.
        controls = new ControlRequests(this::handle, () -> running = false, note -> this.listener.note(null, note));
        acceptor = new Thread(this::accept, "syncr-control");
        acceptor.setDaemon(true);
        List<Registration> registered = new ArrayList<>();
        synchronized (this) {
            log.add(EventLog.Type.STARTED, null, "", "");
            logRegistryChanges();
            for (Roots.Entry entry : roots.entries()) {
                registered.add(register(entry));
            }
        }
        opening = registered.size();
        acceptor.start();
        Thread opener = new Thread(
                () -> {
                    checkSecretPlacement();
                    try {
                        for (Registration registration : registered) {
                            open(registration, passphrases);
                            opening--;
                        }
                    } finally {
                        // The peer runtime comes up before anyone is told opening is done.
                        // Clearing the counter first let a waiter proceed while P2P was still
                        // starting, so `awaitRootsOpen` returned true and `peerRuntime()` was
                        // empty a moment later.
                        try {
                            reloadPeers();
                        } catch (IOException e) {
                            listener.note(null, "peer runtime did not start: " + e.getMessage());
                        } finally {
                            opening = 0;
                            ready = true;
                        }
                    }
                },
                "syncr-open-roots");
        opener.setDaemon(true);
        opener.start();
    }

    /**
     * Waits until every root has been opened, or the deadline passes. {@link #start} deliberately
     * returns before that, so the control socket answers while a large folder is still being
     * scanned; anything that needs the roots themselves has to say so.
     *
     * @return true if opening finished within the deadline
     */
    public boolean awaitRootsOpen(java.time.Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!ready) {
            if (System.nanoTime() >= deadline) return false;
            Thread.sleep(20);
        }
        return true;
    }

    /** Wraps the listener so the last {@value #EVENTS_KEPT} events stay readable through {@link #events()}. */
    private RootSession.Listener remembering(RootSession.Listener inner) {
        return new RootSession.Listener() {
            private void remember(Workspace ws, String what) {
                String line = Instant.now().toString() + " "
                        + (ws == null ? "daemon" : ws.root().getFileName()) + ": " + what;
                synchronized (events) {
                    events.addLast(line);
                    while (events.size() > EVENTS_KEPT) {
                        events.removeFirst();
                    }
                }
            }

            @Override
            public void published(Workspace ws, Publisher.Outcome o) {
                if (o.published()) {
                    remember(
                            ws,
                            "published commit " + o.seq().map(String::valueOf).orElse("-") + " (" + o.files()
                                    + " files, " + o.directories() + " directories, " + o.tombstones() + " deletions)");
                } else if (!"NOTHING_TO_PUBLISH".equals(o.state()) && !"HELD_FOR_REVIEW".equals(o.state())) {
                    remember(ws, "publication " + o.state());
                }
                log.add(ws.root(), o.changes(), false);
                inner.published(ws, o);
            }

            @Override
            public void pulled(Workspace ws, Indexer.PollReport poll, Applier.Report applied) {
                if (poll.indexed()
                                + applied.applied()
                                + applied.deleted()
                                + applied.directories()
                                + applied.localChanges()
                        > 0) {
                    remember(
                            ws,
                            "indexed " + poll.indexed() + " commits, applied " + applied.applied() + " files, "
                                    + applied.deleted() + " deletions, " + applied.directories() + " directories, "
                                    + applied.localChanges() + " kept local changes");
                }
                log.add(ws.root(), applied.changes(), true);
                inner.pulled(ws, poll, applied);
            }

            @Override
            public void note(Workspace ws, String note) {
                remember(ws, note);
                inner.note(ws, note);
            }

            @Override
            public void happened(Workspace ws, EventLog.Type type, String path, String detail) {
                log.add(type, ws.root(), path, detail);
                inner.happened(ws, type, path, detail);
            }
        };
    }

    /** Folders added or removed from a terminal while no daemon ran. */
    private void logRegistryChanges() {
        List<String> known = log.known();
        List<String> registered = roots.entries().stream()
                .map(e -> Roots.canonical(e.root()).toString())
                .toList();
        known.stream()
                .filter(k -> !registered.contains(k))
                .forEach(k -> log.add(EventLog.Type.SYNC_REMOVED, Path.of(k), "", ""));
        registered.stream()
                .filter(k -> !known.contains(k))
                .forEach(k -> log.add(EventLog.Type.SYNC_ADDED, Path.of(k), "", ""));
    }

    /** What happened to the folders, file by file, kept across restarts. */
    public EventLog log() {
        return log;
    }

    /** The most recent technical lines of this run, oldest first. */
    public List<String> events() {
        synchronized (events) {
            return List.copyOf(events);
        }
    }

    /** The session hosting {@code root}, if any. */
    public Optional<RootSession> session(Path root) {
        return Optional.ofNullable(sessions.get(Roots.canonical(root)));
    }

    /**
     * The version this process reports in its status. Set it before {@link #start}: a caller that
     * finds no version there takes the daemon for one that must be replaced.
     */
    public static void programVersion(String version) {
        programVersion = version;
    }

    /** What the person has to know about a new version this daemon could not move to; null clears it. */
    public void updateNote(String note) {
        updateNote = note;
    }

    /** Asks the daemon to stop, as the control channel's {@code stop} does. */
    public void stop() {
        running = false;
    }

    public static Daemon start(Path configDir, Roots roots, PassphraseSource passphrases, RootSession.Listener listener)
            throws IOException {
        return start(
                configDir, roots, passphrases, LocalSync.Settings.defaults(), RemoteSync.Settings.defaults(), listener);
    }

    public static Daemon start(
            Path configDir,
            Roots roots,
            PassphraseSource passphrases,
            LocalSync.Settings localSettings,
            RemoteSync.Settings remoteSettings,
            RootSession.Listener listener)
            throws IOException {
        // Serialize the stale-socket check and bind across CLI, tray and login launches.
        Path gate = Roots.ensureConfigDirectory(configDir).resolve("startup.lock");
        try (var channel = java.nio.channels.FileChannel.open(
                        gate,
                        java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.WRITE,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS);
                var lock = channel.lock()) {
            if (!lock.isValid()) throw new IOException("cannot lock daemon startup");
            return new Daemon(configDir, roots, passphrases, localSettings, remoteSettings, listener);
        } catch (java.nio.channels.OverlappingFileLockException busy) {
            throw new EngineException("a daemon is already starting", busy);
        }
    }

    /** Change one repository while this daemon holds the registration. A failed
     * operation reopens the original entry, without unregistering other roots. */
    public String changeRepository(Path root, String expected, String operation, String actor, char[] replacement)
            throws IOException {
        ReentrantLock gate = gate(Roots.canonical(root));
        gate.lock();
        try {
            return changeRepositoryWithGate(root, expected, operation, actor, replacement);
        } finally {
            gate.unlock();
        }
    }

    private synchronized String changeRepositoryWithGate(
            Path root, String expected, String operation, String actor, char[] replacement) throws IOException {
        var entry = roots.find(root).orElseThrow(() -> new EngineException("unregistered folder"));
        var folder = entry.root();
        var key = Roots.canonical(folder);
        var config = Config.loadReadOnly(folder);
        if (!config.repoId().encoded().equals(expected))
            throw new EngineException("repository changed, refresh and try again");
        if (config.retained())
            throw new EngineException("This operation requires a storage repository without retained peer history");
        if (!ready) throw new EngineException("wait for the daemon to finish opening folders");
        if (replacement.length == 0
                || java.nio.CharBuffer.wrap(replacement).chars().anyMatch(c -> c == '\n' || c == '\r'))
            throw new EngineException("enter a single-line passphrase");
        SecretPlacement.requireOutside(configDir, folder, List.of());
        var providers = Providers.discover();
        var secrets = credentials(entry.credentialsFile().orElse(null));
        var current = sessions.get(key);
        if (current == null && !operation.equals("passphrase") && !operation.equals("switch"))
            throw new EngineException("Open the folder before changing the repository");
        if (current != null) {
            current.coordinatorLock().lock();
            try {
                sessions.remove(key);
            } finally {
                current.coordinatorLock().unlock();
            }
            current.close();
        }
        try {
            String result;
            if (operation.equals("passphrase")) {
                Workspace.probe(config, replacement.clone(), providers, secrets);
                result = "Updated the local passphrase";
            } else {
                var old = entry.passphraseFile()
                        .orElseThrow(() -> new EngineException("register the current passphrase first"));
                if (operation.equals("retire")) {
                    try (var ws = Workspace.open(folder, PassphraseFiles.read(old), providers, secrets)) {
                        new Indexer(ws).poll();
                        var members = new Members(ws);
                        var id = members.list().stream()
                                .map(Members.Member::actor)
                                .filter(a -> a.encoded().equals(actor))
                                .findFirst()
                                .orElseThrow(() -> new EngineException("choose a full actor ID from Members"));
                        var rotated = members.retire(List.of(id), replacement.clone());
                        result = "Moved to epoch " + rotated.epoch()
                                + ". Update the passphrase on every device you keep.";
                    }
                } else {
                    if (operation.equals("recreate")) {
                        try (var ws = Workspace.open(folder, PassphraseFiles.read(old), providers, secrets)) {
                            new Recreation(ws)
                                    .recreate(configDir, replacement.clone(), config.size(), false, providers, secrets);
                        }
                    } else if (!operation.equals("switch")) throw new EngineException("unknown repository action");
                    var switched = Recreation.switchFolder(
                            configDir, folder, PassphraseFiles.read(old), replacement.clone(), providers, secrets);
                    result = "Switched to " + switched.target().repoId()
                            + ". Keep the old repository and backup. Switch your other devices.";
                }
            }
            Path updated = FolderSetup.updatePassphrase(configDir, folder, replacement);
            roots.put(new Roots.Entry(folder, Optional.of(updated), entry.credentialsFile()));
            roots.save();
            log.add(operation.equals("retire") ? EventLog.Type.DEVICE_REMOVED : EventLog.Type.SETTING, key, "", result);
            checkSecretPlacement();
            return result;
        } finally {
            java.util.Arrays.fill(replacement, '\0');
            unopened.removeIf(u -> Roots.canonical(u.root()).equals(key));
            open(register(roots.find(folder).orElseThrow()), passphrases);
        }
    }

    /**
     * Reports the secrets in use and the repositories that lie in a synchronized folder, each once
     * and for as long as {@link #statusLines} finds them there. The folders stay hosted: closing one
     * would not take back what its history already holds.
     */
    private void checkSecretPlacement() {
        List<String> found;
        try {
            found = new ArrayList<>(SecretPlacement.warnings(configDir));
            found.addAll(StorePlacement.warnings(configDir));
        } catch (IOException | RuntimeException e) {
            listener.note(null, "cannot check where the secret files and repositories are: " + message(e));
            return;
        }
        List<String> known = secretWarnings;
        secretWarnings = found;
        found.stream().filter(line -> !known.contains(line)).forEach(line -> listener.note(null, line));
    }

    /**
     * Registers and opens a root while running; the registry is saved. It takes over from an open
     * of the same folder that is still waiting for a passphrase, and waits for one that already
     * holds the folder's database. A removal that arrives before it finishes makes it fail.
     */
    public RootSession addRoot(Roots.Entry entry) throws IOException {
        Path root = Roots.canonical(entry.root());
        ReentrantLock gate = gate(root);
        gate.lock();
        try {
            Registration registration;
            synchronized (this) {
                RootSession existing = sessions.get(root);
                if (existing != null) {
                    // Already hosted, but the files it reopens from can have moved.
                    if (roots.find(root).filter(entry::equals).isEmpty()) {
                        roots.put(entry);
                        roots.save();
                    }
                    checkSecretPlacement();
                    return existing;
                }
                if (!running) {
                    throw new EngineException("the daemon is stopping");
                }
                roots.put(entry);
                roots.save();
                checkSecretPlacement();
                unopened.removeIf(u -> Roots.canonical(u.root()).equals(root));
                registration = register(roots.find(root).orElseThrow());
            }
            open(registration, passphrases);
            return announce(registration);
        } finally {
            gate.unlock();
        }
    }

    /** The second half of {@link #addRoot}: tells peers about the session, or says why there is none. */
    private synchronized RootSession announce(Registration registration) throws IOException {
        Path root = registration.key;
        if (!current(registration)) {
            throw new EngineException(root + " was removed, or the daemon stopped, while it was being opened");
        }
        RootSession session = sessions.get(root);
        if (session == null) {
            String why = unopened.stream()
                    .filter(u -> Roots.canonical(u.root()).equals(root))
                    .map(Unopened::reason)
                    .findFirst()
                    .orElse("?");
            throw new EngineException("cannot open " + root + ": " + why);
        }
        // A storage-only root is absent from the peer runtime. Rebuilding it here would
        // interrupt unrelated peer workers that may be committing to a live state store.
        if (session.peerReplicator().isPresent()) reloadPeers();
        boolean known = log.known().contains(root.toString());
        log.add(known ? EventLog.Type.REACHABLE : EventLog.Type.SYNC_ADDED, root, "", "");
        listener.note(session.workspace(), "now hosted");
        return session;
    }

    /**
     * Stops hosting a root and unregisters it; the folder and its repository are untouched.
     *
     * <p>Once this returns true the removed registration publishes nothing more: no session of it is
     * installed, whatever was opening or retrying it, and no work of it starts. It waits for the
     * work in progress as {@link RootSession#close()} does, without holding up other folders. It
     * does not wait for an open in progress, which finds itself superseded and lets the folder go.
     */
    public boolean removeRoot(Path root) throws IOException {
        Path key = Roots.canonical(root);
        RootSession session;
        boolean registered;
        try {
            synchronized (this) {
                registrations.remove(key);
                session = sessions.remove(key);
                if (session != null) {
                    session.stopAdmission();
                    leaving.put(key, session);
                    listener.note(session.workspace(), "no longer hosted");
                }
                // Canonical on both sides: unopened entries hold the path as it was
                // registered, so comparing a resolved key against a raw one would
                // leave a removed root sitting in the list for ever.
                unopened.removeIf(u -> Roots.canonical(u.root()).equals(key));
                registered = roots.remove(key);
                if (registered) {
                    roots.save();
                }
            }
        } finally {
            finishLeaving(key);
        }
        synchronized (this) {
            // After the folder's last entries. When it is added again meanwhile it never left the
            // log, and when the daemon has closed the next start notices the removal.
            if (registered && !closed && !registrations.containsKey(key)) {
                log.add(EventLog.Type.SYNC_REMOVED, key, "", "");
            }
            checkSecretPlacement();
        }
        if (session != null && session.peerReplicator().isPresent()) reloadPeers();
        return session != null || registered;
    }

    /** Closes the session removed from {@code key}, or waits for the thread that is closing it. */
    private void finishLeaving(Path key) {
        RootSession session = leaving.get(key);
        if (session != null) {
            session.close();
            leaving.remove(key, session);
        }
    }

    private ReentrantLock gate(Path key) {
        return gates.computeIfAbsent(key, k -> new ReentrantLock());
    }

    /** Puts a new registration in force for the folder, which supersedes any open of an earlier one. */
    private synchronized Registration register(Roots.Entry entry) {
        Registration registration = new Registration(entry);
        registrations.put(registration.key, registration);
        return registration;
    }

    /** Whether a session can still be started for {@code registration}. */
    private synchronized boolean current(Registration registration) {
        return running && !closed && registrations.get(registration.key) == registration;
    }

    /**
     * Rebuilds the peer runtime from what is on disk, which is how a configuration change takes
     * effect on a daemon that keeps running. It is not free, and is not meant to look free: the
     * runtime owns the listener and every session, so each reload closes the sessions this device
     * holds — the ones it dialled and the ones it accepted — and the dialer opens them again from
     * the new configuration within about a second. Nothing durable is lost by that; what it costs
     * is the object in flight, which is fetched again.
     */
    private synchronized void reloadPeers() throws IOException {
        reloadPeers(null);
    }

    private synchronized void reloadPeers(java.net.ServerSocket reserved) throws IOException {
        if (closed) {
            if (reserved != null) throw new IOException("the daemon is stopping");
            return;
        }
        stopPeerRuntime();
        peerRuntime = PeerRuntime.start(configDir, sessions.values(), reserved).orElse(null);
        applyDiscovery();
    }

    private void stopPeerRuntime() {
        if (peerRuntime != null) {
            peerRuntime.close();
            peerRuntime = null;
        }
    }

    /** Starts or stops the responder to match the configuration, keeping armed offers if it can. */
    private void applyDiscovery() {
        if (peerRuntime == null || !peerRuntime.configuration().discovery().enabled()) {
            if (discovery != null) {
                discovery.close();
                discovery = null;
            }
            return;
        }
        if (discovery != null && discovery.running()) return;
        var settings = peerRuntime.configuration().discovery();
        try {
            discovery = new io.fginc.syncr.engine.peer.Discovery(
                    discoverySettings(settings),
                    peerRuntime.deviceId(),
                    peerRuntime.configuration().listener().port(),
                    this::pairingPort);
            discovery.start();
            listener.note(null, "discovery is answering on port " + settings.port());
        } catch (IOException | RuntimeException e) {
            // A port already taken or a stack that refuses multicast must not stop the daemon:
            // everything else about P2P still works, and the browse half still asks.
            discovery = null;
            listener.note(null, "discovery did not start: " + e.getMessage());
        }
    }

    /** Where an introduction goes while a window is open, and zero when none is. */
    private int pairingPort() {
        if (peerRuntime == null) return 0;
        return peerRuntime
                .pairingAddress()
                .map(java.net.InetSocketAddress::getPort)
                .orElse(0);
    }

    private static io.fginc.syncr.engine.peer.Discovery.Settings discoverySettings(
            PeerConfiguration.Discovering configured) {
        String label = configured.label();
        if (label.isBlank()) label = hostLabel();
        return new io.fginc.syncr.engine.peer.Discovery.Settings(
                configured.port(),
                configured.group(),
                configured.group6(),
                label,
                configured.tailscale(),
                configured.hosts());
    }

    private static String hostLabel() {
        try {
            String name = java.net.InetAddress.getLocalHost().getHostName();
            if (name != null && !name.isBlank()) return name.split("\\.")[0];
        } catch (IOException | RuntimeException unknown) {
            // A host that cannot name itself is announced without a label.
        }
        return "";
    }

    public Path configDir() {
        return configDir;
    }

    private void open(Registration registration, PassphraseSource passphrases) {
        open(registration, passphrases, 0);
    }

    /**
     * Opens the folder and hosts it if {@code registration} is still in force by then; otherwise
     * leaves no trace of the attempt. Safe to call without any lock, which is what keeps a
     * passphrase prompt or a slow store from holding up a removal.
     */
    private void open(Registration registration, PassphraseSource passphrases, int attempt) {
        Roots.Entry entry = registration.entry;
        try {
            if (!current(registration)) return;
            if (!Config.exists(entry.root())) {
                notOpened(registration, "not a syncr root (no .syncr/config.properties)");
                return;
            }
            Optional<char[]> passphrase = entry.passphraseFile().isPresent()
                    ? Optional.of(PassphraseFiles.read(entry.passphraseFile().get()))
                    : passphrases.passphrase(entry);
            if (passphrase.isEmpty()) {
                notOpened(registration, "needs a passphrase: register it with a --passphrase-file");
                return;
            }
            ReentrantLock gate = gate(registration.key);
            gate.lock();
            try {
                if (!current(registration)) {
                    java.util.Arrays.fill(passphrase.get(), '\0');
                    return;
                }
                finishLeaving(registration.key);
                Workspace ws = Workspace.open(
                        entry.root(),
                        passphrase.get(),
                        Providers.discover(),
                        credentials(entry.credentialsFile().orElse(null)));
                host(registration, RootSession.prepare(ws, localSettings, remoteSettings, listener));
            } finally {
                gate.unlock();
            }
        } catch (IOException | RuntimeException | Error e) {
            // Errors included: one that escaped would end the thread that opens the other folders,
            // and leave this one neither hosted nor reported as unopened.
            boolean unreachable =
                    e instanceof StorageException storage && storage.kind() == FailureKind.RETRYABLE_TRANSPORT;
            boolean memory = e instanceof Argon2.NotEnoughMemory || e instanceof OutOfMemoryError;
            String reason = e instanceof OutOfMemoryError
                    ? "not enough memory to open the folder"
                    : e.getMessage() == null || e instanceof Error ? e.toString() : e.getMessage();
            if (entry.passphraseFile().isPresent() && (unreachable || memory)) {
                retryLater(
                        registration, unreachable ? EventLog.Type.UNREACHABLE : EventLog.Type.PROBLEM, reason, attempt);
            } else {
                notOpened(registration, reason);
            }
        }
    }

    /** Starts the session's workers if its registration is still in force; closes it otherwise. */
    private void host(Registration registration, RootSession session) {
        synchronized (this) {
            if (current(registration)) {
                session.begin();
                sessions.put(registration.key, session);
                return;
            }
        }
        session.close();
    }

    private synchronized void notOpened(Registration registration, String reason) {
        if (current(registration)) {
            unopened.add(new Unopened(registration.entry.root(), reason));
            log.add(EventLog.Type.PROBLEM, registration.key, "", reason);
        }
    }

    private synchronized void retryLater(Registration registration, EventLog.Type type, String reason, int attempt) {
        if (!current(registration)) return;
        long seconds = Math.min(300L, 5L << Math.min(attempt, 6));
        Unopened failed = new Unopened(registration.entry.root(), reason + " Retrying in " + seconds + " s.");
        unopened.add(failed);
        if (attempt == 0) log.add(type, registration.key, "", reason);
        try {
            reopen.schedule(() -> retry(registration, failed, attempt + 1), seconds, TimeUnit.SECONDS);
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            if (running) throw stopped;
        }
    }

    /** Superseded by a removal, a manual retry, or a newer failure of the same registration. */
    private void retry(Registration registration, Unopened failed, int attempt) {
        synchronized (this) {
            if (!current(registration)
                    || sessions.containsKey(registration.key)
                    || unopened.stream().noneMatch(u -> u == failed)) return;
        }
        open(registration, PassphraseSource.NONE, attempt);
        synchronized (this) {
            unopened.removeIf(u -> u == failed);
            RootSession session = sessions.get(registration.key);
            if (session == null || !current(registration)) return;
            listener.note(session.workspace(), "opened after an earlier attempt failed");
            log.add(EventLog.Type.REACHABLE, registration.key, "", "");
            if (session.peerRepository().isPresent()) {
                try {
                    reloadPeers();
                } catch (IOException e) {
                    listener.note(null, "peer runtime did not start: " + e.getMessage());
                }
            }
        }
    }

    /** Provider secrets as the registry names them: a file this user owns, never a value anyone typed. */
    private static Credentials credentials(Path file) throws IOException {
        if (file == null) return Credentials.none();
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            p.load(in);
        }
        Map<String, String> secrets = new LinkedHashMap<>();
        p.stringPropertyNames().forEach(k -> secrets.put(k, p.getProperty(k)));
        return Credentials.of(secrets);
    }

    private final ControlRequests controls;

    private void accept() {
        while (running) {
            try {
                controls.accept(server.accept());
            } catch (IOException | RuntimeException e) {
                if (running) listener.note(null, "control channel: " + e.getMessage());
            }
        }
    }

    /**
     * Verbs whose argument is a duration, a fingerprint, a choice or tab-separated fields, and
     * never a folder.
     *
     * <p>The argument used to be run through {@link Path#of} for every verb, on the grounds that
     * the ones which are not paths keep the raw word anyway. On Linux and macOS that is merely
     * wasteful, because almost any byte sequence is a legal file name there. On Windows it is
     * fatal: a tab is a control character and a drive letter brings a colon, so
     * {@code peer-offer 60<TAB>Notes<TAB><TAB>C:\folder} was refused as a malformed path before
     * the verb it belongs to was ever looked at — and what that surfaced as was the web
     * interface's share button answering 400, naming nothing that had anything to do with
     * sharing. The verbs below therefore skip that construction; every other verb builds its
     * target exactly as before, including refusing a folder that genuinely will not parse.
     */
    private static final Set<String> NAMES_NO_FOLDER = Set.of(
            "peer-relay-add",
            "peer-backend",
            "peer-listen",
            "folder-status",
            "folder-status-json",
            "folder-action",
            "peer-accept",
            "peer-approve",
            "peer-browse",
            "peer-discover",
            "peer-join",
            "peer-offer");

    private final Object peerCommands = new Object();

    /** Peer configuration is shared by every folder. Keep its previous serialization
     * independently of status and workspace operations. */
    public List<String> handle(String request) {
        if (request.startsWith("peer-")) {
            synchronized (peerCommands) {
                return dispatch(request);
            }
        }
        return dispatch(request);
    }

    private volatile java.util.function.Supplier<String> uiLogin;

    /** Only the owner-only control channel may request a fresh browser login. */
    public void uiLogin(java.util.function.Supplier<String> login) {
        uiLogin = login;
    }

    private List<String> dispatch(String request) {
        String[] words = request.split("\\s+", 2);
        String verb = words[0];
        // Most verbs name a folder. A few take a duration or a fingerprint, which must not be
        // run through a path, so the raw word stays available.
        String argument = words.length > 1 ? words[1].trim() : "";
        Optional<Path> target = words.length > 1 && !NAMES_NO_FOLDER.contains(verb)
                ? Optional.of(Roots.canonical(Path.of(words[1])))
                : Optional.empty();
        return switch (verb) {
            case "ui-login" -> {
                var login = uiLogin;
                yield login == null ? List.of("ERROR web UI is disabled") : List.of("OK", login.get());
            }
            case "folder-action" -> runFolderAction(argument);
            case "folder-status", "folder-status-json" ->
                statusLines(verb.endsWith("-json"), Roots.canonical(Path.of(FolderAction.decode(argument))));
            case "status" -> statusLines(false, null);
            case "status-json" -> statusLines(true, null);
            case "pause-15m", "pause-1h", "pause-tomorrow" -> {
                var until = Pause.deadline(verb.substring(6), java.time.Clock.systemDefaultZone());
                yield forEach(target, s -> s.pauseUntil(until), "paused until " + until);
            }
            case "pause" -> forEach(target, RootSession::pause, "paused");
            case "resume" -> forEach(target, RootSession::resume, "resumed");
            case "sync" -> syncLines(target);
            case "sync-json" -> List.of("OK", syncJson(syncRoots(target)));
            case "verify" -> verifyRoots(target, false);
            case "verify-full" -> verifyRoots(target, true);
            case "repair" -> repairRoots(target);
            case "peer-status" -> peerStatusLines();
            case "peer-status-json" -> peerStatusJson();
            case "peer-sync" -> peerSync(target);
            case "peer-invite" -> peerInvite(target);
            case "peer-accept" -> peerAccept(argument);
            case "peer-pending" -> peerPending();
            case "peer-approve" -> peerApprove(argument);
            case "peer-join" -> peerJoin(argument);
            case "peer-listen" -> peerListen(argument);
            case "peer-forget" -> peerForget(target);
            case "peer-relay-add" -> peerRelayAdd(argument);
            case "peer-relay-remove" -> peerRelayRemove(target);
            case "peer-relay-enable" -> peerRelaySwitch(target, true);
            case "peer-relay-disable" -> peerRelaySwitch(target, false);
            case "peer-backend" -> peerBackend(argument);
            case "peer-discover" -> peerDiscover(argument);
            case "peer-browse" -> peerBrowse(argument);
            case "peer-offer" -> peerOffer(argument);
            case "peer-offers" -> peerOffers();
            case "peer-revoke" -> peerRevoke(target);
            case "add" -> {
                if (target.isEmpty()) {
                    yield List.of("ERROR add needs a folder");
                }
                try {
                    Roots fresh = Roots.load(configDir);
                    Roots.Entry entry = fresh.find(target.get())
                            .orElseThrow(
                                    () -> new EngineException(target.get() + " is not registered; register it first"));
                    RootSession s = addRoot(entry);
                    yield List.of("OK hosting " + s.workspace().root());
                } catch (IOException | RuntimeException e) {
                    yield List.of("ERROR " + e.getMessage());
                }
            }
            case "remove" -> {
                if (target.isEmpty()) {
                    yield List.of("ERROR remove needs a folder");
                }
                try {
                    yield List.of(
                            removeRoot(target.get())
                                    ? "OK no longer hosting " + target.get()
                                    : "ERROR " + target.get() + " is not hosted");
                } catch (IOException | RuntimeException e) {
                    yield List.of("ERROR " + e.getMessage());
                }
            }
            case "stop" -> List.of("OK stopping");
            case "tray-status" -> List.of("OK " + trayStatus());
            case "ping" -> List.of("OK " + ProcessHandle.current().pid());
            default -> List.of("ERROR unknown request " + verb);
        };
    }

    private List<String> verifyRoots(Optional<Path> target, boolean full) {
        List<RootSession> chosen = new ArrayList<>();
        if (target.isPresent()) {
            RootSession s = sessions.get(target.get());
            if (s == null) {
                return List.of("ERROR " + target.get() + " is not hosted by this daemon");
            }
            chosen.add(s);
        } else {
            chosen.addAll(sessions.values());
        }
        List<String> out = new ArrayList<>();
        out.add("OK verified " + chosen.size() + " roots");
        for (RootSession s : chosen) {
            try {
                Verifier.Report r = s.verify(full);
                if (full) {
                    out.add(s.workspace().root()
                            + ": "
                            + r.actors()
                            + " actors, "
                            + r.commits()
                            + " commits, "
                            + r.objectsChecked()
                            + " objects, "
                            + r.problems().size()
                            + " problems");
                } else {
                    out.add(s.workspace().root()
                            + ": local checksums, "
                            + r.filesChecked()
                            + " files, "
                            + r.problems().size()
                            + " problems");
                }
                for (String p : r.problems()) {
                    out.add("  ! " + p);
                }
            } catch (RuntimeException e) {
                out.add(s.workspace().root() + ": failed: " + e.getMessage());
            }
        }
        return out;
    }

    private List<String> repairRoots(Optional<Path> target) {
        List<RootSession> chosen = new ArrayList<>();
        if (target.isPresent()) {
            RootSession s = sessions.get(target.get());
            if (s == null) {
                return List.of("ERROR " + target.get() + " is not hosted by this daemon");
            }
            chosen.add(s);
        } else {
            chosen.addAll(sessions.values());
        }
        List<String> out = new ArrayList<>();
        out.add("OK repaired " + chosen.size() + " roots");
        for (RootSession s : chosen) {
            try {
                Repairer.Report r = s.repair();
                out.add(s.workspace().root() + ": " + r.summary());
                for (String n : r.notes()) {
                    out.add("  " + n);
                }
                out.add(r.finished());
            } catch (RuntimeException e) {
                out.add(s.workspace().root() + ": failed: " + e.getMessage());
            }
        }
        return out;
    }

    /**
     * Builds the invite for a hosted root. No passphrase is needed here and that is the point: the
     * daemon already has the repository open, so it knows the identity and actor rather than
     * re-deriving them, which is what lets the web interface offer this at all.
     */
    private List<String> peerInvite(Optional<Path> target) {
        if (peerRuntime == null) return List.of("ERROR P2P is not configured");
        if (target.isEmpty()) return List.of("ERROR peer-invite needs a folder");
        RootSession session = sessions.get(target.orElseThrow());
        if (session == null || session.peerRepository().isEmpty()) {
            return List.of("ERROR " + target.orElseThrow() + " is not a hosted P2P folder");
        }
        var listener = peerRuntime.configuration().listener();
        String host = listener.host();
        if (!listener.enabled() || host.isBlank() || host.equals("0.0.0.0") || host.equals("::")) {
            // A wildcard says where to accept, never where to dial; an invite carrying it would
            // send the other device nowhere.
            return List.of("ERROR the listener accepts on " + host
                    + ", which is not an address another device can dial; set one with 'syncr peer listen'");
        }
        try {
            var open = session.peerRepository().orElseThrow().open();
            var invite = new PeerInvite(
                    open.repoId(),
                    open.B(),
                    open.epoch(),
                    open.bootstrapHash(),
                    peerRuntime.deviceId(),
                    open.actorId(),
                    host + ":" + listener.port());
            return List.of("OK", invite.encode());
        } catch (IOException | RuntimeException e) {
            return List.of("ERROR " + e.getMessage());
        }
    }

    /**
     * Opens a pairing window the daemon holds itself. Pairing used to require the daemon stopped,
     * which put it permanently out of reach of the web interface, because the interface only
     * exists while the daemon runs.
     */
    private List<String> peerAccept(String target) {
        if (peerRuntime == null) return List.of("ERROR P2P is not configured");
        long seconds = 120;
        if (!target.isEmpty()) {
            try {
                seconds = Long.parseLong(target.trim());
            } catch (NumberFormatException notANumber) {
                return List.of("ERROR peer-accept takes a number of seconds");
            }
        }
        try {
            var address = peerRuntime.openPairing(java.time.Duration.ofSeconds(seconds));
            return List.of(
                    "OK",
                    "pairing " + address.getAddress().getHostAddress() + ":" + address.getPort() + " for " + seconds
                            + "s");
        } catch (IllegalArgumentException | IOException e) {
            return List.of("ERROR " + e.getMessage());
        }
    }

    private List<String> peerPending() {
        if (peerRuntime == null) return List.of("ERROR P2P is not configured");
        List<String> out = new ArrayList<>();
        out.add("OK");
        peerRuntime
                .pairingAddress()
                .ifPresent(address ->
                        out.add("pairing " + address.getAddress().getHostAddress() + ":" + address.getPort()));
        for (var introduction : peerRuntime.pending()) {
            out.add("device=" + introduction.deviceId() + " actor=" + introduction.actor() + " repo="
                    + introduction.repoId());
        }
        if (out.size() == 1) out.add("no device has introduced itself");
        return out;
    }

    private List<String> peerApprove(String target) {
        if (peerRuntime == null) return List.of("ERROR P2P is not configured");
        if (target.isEmpty()) return List.of("ERROR peer-approve needs a device fingerprint");
        try {
            var approved = peerRuntime.approveIntroduced(target.trim(), configDir);
            Path folder = sessions.values().stream()
                    .map(RootSession::workspace)
                    .filter(ws -> ws.config().repoId().hex().equals(approved.repoId()))
                    .map(Workspace::root)
                    .findFirst()
                    .orElse(null);
            log.add(EventLog.Type.DEVICE_ADDED, folder, "", approved.deviceId());
            // The runtime has to pick the new grant up; it is the thing that was refusing the peer.
            reloadPeers();
            return List.of("OK", "approved " + approved.deviceId() + " for repository " + approved.repoId());
        } catch (IllegalArgumentException | IOException e) {
            return List.of("ERROR " + e.getMessage());
        }
    }

    /**
     * Moves the address this device accepts peer sessions on, while it is accepting them. The
     * listener belongs to the peer runtime, so the runtime is rebuilt: the old port stops
     * answering at once and the sessions it carried are closed and dialled again. That is the same
     * interruption a restart caused, without closing and reopening every root around it.
     *
     * <p>An address that cannot be bound puts the previous one back. Saving it would leave this
     * daemon with no listener now and the identical failure at every start, which is a worse place
     * to be than the address that was working a moment ago.
     */
    private synchronized List<String> peerListen(String argument) {
        String wanted = argument.trim();
        InetSocketAddress parsed;
        try {
            parsed = peerAddress(wanted);
        } catch (IllegalArgumentException malformed) {
            return List.of("ERROR " + malformed.getMessage());
        }
        java.net.ServerSocket reserved = null;
        try {
            PeerConfiguration previous = PeerConfiguration.load(configDir);
            // Reserve a different port before touching the working runtime or its file.
            // A same-port interface change can require releasing a wildcard bind first.
            if (peerRuntime != null && peerRuntime.configuration().listener().port() != parsed.getPort()) {
                reserved = new java.net.ServerSocket();
                reserved.bind(parsed, 4);
            }
            previous.withListener(new PeerConfiguration.Listener(parsed.getHostString(), parsed.getPort()))
                    .save(configDir);
            try {
                reloadPeers(reserved);
                reserved = null; // now owned by the endpoint
            } catch (IOException | RuntimeException refused) {
                try {
                    previous.save(configDir);
                    reloadPeers();
                } catch (IOException | RuntimeException lost) {
                    listener.note(null, "peer runtime did not come back: " + message(lost));
                }
                throw refused;
            }
        } catch (IOException | RuntimeException refused) {
            return List.of("ERROR cannot accept peer sessions on " + wanted + ": " + message(refused));
        } finally {
            if (reserved != null) {
                try {
                    reserved.close();
                } catch (IOException ignored) {
                }
            }
        }
        if (peerRuntime == null) {
            return List.of("OK", "listener saved at " + wanted + "; this device hosts no P2P root yet");
        }
        return List.of(
                "OK",
                "now accepting peer sessions on " + wanted,
                "sessions that were open are closed and are being dialled again; nothing was restarted");
    }

    /**
     * Withdraws this device's approval for a folder's peer while the daemon holds it. The grant is
     * disabled and the entry removed, and because the runtime is rebuilt the session that peer
     * holds right now ends here rather than at the next start.
     */
    private synchronized List<String> peerForget(Optional<Path> target) {
        if (target.isEmpty()) return List.of("ERROR peer-forget needs a folder");
        Path folder = target.get();
        try {
            PeerConfiguration config = PeerConfiguration.load(configDir);
            PeerConfiguration.Entry entry = config.find(folder);
            if (entry == null) entry = config.find(resolved(folder));
            if (entry == null) return List.of("ERROR no peer is configured for " + folder);
            try (BorrowedTrust borrowed = borrowedTrust()) {
                borrowed.store().disable(entry.deviceId(), entry.repoId());
            }
            config.withoutRoot(entry.root()).save(configDir);
            reloadPeers();
            return List.of(
                    "OK", "disabled peer " + entry.deviceId() + " for " + entry.root() + "; its session is closed");
        } catch (IOException | RuntimeException e) {
            return List.of("ERROR " + message(e));
        }
    }

    /**
     * Imports a relay admission credential for a folder's repository and starts using it. The
     * checks are {@link io.fginc.syncr.engine.peer.RelayRoutes}'s, the same ones the
     * command makes on a device with no daemon.
     *
     * <p>A relay is a route, not a session: the credential decides the connections made after it,
     * never the one it replaced. The reload closes that one, so the next dial — a second or so
     * later — is the first to present the new credential.
     */
    private synchronized List<String> peerRelayAdd(String argument) {
        String[] parts = argument.split("\t", 4);
        if (parts.length != 4) {
            return List.of(
                    "ERROR peer-relay-add needs a folder, a relay address, a credential file and an" + " issuer key");
        }
        Path folder = Path.of(parts[0]).toAbsolutePath().normalize();
        try {
            PeerConfiguration.Entry peer = approvedPeer(folder);
            InetSocketAddress relay = peerAddress(parts[1].trim());
            var entry = io.fginc.syncr.engine.peer.RelayRoutes.admit(
                    configDir,
                    peer.repoId(),
                    peer.deviceId(),
                    localIdentity().deviceId(),
                    relay.getHostString(),
                    relay.getPort(),
                    Path.of(parts[2].trim()),
                    issuerKey(parts[3].trim()));
            reloadPeers();
            return List.of(
                    "OK",
                    "relay " + entry.address() + " configured for " + folder + " (repo " + entry.repoId() + ")",
                    "direct connections are still tried first; the relay is used only when they fail");
        } catch (IOException | RuntimeException e) {
            return List.of("ERROR " + message(e));
        }
    }

    /** Forgets a folder's relay and deletes its credential, and stops using it from here on. */
    private synchronized List<String> peerRelayRemove(Optional<Path> target) {
        if (target.isEmpty()) return List.of("ERROR peer-relay-remove needs a folder");
        Path folder = target.get();
        try {
            PeerConfiguration.Entry peer = approvedPeer(folder);
            if (!io.fginc.syncr.engine.peer.RelayRoutes.forget(configDir, peer.repoId())) {
                return List.of("OK", "no relay is configured for " + folder);
            }
            reloadPeers();
            return List.of("OK", "relay removed for " + folder + "; connections from here on are direct or nothing");
        } catch (IOException | RuntimeException e) {
            return List.of("ERROR " + message(e));
        }
    }

    /** Stops or resumes using a folder's relay, keeping the credential either way. */
    private synchronized List<String> peerRelaySwitch(Optional<Path> target, boolean enabled) {
        if (target.isEmpty()) return List.of("ERROR peer-relay-enable needs a folder");
        Path folder = target.get();
        try {
            PeerConfiguration.Entry peer = approvedPeer(folder);
            if (!io.fginc.syncr.engine.peer.RelayRoutes.switched(configDir, peer.repoId(), enabled)) {
                return List.of("ERROR no relay is configured for " + folder);
            }
            reloadPeers();
            return List.of(
                    "OK",
                    "relay " + (enabled ? "enabled" : "disabled") + " for " + folder,
                    "it decides the connections made from here on, not the link in place");
        } catch (IOException | RuntimeException e) {
            return List.of("ERROR " + message(e));
        }
    }

    /**
     * Adds a storage backend to a root, so the same folder reaches a peer directly and a server
     * that is always up. Attaching opens the repository, and one writer per root holds inside this
     * process exactly as it does between two, so the daemon hands the root over for the length of
     * the attach and takes it back after — which is also what makes the backend real without a
     * restart.
     *
     * <p>The passphrase and any provider credentials are named as files rather than passed as
     * values, for the reason {@code daemon add} and {@code peer-join} take files: the daemon
     * reopens this root at every start, and a secret it could not read again would leave the
     * folder stopped at the next one. A root already registered with those files need not repeat
     * them.
     */
    private List<String> peerBackend(String argument) {
        ReentrantLock gate = gate(Roots.canonical(Path.of(argument.split("\t", 2)[0])));
        gate.lock();
        try {
            return peerBackendWithGate(argument);
        } finally {
            gate.unlock();
        }
    }

    private synchronized List<String> peerBackendWithGate(String argument) {
        String[] parts = argument.split("\t", 5);
        if (parts.length != 5) {
            return List.of("ERROR peer-backend needs a folder, a provider, a passphrase file, "
                    + "a credentials file and the provider configuration");
        }
        Path given = Path.of(parts[0]).toAbsolutePath().normalize();
        String providerId = parts[1].trim();
        // Keep whatever spelling this folder is already registered under. The daemon keys roots by
        // path, /tmp is a symlink on macOS, and registering the resolved name beside the one that
        // is there would host the same folder twice, from two sessions, over one database.
        Optional<Roots.Entry> registered = roots.find(given);
        Path folder = registered.map(Roots.Entry::root).orElseGet(() -> resolved(given));
        Path passphraseFile = parts[2].isBlank()
                ? registered.flatMap(Roots.Entry::passphraseFile).orElse(null)
                : Path.of(parts[2].trim()).toAbsolutePath();
        if (passphraseFile == null) {
            return List.of("ERROR attaching a backend through a running daemon needs a passphrase file, "
                    + "because the daemon reopens this folder every time it starts");
        }
        Path credentialsFile = parts[3].isBlank()
                ? registered.flatMap(Roots.Entry::credentialsFile).orElse(null)
                : Path.of(parts[3].trim()).toAbsolutePath();
        Map<String, String> providerConfig;
        char[] passphrase;
        try {
            providerConfig = providerConfiguration(parts[4]);
            List<SecretPlacement.Secret> named = SecretPlacement.named(
                    parts[2].isBlank() ? null : passphraseFile, parts[3].isBlank() ? null : credentialsFile);
            named.addAll(SecretPlacement.privateKeys(providerId, providerConfig));
            SecretPlacement.requireOutside(configDir, folder, named);
            StorePlacement.requireApart(configDir, folder, providerId, providerConfig, Optional.empty());
            passphrase = PassphraseFiles.read(passphraseFile);
        } catch (IOException | RuntimeException e) {
            return List.of("ERROR " + message(e));
        }
        RootSession hosted = sessions.remove(folder);
        try {
            if (hosted != null) {
                // Keep the listener closed until the finally block reopens the root. A runtime
                // started without this repository would reject an approved peer reconnecting
                // during the attach with NOT_AUTHORIZED, permanently stopping its retries.
                stopPeerRuntime();
                hosted.close();
            }
            String attached;
            long owed;
            try (Workspace ws = Workspace.attachBackend(
                    folder,
                    providerId,
                    providerConfig,
                    passphrase.clone(),
                    Providers.discover(),
                    credentials(credentialsFile))) {
                attached = ws.root() + " now publishes to " + providerId + " as well, still as repository "
                        + ws.config().repoId() + " and actor " + ws.actor();
                owed = new BackendDelivery(ws).status().pending();
            }
            roots.put(new Roots.Entry(folder, Optional.of(passphraseFile), Optional.ofNullable(credentialsFile)));
            roots.save();
            return List.of(
                    "OK",
                    attached,
                    owed + " commits already captured will be published there first",
                    "still hosted by this daemon; nothing was restarted");
        } catch (IOException | RuntimeException e) {
            return List.of("ERROR " + message(e));
        } finally {
            java.util.Arrays.fill(passphrase, '\0');
            // Whether it worked or not, the daemon takes the root back: an attach that failed must
            // not leave a folder nobody is syncing.
            roots.find(folder).ifPresent(entry -> open(register(entry), passphrases));
            try {
                reloadPeers();
            } catch (IOException | RuntimeException e) {
                listener.note(null, "peer runtime did not come back: " + message(e));
            }
        }
    }

    /** The approved peer of a folder, which is what names the repository a relay route belongs to. */
    private PeerConfiguration.Entry approvedPeer(Path folder) throws IOException {
        PeerConfiguration config = PeerConfiguration.load(configDir);
        // Both spellings, because a folder reached through a symlink was approved under whichever
        // one the person typed, and refusing the other would be a riddle rather than an answer.
        PeerConfiguration.Entry entry = config.find(folder);
        if (entry == null) entry = config.find(resolved(folder));
        if (entry == null) {
            throw new EngineException(folder + " has no approved peer; run syncr peer add first");
        }
        return entry;
    }

    /** The path a root is known by once symlinks are gone; the folder itself when it is not there. */
    private static Path resolved(Path folder) {
        return Roots.canonical(folder);
    }

    private static java.security.PublicKey issuerKey(String base64) {
        try {
            return java.security.KeyFactory.getInstance("Ed25519")
                    .generatePublic(new java.security.spec.X509EncodedKeySpec(
                            java.util.Base64.getDecoder().decode(base64)));
        } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException("the issuer key is not an Ed25519 public key in base64");
        }
    }

    /**
     * The provider configuration as the command built it. It crosses the socket as one field of
     * URL-encoded pairs because a location can hold anything a URL can, including the tab this
     * protocol separates fields with.
     */
    private static Map<String, String> providerConfiguration(String encoded) {
        Map<String, String> config = new LinkedHashMap<>();
        if (encoded.isBlank()) return config;
        for (String pair : encoded.split("&")) {
            int equals = pair.indexOf('=');
            if (equals < 0) throw new IllegalArgumentException("malformed provider configuration");
            config.put(
                    java.net.URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
                    java.net.URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
        }
        return config;
    }

    /** A message a person can read, for an exception that may carry none. */
    private static String message(Throwable e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    /** Turns answering on or off, and remembers it: a responder must survive a restart. */
    private synchronized List<String> peerDiscover(String argument) {
        if (peerRuntime == null) return List.of("ERROR P2P is not configured");
        String choice = argument.trim();
        if (!choice.equals("on") && !choice.equals("off")) return List.of("ERROR peer-discover takes on or off");
        boolean on = choice.equals("on");
        try {
            PeerConfiguration stored = PeerConfiguration.load(configDir);
            PeerConfiguration.Discovering current = stored.discovery();
            var settings = new PeerConfiguration.Discovering(
                    on,
                    current.port(),
                    current.group(),
                    current.group6(),
                    current.label(),
                    current.tailscale(),
                    current.hosts());
            stored.withDiscovery(settings).save(configDir);
            // Reloading all peers would drop active transfers and race rebinding the TCP listener.
            peerRuntime.updateDiscovery(settings);
            applyDiscovery();
            if (!on) return List.of("OK", "discovery is off");
            return List.of(
                    "OK",
                    discovery == null
                            ? "discovery is on in the configuration but the responder did not start"
                            : "discovery is answering on port " + current.port());
        } catch (IOException | RuntimeException e) {
            return List.of("ERROR " + e.getMessage());
        }
    }

    /**
     * Asks who is here. Browsing does not require answering: a device can look without announcing
     * itself, so this builds a client when no responder is running.
     */
    private List<String> peerBrowse(String argument) {
        if (peerRuntime == null) return List.of("ERROR P2P is not configured");
        String[] parts = argument.isEmpty() ? new String[] {"3"} : argument.split("\t", 2);
        long seconds = 3;
        try {
            if (!parts[0].isBlank()) seconds = Long.parseLong(parts[0].trim());
        } catch (NumberFormatException notANumber) {
            return List.of("ERROR peer-browse takes a number of seconds");
        }
        String passphraseFile = parts.length > 1 ? parts[1].trim() : "";
        if (seconds < 1 || seconds > 60) return List.of("ERROR a browse lasts between 1 and 60 seconds");
        var window = java.time.Duration.ofSeconds(seconds);
        try {
            List<io.fginc.syncr.engine.peer.Discovery.Found> found;
            if (discovery != null) {
                found = discovery.browse(window);
            } else {
                try (var client = new io.fginc.syncr.engine.peer.Discovery(
                        discoverySettings(peerRuntime.configuration().discovery()),
                        peerRuntime.deviceId(),
                        peerRuntime.configuration().listener().port())) {
                    found = client.browse(window);
                }
            }
            List<String> out = new ArrayList<>();
            out.add("OK");
            if (passphraseFile.isEmpty()) {
                out.addAll(io.fginc.syncr.engine.peer.Discovery.lines(found));
            } else {
                char[] passphrase = namedPassphrase(passphraseFile);
                try {
                    out.addAll(io.fginc.syncr.engine.peer.Discovery.lines(found, passphrase));
                } finally {
                    java.util.Arrays.fill(passphrase, '\0');
                }
            }
            return out;
        } catch (IOException | RuntimeException e) {
            return List.of("ERROR " + e.getMessage());
        }
    }

    /**
     * Offers one folder for a while. Arming the offer and opening the pairing window are the same
     * act: publishing an invite nobody may introduce themselves against would be an advertisement
     * for a door that is shut.
     */
    private List<String> peerOffer(String argument) {
        if (peerRuntime == null) return List.of("ERROR P2P is not configured");
        if (discovery == null) {
            return List.of("ERROR discovery is not answering; turn it on with 'syncr peer discover on'");
        }
        String[] parts = argument.split("\t", 4);
        if (parts.length != 4) {
            return List.of("ERROR peer-offer needs a duration, a label, a passphrase file and a folder");
        }
        long seconds;
        try {
            seconds = Long.parseLong(parts[0].trim());
        } catch (NumberFormatException notANumber) {
            return List.of("ERROR peer-offer takes a number of seconds");
        }
        if (seconds < 1 || seconds > 3600) return List.of("ERROR an offer lasts between 1 second and 1 hour");
        Path root = Roots.canonical(Path.of(parts[3]));
        RootSession session = sessions.get(root);
        if (session == null || session.peerRepository().isEmpty()) {
            return List.of("ERROR " + root + " is not a hosted P2P folder");
        }
        String label = parts[1].trim();
        if (label.isEmpty()) label = root.getFileName().toString();
        if (label.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 64) {
            return List.of("ERROR a label is at most 64 bytes");
        }
        var window = java.time.Duration.ofSeconds(seconds);
        int port = peerRuntime.configuration().listener().port();
        if (port == 0) return List.of("ERROR the peer listener is not enabled; set one with 'syncr peer listen'");
        String offered = label;
        char[] passphrase;
        try {
            passphrase = offerPassphrase(parts[2].trim(), root);
        } catch (IOException | RuntimeException e) {
            return List.of("ERROR " + e.getMessage());
        }
        try {
            var pairing = peerRuntime.openPairing(window);
            discovery.offer(root.toString(), offered, window, passphrase, local -> inviteFrom(session, local, port));
            return List.of("OK", "offering " + offered + " for " + seconds + "s; pairing on port " + pairing.getPort());
        } catch (IllegalArgumentException | IOException e) {
            return List.of("ERROR " + e.getMessage());
        } finally {
            java.util.Arrays.fill(passphrase, '\0');
        }
    }

    /**
     * The passphrase an offer is sealed under: the file the command named, or the one this root was
     * registered with. Only the path crosses the control socket, as for every other command; the
     * secret is read here, spent once deriving the offer key, and wiped.
     */
    private char[] offerPassphrase(String named, Path root) throws IOException {
        if (!named.isEmpty()) return namedPassphrase(named);
        Optional<Path> registered = Roots.load(configDir).find(root).flatMap(Roots.Entry::passphraseFile);
        if (registered.isEmpty()) {
            throw new EngineException(root
                    + " was registered without a passphrase file; offer it with --passphrase-file, "
                    + "because the invite travels sealed under the repository's passphrase");
        }
        return PassphraseFiles.read(registered.orElseThrow());
    }

    private char[] namedPassphrase(String file) throws IOException {
        Path named = Path.of(file);
        SecretPlacement.requireReadable(configDir, SecretPlacement.named(named, null));
        return PassphraseFiles.read(named);
    }

    /**
     * The invite an asker at {@code local} should be given. A listener bound to a wildcard says
     * where to accept and never where to dial, so the address comes from the route to this
     * particular asker: the tailnet address for a device on the tailnet, the LAN address for one
     * on the LAN, without anybody choosing between them.
     */
    private String inviteFrom(RootSession session, java.net.InetAddress local, int port) {
        try {
            var open = session.peerRepository().orElseThrow().open();
            return new PeerInvite(
                            open.repoId(),
                            open.B(),
                            open.epoch(),
                            open.bootstrapHash(),
                            peerRuntime.deviceId(),
                            open.actorId(),
                            dialable(local, port))
                    .encode();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static String dialable(java.net.InetAddress address, int port) {
        String host = address.getHostAddress();
        int scope = host.indexOf('%');
        if (scope >= 0) host = host.substring(0, scope);
        return (address instanceof java.net.Inet6Address ? "[" + host + "]" : host) + ":" + port;
    }

    private List<String> peerOffers() {
        if (discovery == null) return List.of("OK", "discovery is not answering");
        List<String> out = new ArrayList<>();
        out.add("OK");
        for (var armed : discovery.armed()) {
            out.add("offer " + armed.getKey() + " for " + armed.getValue().toSeconds() + "s more");
        }
        if (out.size() == 1) out.add("nothing is offered");
        return out;
    }

    private List<String> peerRevoke(Optional<Path> target) {
        if (discovery == null) return List.of("ERROR discovery is not answering");
        if (target.isEmpty()) return List.of("ERROR peer-revoke needs a folder");
        boolean removed = discovery.revoke(target.orElseThrow().toString());
        // Nothing offered means nobody should be introducing themselves either; an open window
        // left behind would outlive the reason it was opened.
        if (removed && discovery.armed().isEmpty() && peerRuntime != null) peerRuntime.closePairing();
        return List.of(removed ? "OK no longer offering " + target.orElseThrow() : "ERROR that folder is not offered");
    }

    /**
     * Joins a prepared enrollment without anybody stopping the daemon first.
     *
     * <p>Joining used to be an offline command because it opens the repository, and one writer per
     * root is the rule the embedded database enforces. That made "stop the daemon" the price of
     * adding a folder, which is the wrong trade: the daemon is the writer, so the thing to do is
     * ask it. It already holds the installation identity and the trust store that the join has to
     * meet the other device with, and once the repository is open it hosts the new root itself
     * rather than telling somebody to run two more commands.
     *
     * <p>A passphrase file rather than a passphrase, for the same reason {@code daemon add} takes
     * one: the daemon reopens this root at every start, so a secret it cannot read again would
     * make the folder stop syncing at the next restart.
     */
    private List<String> peerJoin(String argument) {
        String[] parts = argument.split("\t", 5);
        if (parts.length != 5) {
            return List.of("ERROR peer-join needs an address, a peer device, a peer actor, "
                    + "a passphrase file and a folder");
        }
        Path folder = Path.of(parts[4]).toAbsolutePath().normalize();
        Path passphraseFile = Path.of(parts[3]);
        String peerDevice = parts[1].trim();
        String peerActor = parts[2].trim();
        if (sessions.containsKey(Roots.canonical(folder))) return List.of("ERROR " + folder + " is already hosted");
        InetSocketAddress address;
        try {
            address = peerAddress(parts[0].trim());
        } catch (IllegalArgumentException malformed) {
            return List.of("ERROR " + malformed.getMessage());
        }
        char[] passphrase;
        try {
            SecretPlacement.requireOutside(configDir, folder, SecretPlacement.named(passphraseFile, null));
            StorePlacement.requireApart(configDir, folder);
        } catch (IOException | RuntimeException refused) {
            return List.of("ERROR " + message(refused));
        }
        try {
            passphrase = PassphraseFiles.read(passphraseFile);
        } catch (IOException e) {
            return List.of("ERROR cannot read the passphrase file: " + e.getMessage());
        }
        try {
            var enrollment = io.fginc.syncr.engine.peer.PeerEnrollment.load(folder);
            var open = enrollment.open();
            String repoId;
            try (var borrowed = borrowedTrust()) {
                var trust = borrowed.store();
                trust.grant(peerDevice, open.repoId()).ifPresent(previous -> {
                    if (!previous.localActor().equals(open.actorId())) {
                        try {
                            trust.rebindLocalActor(open.repoId(), enrollment.root(), open.actorId());
                        } catch (IOException e) {
                            throw new EngineException(e.getMessage(), e);
                        }
                    }
                });
                trust.approve(peerDevice, open.repoId(), enrollment.root(), open.actorId(), peerActor);
                try (var endpoint = new io.fginc.syncr.engine.peer.PeerEndpoint(
                                localIdentity(), trust, List.of(enrollment));
                        var session = endpoint.connect(address, peerDevice, open.repoId())) {
                    Path staged = enrollment.stageBootstrap(session);
                    byte[] bootstrap;
                    try {
                        bootstrap = Files.readAllBytes(staged);
                    } finally {
                        Files.deleteIfExists(staged);
                    }
                    try (Workspace ws =
                            Workspace.joinPeer(enrollment.root(), passphrase.clone(), bootstrap, (namespace, name) -> {
                                var bytes = new java.io.ByteArrayOutputStream();
                                try {
                                    session.controlGet(namespace, name, bytes);
                                } catch (IOException e) {
                                    throw new EngineException(
                                            "could not fetch membership control " + namespace + "/" + name, e);
                                }
                                return bytes.toByteArray();
                            })) {
                        repoId = ws.config().repoId().hex();
                        PeerConfiguration.load(configDir)
                                .withEntry(new PeerConfiguration.Entry(
                                        ws.root(),
                                        peerDevice,
                                        repoId,
                                        peerActor,
                                        address.getHostString(),
                                        address.getPort(),
                                        true))
                                .save(configDir);
                    }
                }
            }
            // Everything the join borrowed is closed first. The workspace, so that the daemon can
            // open its own — one writer per root holds inside this process exactly as it does
            // between two — and the trust store, because reloading the peer runtime opens it
            // again and a lock does not care that both holders are us.
            // addRoot already rebuilds the peer runtime with the newly registered repository.
            addRoot(new Roots.Entry(folder, Optional.of(passphraseFile.toAbsolutePath()), Optional.empty()));
            return List.of("OK", "joined repository " + repoId + " at " + folder + "; now hosted and syncing");
        } catch (IOException | RuntimeException e) {
            return List.of("ERROR " + message(e));
        } finally {
            java.util.Arrays.fill(passphrase, '\0');
        }
    }

    /**
     * The trust store to approve through: the running runtime's when there is one, so that nothing
     * opens a second view of it, and a freshly opened one on a device whose first act is to join.
     */
    private BorrowedTrust borrowedTrust() throws IOException {
        if (peerRuntime != null) return new BorrowedTrust(peerRuntime.trust(), false);
        return new BorrowedTrust(
                new io.fginc.syncr.engine.peer.PeerTrustStore(PeerConfiguration.trustDirectory(configDir)), true);
    }

    private record BorrowedTrust(io.fginc.syncr.engine.peer.PeerTrustStore store, boolean owned)
            implements AutoCloseable {
        @Override
        public void close() throws IOException {
            if (owned) store.close();
        }
    }

    /** This installation's device key: the runtime's when one is up, so nothing loads a second view of it. */
    private io.fginc.syncr.engine.peer.PeerIdentity localIdentity() throws IOException {
        if (peerRuntime != null) return peerRuntime.identity();
        try {
            return io.fginc.syncr.engine.peer.PeerIdentity.load(PeerConfiguration.identityFile(configDir));
        } catch (IOException | java.security.GeneralSecurityException | RuntimeException absent) {
            throw new EngineException("this installation has no device identity yet; run 'syncr peer identity'");
        }
    }

    /** {@code host:port} or {@code [ipv6]:port}, the one form every peer address takes. */
    private static InetSocketAddress peerAddress(String value) {
        String host;
        String port;
        if (value.startsWith("[")) {
            int close = value.indexOf(']');
            if (close < 0 || close + 2 > value.length() || value.charAt(close + 1) != ':') {
                throw new IllegalArgumentException("an address is host:port or [ipv6]:port");
            }
            host = value.substring(1, close);
            port = value.substring(close + 2);
        } else {
            int colon = value.lastIndexOf(':');
            if (colon <= 0 || colon == value.length() - 1 || value.indexOf(':') != colon) {
                throw new IllegalArgumentException("an address is host:port or [ipv6]:port");
            }
            host = value.substring(0, colon);
            port = value.substring(colon + 1);
        }
        int number;
        try {
            number = Integer.parseInt(port);
        } catch (NumberFormatException notANumber) {
            throw new IllegalArgumentException("an address needs a port from 1 to 65535");
        }
        if (host.isBlank() || number < 1 || number > 65_535) {
            throw new IllegalArgumentException("an address needs a port from 1 to 65535");
        }
        return new InetSocketAddress(host, number);
    }

    private List<String> peerStatusLines() {
        if (peerRuntime == null) return List.of("OK", "P2P is not configured");
        List<String> out = new ArrayList<>();
        out.add("OK");
        if (discovery == null) {
            out.add("discovery: off");
        } else {
            var armed = discovery.armed();
            out.add("discovery: answering on port "
                    + peerRuntime.configuration().discovery().port()
                    + (armed.isEmpty() ? ", nothing offered" : ", offering " + armed.size()));
            for (var offer : armed) {
                out.add("  " + offer.getKey() + " for " + offer.getValue().toSeconds() + "s more");
            }
        }
        if (peerRuntime.configuration().entries().isEmpty()) {
            out.add("P2P listener " + peerRuntime.configuration().listener().address()
                    + "; no peer repositories configured");
            return out;
        }
        for (PeerRuntime.Status status : peerRuntime.statuses()) {
            out.add(status.root() + "  [" + status.connection()
                    + (status.route().isEmpty() ? "" : " via " + status.route()) + "] peer " + status.deviceId());
            out.add("  address: " + status.address());
            out.add("  local recorded: " + status.progress().locallyRecorded()
                    + ", peer retained: " + status.progress().peerRetained()
                    + ", peer indexed: " + status.progress().peerIndexed());
            out.add("  application: " + status.progress().applicationApplied() + " applied, "
                    + status.progress().applicationPending() + " pending ("
                    + status.progress().pendingPaths()
                    + " paths), pending transfers: " + status.progress().pending());
            if (status.error() != null) out.add("  error: " + status.error());
        }
        return out;
    }

    private List<String> peerStatusJson() {
        List<String> out = new ArrayList<>();
        out.add("OK");
        if (peerRuntime == null) {
            out.add("{\"configured\":false,\"peers\":[]}");
            return out;
        }
        StringBuilder json = new StringBuilder("{\"configured\":true,\"device\":")
                .append(quote(peerRuntime.deviceId()))
                .append(",\"listener\":")
                .append(quote(peerRuntime.configuration().listener().address()))
                .append(",\"peers\":[");
        boolean first = true;
        for (PeerRuntime.Status status : peerRuntime.statuses()) {
            if (!first) json.append(',');
            first = false;
            json.append("{\"root\":")
                    .append(quote(status.root().toString()))
                    .append(",\"repository\":")
                    .append(quote(status.repoId()))
                    .append(",\"peer\":")
                    .append(peerJson(status))
                    .append('}');
        }
        out.add(json.append("]}").toString());
        return out;
    }

    private List<String> peerSync(Optional<Path> target) {
        if (peerRuntime == null) return List.of("ERROR P2P is not configured");
        List<RootSession> chosen = new ArrayList<>();
        if (target.isPresent()) {
            RootSession session = sessions.get(target.get());
            if (session == null) return List.of("ERROR " + target.get() + " is not hosted by this daemon");
            chosen.add(session);
        } else {
            chosen.addAll(sessions.values());
        }
        List<String> out = new ArrayList<>();
        out.add("OK");
        for (RootSession session : chosen) {
            try {
                peerRuntime.syncNow(session.workspace().root());
                out.add(session.workspace().root() + ": peer sync requested");
            } catch (IOException | RuntimeException e) {
                out.add(session.workspace().root() + ": waiting for peer: " + e.getMessage());
            }
        }
        return out;
    }

    private SyncResult syncSession(RootSession session) throws IOException {
        session.admitSync();
        try {
            session.enter();
            try {
                return syncAdmitted(session);
            } finally {
                session.coordinatorLock().unlock();
            }
        } finally {
            session.finishSync();
        }
    }

    private SyncResult syncAdmitted(RootSession session) throws IOException {
        var result = session.synchronize();
        var runtime = peerRuntime;
        Path root = session.workspace().root();
        var before = Optional.ofNullable(runtime).flatMap(r -> r.status(root));
        if (before.isPresent()) {
            try {
                runtime.syncNow(root);
            } catch (IOException | RuntimeException e) {
                var status = runtime.status(root).orElse(before.get());
                return result.withPeer(new Destination(
                        "peer",
                        "connected".equals(status.connection()) ? Destination.State.FAILED : Destination.State.OFFLINE,
                        Destination.outstanding(status.progress()),
                        status.lastVerified(),
                        e.getMessage()));
            }
            return result.withPeer(Destination.peer(runtime.status(root).orElseThrow(), false));
        }
        if (!session.workspace().config().hasBackend())
            return result.withPeer(new Destination("peer", Destination.State.UNKNOWN, 0, null, "no configured peer"));
        return result;
    }

    public record Attempt(Path root, SyncResult.State state, String detail) {
        public boolean complete() {
            return state == SyncResult.State.COMPLETE;
        }
    }

    /** Shared response for the loopback HTTP API and the native socket command. */
    public static String syncJson(List<Attempt> results) {
        var failures = results.stream()
                .filter(r -> !r.complete())
                .map(r -> r.root() + ": " + r.detail())
                .toList();
        return "{\"ok\":" + failures.isEmpty() + ",\"action\":\"sync\",\"schema\":1"
                + (failures.isEmpty() ? "" : ",\"error\":" + quote(String.join("; ", failures)))
                + ",\"roots\":"
                + results.stream()
                        .map(r -> "{\"root\":" + quote(r.root().toString()) + ",\"state\":"
                                + quote(r.state().name())
                                + ",\"detail\":" + quote(r.detail()) + ",\"result\":"
                                + quote(r.complete() ? "synced" : "failed: " + r.detail()) + "}")
                        .collect(java.util.stream.Collectors.joining(",", "[", "]"))
                + "}";
    }

    /** Evaluate every selected root before constructing the response header. */
    public List<Attempt> syncRoots(Optional<Path> target) {
        List<Attempt> results = new ArrayList<>();
        if (!ready && target.isEmpty())
            results.add(new Attempt(configDir, SyncResult.State.FAILED, "still opening folders; retry once ready"));
        // The key may be /private/tmp/... while the workspace retains /tmp/...
        // Use the same registration lookup for socket and web callers.
        var key = target.map(Roots::canonical);
        var selected = key.isEmpty()
                ? sessions()
                : Optional.ofNullable(sessions.get(key.get())).stream().toList();
        for (var session : selected) {
            Path root = session.workspace().root();
            try {
                SyncResult result = syncSession(session);
                results.add(new Attempt(root, result.state(), result.detail()));
            } catch (IOException | RuntimeException e) {
                results.add(new Attempt(
                        root,
                        SyncResult.State.FAILED,
                        String.valueOf(e.getMessage()).replace('\n', ' ').replace('\r', ' ')));
            }
        }
        for (var stopped : unopened) {
            if (key.isEmpty() || key.get().equals(Roots.canonical(stopped.root())))
                results.add(new Attempt(stopped.root(), SyncResult.State.FAILED, "not opened: " + stopped.reason()));
        }
        if (target.isPresent() && results.isEmpty())
            results.add(new Attempt(target.get(), SyncResult.State.FAILED, "not hosted by this daemon"));
        return results;
    }

    private List<String> syncLines(Optional<Path> target) {
        var results = syncRoots(target);
        var lines = new ArrayList<String>();
        var firstFailure = results.stream().filter(r -> !r.complete()).findFirst();
        lines.add(firstFailure
                .map(r -> "ERROR " + r.root() + ": " + r.detail())
                .orElse("OK synced " + results.size() + " roots"));
        for (var result : results)
            lines.add(result.root() + ": " + (result.complete() ? "synced: " : "failed: ") + result.detail());
        return lines;
    }

    /** Local dashboard lookup. No provider calls, sync requests or file contents. */
    public FileDiagnosis diagnose(RootSession session, String relative) throws IOException {
        var status = session.status();
        return FileDiagnosis.inspect(
                session.workspace(),
                relative,
                destinations(session, status),
                status.backend().map(BackendDelivery.Status::detail).orElse(null));
    }

    private List<Destination> destinations(RootSession session, RootSession.Status st) {
        List<Destination> result = new ArrayList<>();
        if (session.workspace().config().hasBackend()) result.add(session.backendStatus(st));
        Optional.ofNullable(peerRuntime)
                .flatMap(r -> r.status(st.root()))
                .ifPresent(p -> result.add(Destination.peer(p, st.paused())));
        if (result.isEmpty())
            result.add(new Destination(
                    "peer",
                    st.paused() ? Destination.State.PAUSED : Destination.State.UNKNOWN,
                    0,
                    null,
                    "no configured peer"));
        return result;
    }

    private static String destinationJson(Destination d) {
        return "{\"name\":" + quote(d.name()) + ",\"state\":" + quote(d.state().name()) + ",\"pending\":" + d.pending()
                + ",\"lastVerified\":"
                + (d.lastVerified() == null ? "null" : quote(d.lastVerified().toString()))
                + ",\"detail\":" + (d.detail() == null ? "null" : quote(d.detail())) + "}";
    }

    private List<String> forEach(Optional<Path> target, java.util.function.Consumer<RootSession> action, String did) {
        List<RootSession> chosen = new ArrayList<>();
        if (target.isPresent()) {
            RootSession s = sessions.get(target.get());
            if (s == null) {
                return List.of("ERROR " + target.get() + " is not hosted by this daemon");
            }
            chosen.add(s);
        } else {
            chosen.addAll(sessions.values());
        }
        List<String> out = new ArrayList<>();
        out.add("OK " + did + " " + chosen.size() + " roots");
        for (RootSession s : chosen) {
            try {
                action.accept(s);
                out.add(s.workspace().root() + ": " + did);
            } catch (RuntimeException e) {
                out.set(0, "ERROR " + s.workspace().root() + ": " + e.getMessage());
                out.add(s.workspace().root() + ": failed: " + e.getMessage());
            }
        }
        return out;
    }

    private String trayStatus() {
        if (!unopened.isEmpty()) return "Needs attention";
        boolean paused = false, pending = false, conflicts = false;
        for (var session : sessions.values()) {
            var s = session.status();
            if (s.remote().lastError().isPresent() || !s.local().unstable().isEmpty()) return "Needs attention";
            for (var d : destinations(session, s)) {
                switch (d.state()) {
                    case FAILED, OFFLINE, NEEDS_ATTENTION -> {
                        if (s.conflicts() == 0) return "Needs attention";
                    }
                    case UNKNOWN, ACTIVE, PENDING -> pending = true;
                    default -> {}
                }
            }
            conflicts |= s.conflicts() > 0;
            paused |= s.paused();
            pending |= s.local().pending() > 0
                    || s.backend().filter(b -> !b.complete()).isPresent();
            var peer = Optional.ofNullable(peerRuntime).flatMap(runtime -> runtime.status(s.root()));
            if (peer.isPresent()) {
                if (peer.get().error() != null) return "Needs attention";
                pending |= peer.get().progress().pending() > 0
                        || peer.get().progress().applicationPending() > 0;
            }
        }
        if (conflicts) return "Conflicts";
        if (paused) return "Paused";
        if (!ready) return "Opening folders";
        if (pending) return "Syncing";
        return sessions.isEmpty() ? "No folders" : "Watching";
    }

    /**
     * The devices of a folder, which the page asks for by itself. It reads the store, so it needs the
     * folder's lock, but unlike the command line it does not wait for a sync to give it back.
     */
    public List<String> members(Path folder) {
        try {
            Path root = Roots.canonical(folder);
            RootSession session = sessions.get(root);
            if (session == null) return List.of("ERROR folder is not open");
            var lock = session.coordinatorLock();
            if (!lock.tryLock(500, TimeUnit.MILLISECONDS))
                return List.of("ERROR " + root.getFileName() + " is syncing. Try again when it is done.");
            try {
                if (sessions.get(root) != session) return List.of("ERROR folder is reopening, try again shortly");
                var buffer = new java.io.StringWriter();
                boolean success = FolderAction.MEMBERS.run(session.workspace(), new PrintWriter(buffer, true));
                return List.of(success ? "OK success" : "OK failure", FolderAction.encode(buffer.toString()));
            } finally {
                lock.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of("ERROR interrupted");
        } catch (IOException | RuntimeException e) {
            return List.of(
                    "ERROR " + String.valueOf(e.getMessage()).replace('\n', ' ').replace('\r', ' '));
        }
    }

    /** A negative ownership reply is the only permission to run a standalone fallback. */
    private List<String> runFolderAction(String argument) {
        try {
            String[] fields = argument.split(" ");
            FolderAction action = FolderAction.valueOf(fields[0]);
            Path root = Roots.canonical(Path.of(FolderAction.decode(fields[1])));
            RootSession session = sessions.get(root);
            if (session == null) {
                if (leaving.containsKey(root)) return List.of("ERROR folder still closing");
                if (!ready && roots.find(root).isPresent())
                    return List.of("ERROR folder still opening, try again shortly");
                return List.of("OK unhosted");
            }
            String[] args = java.util.Arrays.stream(fields)
                    .skip(2)
                    .map(FolderAction::decode)
                    .toArray(String[]::new);
            var buffer = new java.io.StringWriter();
            var out = new PrintWriter(buffer);
            boolean success;
            if (action == FolderAction.WATCH) {
                return List.of("ERROR already watched by the daemon. Use syncr status to inspect this folder");
            } else if (action == FolderAction.SYNC) {
                var result = syncSession(session);
                out.println(root + ": " + result.detail());
                result.publication().notes().forEach(n -> out.println("  ! " + n));
                success = result.complete();
            } else {
                var lock = session.coordinatorLock();
                session.enter();
                try {
                    success = action.run(session.workspace(), out, args);
                    if (success) logAction(action, session.workspace().root(), args);
                } finally {
                    lock.unlock();
                }
            }
            return List.of(success ? "OK success" : "OK failure", FolderAction.encode(buffer.toString()));
        } catch (IOException | RuntimeException e) {
            return List.of(
                    "ERROR " + String.valueOf(e.getMessage()).replace('\n', ' ').replace('\r', ' '));
        }
    }

    /** What a terminal asked for runs on the folder itself, past the session that reports to the log. */
    private void logAction(FolderAction action, Path root, String[] args) {
        switch (action) {
            case RESOLVE, DISCARD -> log.add(EventLog.Type.RESOLVED, root, args[0], "");
            case VERIFY -> log.add(EventLog.Type.CHECKED, root, "", "");
            case REPAIR -> log.add(EventLog.Type.REPAIRED, root, "", "");
            case RESTORE -> {
                if (!Boolean.parseBoolean(args[3])) log.add(EventLog.Type.RESTORED, root, args[0], "");
            }
            case SNAPSHOT -> {
                if (!Boolean.parseBoolean(args[2])) log.add(EventLog.Type.RESTORED, root, "", "");
            }
            default -> {}
        }
    }

    private List<String> statusLines(boolean json, Path target) {
        var selected = target == null
                ? List.copyOf(sessions.values())
                : Optional.ofNullable(sessions.get(target)).stream().toList();
        var stopped = unopened.stream()
                .filter(u -> target == null || Roots.canonical(u.root()).equals(target))
                .toList();
        if (target != null && selected.isEmpty() && stopped.isEmpty()) {
            String state = opening > 0 && roots.find(target).isPresent() ? "opening" : "not hosted";
            return List.of(
                    "OK",
                    json
                            ? "{\"roots\":[],\"unopened\":[],\"root\":" + quote(target.toString()) + ",\"state\":"
                                    + quote(state) + "}"
                            : target + "  " + state);
        }
        List<String> out = new ArrayList<>();
        out.add("OK");
        String note = updateNote;
        if (json) {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"pid\":").append(ProcessHandle.current().pid());
            if (!programVersion.isEmpty()) sb.append(",\"version\":").append(quote(programVersion));
            if (note != null) sb.append(",\"updateNote\":").append(quote(note));
            sb.append(",\"started\":\"").append(started).append('"');
            // The text form has always said "opening N more". A caller reading JSON could not tell
            // a daemon that hosts nothing from one that has not opened its roots yet, and start
            // deliberately returns before they are open, so it waited on a guess or not at all.
            sb.append(",\"opening\":").append(opening);
            var controlRuntime = peerRuntime;
            if (controlRuntime != null) {
                sb.append(",\"connectedDevices\":").append(controlRuntime.connectedDevices());
                sb.append(",\"peerDevice\":").append(quote(controlRuntime.deviceId()));
                sb.append(",\"peerListener\":")
                        .append(quote(controlRuntime.configuration().listener().address()));
            } else {
                sb.append(",\"peerDevice\":null,\"peerListener\":null");
            }
            sb.append(",\"roots\":[");
            boolean first = true;
            List<String> notices = new ArrayList<>();
            for (RootSession s : selected) {
                RootSession.Status st = s.status();
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append("{\"root\":")
                        .append(quote(st.root().toString()))
                        .append(",\"repository\":")
                        .append(quote(st.repoId()))
                        .append(",\"provider\":")
                        .append(quote(st.provider()))
                        .append(",\"manualSyncs\":")
                        .append(s.manualSyncs())
                        .append(",\"policy\":")
                        .append(s.workspace().policy().json(java.time.ZonedDateTime.now()))
                        .append(",\"paused\":")
                        .append(st.paused())
                        .append(",\"watch\":")
                        .append(quote(st.local().watcher().mode().name()))
                        .append(",\"watchedDirectories\":")
                        .append(st.local().watcher().directories())
                        .append(",\"pendingSignals\":")
                        .append(st.local().pending())
                        .append(",\"unstable\":")
                        .append(st.local().unstable().size())
                        .append(",\"lastScan\":")
                        .append(quote(st.local().lastScan().toString()))
                        .append(",\"lastPoll\":")
                        .append(quote(st.remote().lastPoll().toString()))
                        .append(",\"nextPoll\":")
                        .append(quote(st.remote().nextPoll().toString()))
                        .append(",\"detection\":")
                        .append(quote(st.remote().detection()))
                        .append(",\"polls\":")
                        .append(st.remote().polls())
                        .append(",\"probes\":")
                        .append(st.remote().probes())
                        .append(",\"remoteFailures\":")
                        .append(st.remote().consecutiveFailures())
                        .append(",\"remoteError\":")
                        .append(st.remote().lastError().map(Daemon::quote).orElse("null"))
                        .append(",\"conflicts\":")
                        .append(st.conflicts());
                // Whether this folder can do P2P at all, which is not the same as having a peer
                // configured: a fresh `peer init` root has no peers yet and still has an invite
                // to offer. The web interface needs the first to know what it may share.
                st.backend()
                        .ifPresent(backend -> sb.append(",\"backend\":{\"delivered\":")
                                .append(backend.delivered())
                                .append(",\"pending\":")
                                .append(backend.pending())
                                .append(",\"detail\":")
                                .append(backend.detail() == null ? "null" : quote(backend.detail()))
                                .append('}'));
                var copies = destinations(s, st);
                sb.append(s.workspace().health.fields(s.workspace(), st, copies, notices));
                sb.append(",\"destinations\":")
                        .append(copies.stream()
                                .map(Daemon::destinationJson)
                                .collect(java.util.stream.Collectors.joining(",", "[", "]")));
                sb.append(",\"peerHosted\":")
                        .append(Optional.ofNullable(sessions.get(Roots.canonical(st.root())))
                                .map(session -> session.peerRepository().isPresent())
                                .orElse(false));
                Optional.ofNullable(peerRuntime)
                        .flatMap(runtime -> runtime.status(st.root()))
                        .ifPresent(peer -> sb.append(",\"peer\":").append(peerJson(peer)));
                sb.append('}');
            }
            sb.append("],\"unopened\":[");
            first = true;
            for (Unopened u : stopped) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append("{\"root\":")
                        .append(quote(u.root().toString()))
                        .append(",\"reason\":")
                        .append(quote(u.reason()))
                        .append('}');
            }
            sb.append(']');
            if (target == null) {
                if (!stopped.isEmpty()) notices.add("unopened");
                if (controlRuntime != null && !controlRuntime.pending().isEmpty()) notices.add("pairing");
                var restore = log.lastRestore();
                if (restore != null && restore.isAfter(Instant.now().minusSeconds(120)))
                    notices.add("restored-" + restore.toEpochMilli());
                sb.append(",\"notices\":")
                        .append(notices.stream()
                                .map(Daemon::quote)
                                .collect(java.util.stream.Collectors.joining(",", "[", "]")));
                sb.append(",\"warnings\":[");
                sb.append(String.join(
                        ",", secretWarnings.stream().map(Daemon::quote).toList()));
                sb.append(']');
            }
            sb.append('}');
            out.add(sb.toString());
            return out;
        }
        if (target == null)
            out.add("daemon pid " + ProcessHandle.current().pid() + ", up since " + started
                    + (opening > 0 ? ", opening " + opening + " more" : "") + ", " + sessions.size()
                    + " roots" + (programVersion.isEmpty() ? "" : ", version " + programVersion));
        if (target == null && note != null) out.add(note);
        if (target == null) out.addAll(secretWarnings);
        for (RootSession s : selected) {
            RootSession.Status st = s.status();
            Watchers w = new Watchers(st);
            out.add(st.root() + "  [" + st.provider() + " " + st.repoId() + "]" + (st.paused() ? "  PAUSED" : ""));
            out.add("  local:  " + w.local());
            out.add("  remote: " + w.remote());
            destinations(s, st).forEach(d -> out.add("  destination " + d));
            st.backend()
                    .ifPresent(backend -> out.add("  backend: "
                            + (backend.complete()
                                    ? "published " + backend.delivered() + " commits"
                                    : backend.pending() + " commits not yet on the backend")
                            + (backend.detail() == null ? "" : " (" + backend.detail() + ")")));
            if (st.conflicts() > 0) {
                out.add("  conflicts: " + st.conflicts() + " (syncr conflicts list --folder " + st.root() + ")");
            }
            Optional.ofNullable(peerRuntime)
                    .flatMap(runtime -> runtime.status(st.root()))
                    .ifPresent(peer -> {
                        out.add("  peer: " + peer.connection() + " at " + peer.address());
                        out.add("  delivery: local recorded " + peer.progress().locallyRecorded()
                                + ", peer retained " + peer.progress().peerRetained()
                                + ", peer indexed " + peer.progress().peerIndexed()
                                + ", application " + (peer.progress().applicationPending() == 0 ? "applied" : "pending")
                                + ", pending transfers " + peer.progress().pending());
                        if (peer.error() != null) out.add("  peer error: " + peer.error());
                    });
        }
        for (Unopened u : stopped) {
            out.add(u.root() + "  NOT OPENED: " + u.reason());
        }
        return out;
    }

    /** Human lines for one root's status. */
    private record Watchers(RootSession.Status st) {
        String local() {
            LocalSync.Status l = st.local();
            String mode = l.watcher().mode() == io.fginc.syncr.filesystem.Watcher.Mode.WATCHING
                    ? "watching " + l.watcher().directories() + " directories"
                    : "scan-only (" + l.watcher().problem().orElse("watch unavailable") + ")";
            return mode + ", " + l.pending() + " pending, last scan " + ago(l.lastScan())
                    + (l.unstable().isEmpty() ? "" : ", still changing: " + l.unstable());
        }

        String remote() {
            RemoteSync.Status r = st.remote();
            String health = r.consecutiveFailures() == 0
                    ? "ok"
                    : r.consecutiveFailures() + " failures, " + r.lastError().orElse("");
            return r.detection() + ", last poll " + ago(r.lastPoll()) + ", next " + in(r.nextPoll()) + ", "
                    + r.commitsIndexed() + " commits indexed, " + r.filesApplied() + " paths applied, " + health;
        }

        private static String ago(Instant t) {
            if (t.equals(Instant.EPOCH)) {
                return "never";
            }
            long s = java.time.Duration.between(t, Instant.now()).toSeconds();
            return s < 1 ? "just now" : s + " s ago";
        }

        private static String in(Instant t) {
            long s = java.time.Duration.between(Instant.now(), t).toSeconds();
            return s <= 0 ? "now" : "in " + s + " s";
        }
    }

    public static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private static String peerJson(PeerRuntime.Status status) {
        PeerProgress.Summary p = status.progress();
        return "{\"device\":" + quote(status.deviceId())
                + ",\"address\":" + quote(status.address())
                + ",\"connection\":" + quote(status.connection())
                + ",\"route\":" + quote(status.route())
                + ",\"error\":" + (status.error() == null ? "null" : quote(status.error()))
                + ",\"localRecorded\":" + p.locallyRecorded()
                + ",\"peerRetained\":" + p.peerRetained()
                + ",\"peerIndexed\":" + p.peerIndexed()
                + ",\"applicationPending\":" + p.applicationPending()
                + ",\"applicationApplied\":" + p.applicationApplied()
                + ",\"pendingTransfers\":" + p.pending()
                + ",\"pendingPaths\":" + p.pendingPaths()
                + "}";
    }

    // --------------------------------------------------------------------------------------
    // Discovery for a caller inside this process (SYN-061). The control verbs above name a
    // passphrase *file*, because the only thing that crosses a control socket is a path and the
    // secret is read by the side that needs it. A browser form has no file to name: it hands over
    // characters. Writing those to a temporary file to feed them back through the verb would put a
    // repository passphrase on disk, outside the owner-only secrets directory, for no reason other
    // than to keep one code path — and the web interface runs in this very process, so the honest
    // answer is to call in. Everything below is the same work the verbs do, entered one step
    // earlier; nothing here is a second way to be trusted.
    // --------------------------------------------------------------------------------------

    /** One offered folder as a browse saw it: a label anyone can read, and an invite the passphrase opened. */
    public record NearbyOffer(String label, Optional<String> invite) {}

    /** One device a browse found, with where to dial it, where to introduce, and what it was offering. */
    public record Nearby(
            String device,
            String label,
            String address,
            Optional<String> pairing,
            String route,
            List<NearbyOffer> offers) {}

    /** Whether this daemon is answering probes. Browsing works either way; being found does not. */
    public boolean answeringDiscovery() {
        return discovery != null;
    }

    /**
     * Asks who is here and opens what {@code passphrase} unlocks, with a null passphrase meaning
     * "list the labels and open nothing". The unopened offers stay in the answer rather than being
     * dropped: on a shared network most of what replies belongs to somebody else, and a panel that
     * silently omitted them would read as a broken browse rather than as other people's folders.
     */
    public List<Nearby> browseNearby(java.time.Duration window, char[] passphrase) throws IOException {
        if (peerRuntime == null) throw new EngineException("P2P is not configured");
        if (window.toSeconds() < 1 || window.toSeconds() > 60) {
            throw new IllegalArgumentException("a browse lasts between 1 and 60 seconds");
        }
        List<io.fginc.syncr.engine.peer.Discovery.Found> found;
        if (discovery != null) {
            found = discovery.browse(window);
        } else {
            // Browsing does not require answering: a device may look without announcing itself.
            try (var client = new io.fginc.syncr.engine.peer.Discovery(
                    discoverySettings(peerRuntime.configuration().discovery()),
                    peerRuntime.deviceId(),
                    peerRuntime.configuration().listener().port())) {
                found = client.browse(window);
            }
        }
        List<Nearby> out = new ArrayList<>();
        int budget = io.fginc.syncr.engine.peer.Discovery.MAX_UNSEAL_ATTEMPTS;
        for (var device : found) {
            List<NearbyOffer> offers = new ArrayList<>();
            for (var offer : device.offers()) {
                Optional<String> invite = Optional.empty();
                if (passphrase != null && budget > 0) {
                    budget--;
                    invite = io.fginc.syncr.engine.peer.Discovery.open(device, offer, passphrase);
                }
                offers.add(new NearbyOffer(offer.label(), invite));
            }
            out.add(new Nearby(
                    device.deviceId(),
                    device.label(),
                    dialable(device.endpoint().getAddress(), device.endpoint().getPort()),
                    device.pairing().map(p -> dialable(p.getAddress(), p.getPort())),
                    device.route(),
                    List.copyOf(offers)));
        }
        return List.copyOf(out);
    }

    /**
     * Arms an offer with a passphrase given directly. {@code peer-offer} with an empty passphrase
     * file already covers the ordinary case — a root registered with one — so this is only for the
     * folder whose passphrase the daemon does not hold, and it reuses that verb's every check by
     * going through it once the secret is in hand.
     */
    public synchronized List<String> offerNearby(
            Path root, String label, java.time.Duration window, char[] passphrase) {
        if (peerRuntime == null) return List.of("ERROR P2P is not configured");
        if (discovery == null) {
            return List.of("ERROR discovery is not answering; turn it on with 'syncr peer discover on'");
        }
        Path folder = Roots.canonical(root);
        RootSession session = sessions.get(folder);
        if (session == null || session.peerRepository().isEmpty()) {
            return List.of("ERROR " + folder + " is not a hosted P2P folder");
        }
        long seconds = window.toSeconds();
        if (seconds < 1 || seconds > 3600) return List.of("ERROR an offer lasts between 1 second and 1 hour");
        String offered = label == null || label.isBlank() ? folder.getFileName().toString() : label.trim();
        if (offered.getBytes(StandardCharsets.UTF_8).length > 64) return List.of("ERROR a label is at most 64 bytes");
        int port = peerRuntime.configuration().listener().port();
        if (port == 0) return List.of("ERROR the peer listener is not enabled; set one with 'syncr peer listen'");
        try {
            var pairing = peerRuntime.openPairing(window);
            discovery.offer(folder.toString(), offered, window, passphrase, local -> inviteFrom(session, local, port));
            return List.of("OK", "offering " + offered + " for " + seconds + "s; pairing on port " + pairing.getPort());
        } catch (IllegalArgumentException | IOException e) {
            return List.of("ERROR " + e.getMessage());
        }
    }

    /**
     * Enrolls a folder against a discovered invite and introduces this device, then keeps the
     * passphrase where the daemon will find it again.
     *
     * <p>The secret is written only once the introduction has landed. An adoption that never
     * reached a window has left an enrollment descriptor, which the terminal can finish or delete;
     * leaving a repository passphrase beside it for a folder that may never become a root is a
     * worse thing to leave behind than a descriptor nobody can read anything with.
     *
     * <p>It goes to the same owner-only secrets file the web UI's "Add a folder" writes, because the join
     * that follows registers this root and the daemon reopens it at every start (ADR-065).
     */
    public PeerAdoption.Introduced adoptNearby(Path folder, String invite, String pairing, char[] passphrase)
            throws IOException {
        Path root = adoptionRoot(folder);
        if (sessions.containsKey(root)) throw new EngineException(root + " is already hosted");
        SecretPlacement.requireOutside(configDir, root, List.of());
        StorePlacement.requireApart(configDir, root);
        PeerAdoption.Introduced introduced = PeerAdoption.introduce(configDir, root, invite, pairing, localIdentity());
        if (introduced.outcome() == PeerAdoption.Outcome.WAITING) {
            FolderSetup.updatePassphrase(configDir, introduced.folder(), passphrase.clone());
        }
        return introduced;
    }

    /**
     * Finishes an adoption once the other device has approved it, with the passphrase this
     * installation already stored for the folder. The join itself is untouched: this composes the
     * arguments {@code peer-join} takes and calls it, so the terminal and the page finish an
     * adoption through one implementation.
     */
    public List<String> joinAdopted(Path folder, String invite) {
        Path root = adoptionRoot(folder);
        PeerInvite shared;
        try {
            shared = PeerInvite.decode(invite);
        } catch (IllegalArgumentException damaged) {
            return List.of("ERROR " + damaged.getMessage());
        }
        Optional<Path> passphraseFile = FolderSetup.locate(configDir, root).passphraseFile();
        if (passphraseFile.isEmpty()) {
            return List.of("ERROR no passphrase is stored for " + root + "; adopt it again from the nearby panel");
        }
        return peerJoin(shared.address() + "\t" + shared.deviceId() + "\t" + shared.actor() + "\t"
                + passphraseFile.orElseThrow() + "\t" + root);
    }

    /**
     * The folder an adoption is about, resolved through any symbolic link on the way to it.
     *
     * <p>An enrollment records its root as a real path, and the secret stored beside it is keyed
     * off that. A browser sends whatever the person typed, and on macOS {@code /tmp/x} and
     * {@code /private/tmp/x} are the same folder under two names: keyed off the typed one, a join
     * would look for a passphrase that had been written under the other and report that none was
     * ever stored.
     */
    private static Path adoptionRoot(Path folder) {
        return Roots.canonical(folder);
    }

    public List<RootSession> sessions() {
        return List.copyOf(sessions.values());
    }

    public List<Unopened> unopened() {
        return List.copyOf(unopened);
    }

    public Optional<PeerRuntime> peerRuntime() {
        return Optional.ofNullable(peerRuntime);
    }

    public boolean running() {
        return running;
    }

    /** Blocks the caller until {@code stop} arrives on the control channel or the thread is interrupted. */
    public void awaitStop() throws InterruptedException {
        while (running) {
            Thread.sleep(200);
        }
    }

    @Override
    public void close() {
        running = false;
        controls.close();
        reopen.shutdownNow();
        closeSessions();
        awaitOpens();
    }

    /**
     * Gives an open in progress the time to notice that the daemon is closing and let its folder
     * go, so that the next daemon finds it free. A start-up waiting for a passphrase holds nothing.
     */
    private void awaitOpens() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try {
            for (ReentrantLock gate : gates.values()) {
                if (gate.isHeldByCurrentThread()) continue;
                if (gate.tryLock(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) gate.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private synchronized void closeSessions() {
        closed = true;
        sessions.values().forEach(RootSession::stopAdmission);
        try {
            server.close();
        } catch (IOException ignored) {
            // the socket file is removed below
        }
        if (discovery != null) {
            discovery.close();
            discovery = null;
        }
        stopPeerRuntime();
        for (RootSession s : sessions.values()) {
            try {
                s.close();
            } catch (RuntimeException e) {
                listener.note(s.workspace(), "close: " + e.getMessage());
            }
        }
        sessions.clear();
        List.copyOf(leaving.keySet()).forEach(this::finishLeaving);
        // Before the socket goes: from then on another daemon may start and write the same log.
        if (!stopLogged) log.add(EventLog.Type.STOPPED, null, "", "");
        stopLogged = true;
        removeWhatIsStillOurs();
    }

    /**
     * Closing a daemon takes as long as closing its roots, which is long enough for the next
     * one to have started: by the time this runs, the socket at that path may be the new
     * daemon's. Deleting it then leaves that daemon running and unreachable — no CLI command
     * finds it, because every one of them looks for the file. So each file goes only
     * if it is still the one this daemon put there.
     */
    private void removeWhatIsStillOurs() {
        try {
            // The recorded key identifies the file itself; where the filesystem has none
            // (Windows), the pid file is the next best witness of who bound this path.
            boolean sameFile = socketKey != null ? socketKey.equals(identityOf(socketPath)) : pidNamesThisProcess();
            if (sameFile) {
                Files.deleteIfExists(socketPath);
            }
            if (pidNamesThisProcess()) {
                Files.deleteIfExists(configDir.resolve(PID));
            }
        } catch (IOException ignored) {
            // stale files are handled at the next start
        }
    }

    private boolean pidNamesThisProcess() throws IOException {
        Path pid = configDir.resolve(PID);
        return Files.isRegularFile(pid)
                && Files.readString(pid)
                        .trim()
                        .equals(Long.toString(ProcessHandle.current().pid()));
    }

    /**
     * What this filesystem calls the file itself rather than its name — the inode on POSIX.
     * A file unlinked and recreated at the same path is a different one, which is exactly the
     * case that matters here. Null where the filesystem offers no such key.
     */
    private static Object identityOf(Path path) {
        try {
            return Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class)
                    .fileKey();
        } catch (IOException e) {
            return null;
        }
    }

    /** A client for the control channel, if a daemon answers on this configuration directory. */
    public static Optional<Client> connect(Path configDir) {
        Path socket = configDir.resolve(SOCKET);
        if (!Files.exists(socket)) {
            return Optional.empty();
        }
        Client client = new Client(socket);
        try {
            List<String> pong = client.send("ping");
            if (!pong.isEmpty() && pong.getFirst().startsWith("OK")) {
                return Optional.of(client);
            }
        } catch (IOException e) {
            // a stale socket from a dead daemon
        }
        return Optional.empty();
    }

    /** One request, one reply. */
    public static final class Client {
        private final Path socket;

        Client(Path socket) {
            this.socket = socket;
        }

        /** A daemon that accepts and then never answers must not hang the caller forever. */
        private static final int REPLY_TIMEOUT_MILLIS = 30_000;

        /** Closing the channel is the only way to unblock a read on a unix-domain socket. */
        @SuppressWarnings("try")
        static Thread closeAfter(java.nio.channels.Channel channel, int millis) {
            return Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(millis);
                    channel.close();
                } catch (InterruptedException | IOException expected) {
                    Thread.currentThread().interrupt();
                }
            });
        }

        public List<String> send(String request) throws IOException {
            try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                channel.connect(UnixDomainSocketAddress.of(socket));
                // A unix-domain channel has no read timeout to set, so a watchdog closes it
                // instead, which makes the blocked read fail rather than wait for a daemon that
                // accepted the connection and then stopped answering.
                Thread watchdog = closeAfter(channel, REPLY_TIMEOUT_MILLIS);
                PrintWriter out = new PrintWriter(Channels.newOutputStream(channel), false, StandardCharsets.UTF_8);
                out.print(request);
                out.print('\n');
                out.flush();
                BufferedReader in = new BufferedReader(
                        new InputStreamReader(Channels.newInputStream(channel), StandardCharsets.UTF_8));
                List<String> lines = new ArrayList<>();
                String line;
                while ((line = in.readLine()) != null && !line.isEmpty()) {
                    lines.add(line);
                }
                watchdog.interrupt();
                if (line == null) throw new IOException("incomplete daemon reply; check status before retrying");
                return lines;
            }
        }

        /** Sends and returns the reply; an {@code ERROR} first line becomes an exception. */
        public List<String> call(String request) throws IOException {
            List<String> reply = send(request);
            if (reply.isEmpty() || reply.getFirst().startsWith("ERROR")) {
                throw new EngineException(
                        reply.isEmpty() ? "no reply" : reply.getFirst().substring("ERROR ".length()));
            }
            return reply;
        }

        public <T> T map(String request, Function<List<String>, T> f) throws IOException {
            return f.apply(call(request));
        }
    }
}
