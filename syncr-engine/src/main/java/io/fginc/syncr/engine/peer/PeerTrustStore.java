package io.fginc.syncr.engine.peer;

import io.fginc.syncr.engine.PrivateFiles;
import java.io.IOException;
import java.io.StringReader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/** Explicit local approvals. No network path ever creates or broadens a grant. */
public final class PeerTrustStore implements AutoCloseable {
    public record Grant(
            String deviceId,
            String repoId,
            Path root,
            String localActor,
            String peerActor,
            boolean enabled,
            Set<String> approvedActors) {
        public Grant {
            PeerWire.hex(deviceId, 32);
            PeerWire.hex(repoId, 16);
            PeerWire.hex(localActor, 16);
            PeerWire.hex(peerActor, 16);
            root = root.toAbsolutePath().normalize();
            approvedActors = Set.copyOf(approvedActors);
            if (!approvedActors.contains(peerActor) || approvedActors.size() > 1024)
                throw new IllegalArgumentException("invalid actor approvals");
            approvedActors.forEach(a -> PeerWire.hex(a, 16));
        }
    }

    private final Path directory;
    private final FileChannel channel;
    private final FileLock lock;
    private Map<String, Grant> grants;
    private final List<Runnable> changes = new CopyOnWriteArrayList<>();
    private boolean failed;

    public PeerTrustStore(Path directory) throws IOException {
        this.directory =
                PrivateFiles.directory(directory.toAbsolutePath().normalize()).toRealPath();
        Path lockPath = directory.resolve("trust.lock");
        if (Files.isSymbolicLink(lockPath)) throw new IOException("invalid trust lock");
        channel = FileChannel.open(
                lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        PrivateFiles.restrict(lockPath, false);
        FileLock acquired = null;
        try {
            acquired = channel.tryLock();
            if (acquired == null) {
                // Named without blaming the daemon: the holder may equally be another
                // syncr command, and one writer is the rule rather than one process.
                throw new IOException(
                        "peer trust store is already open" + " by a running daemon or another syncr command");
            }
            lock = acquired;
            grants = read();
        } catch (IOException | RuntimeException e) {
            if (acquired != null) acquired.release();
            channel.close();
            throw e;
        }
    }

    /** Called only after protected local fingerprint/repository/actor approval. */
    public synchronized void approve(String deviceId, String repoId, Path root, String localActor, String peerActor)
            throws IOException {
        if (failed) throw new IOException("trust store needs recovery");
        Path normalized = root.toRealPath();
        if (directory.startsWith(normalized)) throw new IOException("device state must be outside the watched root");
        for (Grant grant : grants.values()) {
            if (grant.repoId().equals(repoId)
                    && (!grant.root().equals(normalized) || !grant.localActor().equals(localActor)))
                throw new IOException("repository already bound to another local root or actor");
        }
        Grant previous = grants.get(key(deviceId, repoId));
        Set<String> history = new LinkedHashSet<>();
        if (previous != null) history.addAll(previous.approvedActors());
        history.add(peerActor);
        Map<String, Grant> next = new LinkedHashMap<>(grants);
        next.put(key(deviceId, repoId), new Grant(deviceId, repoId, normalized, localActor, peerActor, true, history));
        save(next);
    }

    /** Explicit recovery approval of a fresh local actor; every affected peer grant must then be approved anew. */
    public synchronized void rebindLocalActor(String repoId, Path root, String actor) throws IOException {
        PeerWire.hex(repoId, 16);
        PeerWire.hex(actor, 16);
        Path normalized = root.toRealPath();
        Map<String, Grant> next = new LinkedHashMap<>(grants);
        boolean found = false;
        for (var entry : grants.entrySet()) {
            Grant grant = entry.getValue();
            if (!grant.repoId().equals(repoId)) continue;
            if (!grant.root().equals(normalized)) throw new IOException("repository is bound to another root");
            found = true;
            next.put(
                    entry.getKey(),
                    new Grant(
                            grant.deviceId(),
                            repoId,
                            normalized,
                            actor,
                            grant.peerActor(),
                            false,
                            grant.approvedActors()));
        }
        if (!found) throw new IOException("repository has no approved root");
        save(next);
    }

    public synchronized void disable(String deviceId, String repoId) throws IOException {
        Grant grant = grants.get(key(deviceId, repoId));
        if (grant == null) return;
        Map<String, Grant> next = new LinkedHashMap<>(grants);
        next.put(
                key(deviceId, repoId),
                new Grant(
                        deviceId,
                        repoId,
                        grant.root(),
                        grant.localActor(),
                        grant.peerActor(),
                        false,
                        grant.approvedActors()));
        save(next);
    }

    Path directory() throws IOException {
        return directory.toRealPath();
    }

    public synchronized boolean pinned(String deviceId) {
        return !failed
                && grants.values().stream()
                        .anyMatch(g -> g.enabled() && g.deviceId().equals(deviceId));
    }

    public synchronized Grant require(String deviceId, String repoId) throws PeerException {
        Grant grant = grants.get(key(deviceId, repoId));
        if (failed || grant == null || !grant.enabled()) throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
        return grant;
    }

    /** The saved binding, including a disabled binding, for explicit re-approval flows. */
    public synchronized java.util.Optional<Grant> grant(String deviceId, String repoId) {
        return java.util.Optional.ofNullable(grants.get(key(deviceId, repoId)));
    }

    public AutoCloseable onChange(Runnable action) {
        changes.add(action);
        return () -> changes.remove(action);
    }

    private void save(Map<String, Grant> next) throws IOException {
        if (next.size() > 1024) throw new PeerException(PeerException.Code.RESOURCE_LIMIT);
        Properties p = new Properties();
        p.setProperty("version", "1");
        p.setProperty("count", Integer.toString(next.size()));
        int i = 0;
        for (Grant g : next.values()) {
            String prefix = "grant." + i++ + ".";
            p.setProperty(prefix + "device", g.deviceId());
            p.setProperty(prefix + "repo", g.repoId());
            p.setProperty(prefix + "root", g.root().toString());
            p.setProperty(prefix + "localActor", g.localActor());
            p.setProperty(prefix + "peerActor", g.peerActor());
            p.setProperty(prefix + "enabled", Boolean.toString(g.enabled()));
            p.setProperty(
                    prefix + "history",
                    String.join(",", g.approvedActors().stream().sorted().toList()));
        }
        java.io.StringWriter out = new java.io.StringWriter();
        p.store(out, "Explicit local syncr peer approvals");
        if (out.toString().length() > 1_048_576) throw new PeerException(PeerException.Code.RESOURCE_LIMIT);
        try {
            PrivateFiles.write(directory.resolve("grants.properties"), out.toString());
            grants = next;
        } catch (IOException e) {
            failed = true;
            throw e;
        } finally {
            changes.forEach(Runnable::run);
        }
    }

    private Map<String, Grant> read() throws IOException {
        Path file = directory.resolve("grants.properties");
        Map<String, Grant> out = new LinkedHashMap<>();
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return out;
        if (Files.isSymbolicLink(file) || Files.size(file) > 1_048_576) throw new IOException("invalid trust state");
        PrivateFiles.restrict(file, false);
        Properties p = new Properties();
        p.load(new StringReader(Files.readString(file)));
        try {
            if (!p.getProperty("version", "").equals("1")) throw new IllegalArgumentException();
            int count = Integer.parseInt(p.getProperty("count"));
            if (count < 0 || count > 1024) throw new IllegalArgumentException();
            for (int i = 0; i < count; i++) {
                String prefix = "grant." + i + ".";
                String enabled = p.getProperty(prefix + "enabled");
                if (!Set.of("true", "false").contains(enabled)) throw new IllegalArgumentException();
                Grant g = new Grant(
                        p.getProperty(prefix + "device"),
                        p.getProperty(prefix + "repo"),
                        Path.of(p.getProperty(prefix + "root")),
                        p.getProperty(prefix + "localActor"),
                        p.getProperty(prefix + "peerActor"),
                        Boolean.parseBoolean(enabled),
                        new LinkedHashSet<>(
                                List.of(p.getProperty(prefix + "history").split(","))));
                if (out.put(key(g.deviceId(), g.repoId()), g) != null) throw new IllegalArgumentException();
                for (Grant other : out.values())
                    if (other.repoId().equals(g.repoId())
                            && (!other.root().equals(g.root())
                                    || !other.localActor().equals(g.localActor())))
                        throw new IllegalArgumentException();
            }
            return out;
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IOException("invalid trust state; preserve and recover");
        }
    }

    private static String key(String deviceId, String repoId) {
        return deviceId + ":" + repoId;
    }

    @Override
    public synchronized void close() throws IOException {
        failed = true;
        changes.forEach(Runnable::run);
        lock.release();
        channel.close();
    }
}
