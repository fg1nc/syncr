package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Hkdf;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.engine.peer.PeerException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** Peer observations share the actual root publication anchor, including durable review refusals. */
public final class PeerEpochAccess {
    private static final Map<Path, List<Runnable>> LISTENERS = new ConcurrentHashMap<>();
    private static final Map<Path, Boolean> FAILED = new ConcurrentHashMap<>();
    private static final String REVIEW = "peer-epoch-review";

    private PeerEpochAccess() {}

    public record Anchor(int acceptedEpoch, int observedFloor, String bootstrapHash, boolean recreated) {}

    public static Anchor anchor(Path root, Identifier repo) {
        EpochAnchor.State state = EpochAnchor.read(root, repo);
        return new Anchor(
                state.accepted(),
                state.floor(),
                state.bootstrapHash(),
                !state.recreated().isEmpty());
    }

    /** Only a pinned, actor-granted OPEN may reach this method. It never accepts a new key/hash. */
    public static void observe(Path root, Identifier repo, int epoch, String hash) throws IOException {
        if (epoch < 1 || epoch > 1024 || !hash.matches("[0-9a-f]{64}")) throw new IllegalArgumentException();
        Anchor prior = anchor(root, repo);
        if (epoch == prior.acceptedEpoch() && !hash.equals(prior.bootstrapHash())) {
            refuse(root, PeerException.Code.ROOT_REVIEW_REQUIRED, epoch, prior.bootstrapHash(), hash);
        }
        try {
            EpochAnchor.observe(root, repo, epoch);
        } catch (EngineException e) {
            FAILED.put(key(root), true);
            changed(root);
            throw new IOException("cannot preserve peer epoch observation; root stopped");
        }
    }

    /** A pinned peer contradicts a descriptor approved through trusted local input before unlock. */
    public static void reviewConflict(Path root, int epoch, String approvedHash, String observedHash)
            throws IOException {
        refuse(root, PeerException.Code.ROOT_REVIEW_REQUIRED, epoch, approvedHash, observedHash);
    }

    /** Call only after both competing control records have authenticated through existing format validation. */
    public static void verifiedFork(Path root, int epoch, String firstHash, String secondHash) throws IOException {
        refuse(root, PeerException.Code.EPOCH_FORK, epoch, firstHash, secondHash);
    }

    private static void refuse(Path root, PeerException.Code code, int epoch, String first, String second)
            throws IOException {
        if (epoch < 1
                || epoch > 1024
                || !first.matches("[0-9a-f]{64}")
                || !second.matches("[0-9a-f]{64}")
                || first.equals(second)) throw new IllegalArgumentException();
        Path file = Config.stateDirectory(root).resolve(REVIEW);
        // Preserve the first competing exact references. Upgrade a verified fork, never clear a refusal from peer
        // input.
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && code != PeerException.Code.EPOCH_FORK) return;
        try {
            PrivateFiles.write(file, code.name() + "\n" + epoch + "\n" + first + "\n" + second + "\n");
        } catch (IOException e) {
            FAILED.put(key(root), true);
            throw e;
        } finally {
            changed(root);
        }
    }

    public static Optional<PeerException.Code> refusal(Path root) {
        if (FAILED.containsKey(key(root))) return Optional.of(PeerException.Code.ROOT_REVIEW_REQUIRED);
        Path file = Config.stateDirectory(root).resolve(REVIEW);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        try {
            if (Files.isSymbolicLink(file) || Files.size(file) > 512) throw new IOException();
            String[] lines = Files.readString(file).split("\n");
            if (lines.length != 4 || !lines[2].matches("[0-9a-f]{64}") || !lines[3].matches("[0-9a-f]{64}"))
                throw new IOException();
            int epoch = Integer.parseInt(lines[1]);
            if (epoch < 1 || epoch > 1024) throw new IOException();
            PeerException.Code code = PeerException.Code.valueOf(lines[0]);
            if (code != PeerException.Code.ROOT_REVIEW_REQUIRED && code != PeerException.Code.EPOCH_FORK)
                throw new IOException();
            return Optional.of(code);
        } catch (IOException | IllegalArgumentException e) {
            return Optional.of(PeerException.Code.ROOT_REVIEW_REQUIRED);
        }
    }

    public static byte[] authKey(Workspace workspace) throws PeerException {
        Anchor state = anchor(workspace.root(), workspace.config().repoId());
        if (workspace.fenced().isPresent() || state.recreated() || state.observedFloor() > workspace.epoch())
            throw new PeerException(PeerException.Code.KEY_UPDATE_REQUIRED);
        byte[] root = workspace.epochRoot().reveal();
        try {
            return deriveAuthKey(root, workspace.config().repoId(), workspace.epoch());
        } finally {
            Arrays.fill(root, (byte) 0);
        }
    }

    public static byte[] deriveAuthKey(byte[] root, Identifier repo, int epoch) {
        if (root.length != 32 || epoch < 1 || epoch > 1024) throw new IllegalArgumentException();
        byte[] domain = "syncr/p2p/v1/session-auth".getBytes(StandardCharsets.US_ASCII);
        byte[] info = ByteBuffer.allocate(domain.length + 20)
                .put(domain)
                .put(repo.bytes())
                .putInt(epoch)
                .array();
        return Hkdf.derive(root, new byte[32], info, 32);
    }

    public static AutoCloseable onChange(Path root, Runnable callback) {
        List<Runnable> listeners = LISTENERS.computeIfAbsent(key(root), unused -> new CopyOnWriteArrayList<>());
        listeners.add(callback);
        return () -> listeners.remove(callback);
    }

    static void changed(Path root) {
        LISTENERS.getOrDefault(key(root), List.of()).forEach(Runnable::run);
    }

    private static Path key(Path root) {
        return root.toAbsolutePath().normalize();
    }
}
