package io.fginc.syncr.engine.peer;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectEnvelope;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.engine.Config;
import io.fginc.syncr.engine.PeerEpochAccess;
import io.fginc.syncr.engine.PrivateFiles;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Set;

/** Bounded trusted descriptor and fresh, durable pre-unlock actor/generation. No secret input or AUTH. */
public final class PeerEnrollment implements PeerRepository {
    private static final String FILE = "peer-enrollment.json";
    private final Path root;
    private final Open descriptor;

    private PeerEnrollment(Path root, Open descriptor) throws IOException {
        this.root = root.toRealPath();
        this.descriptor = descriptor;
    }

    /** Trusted local input only. Fingerprint grants are separate; addresses cannot call this API. */
    public static synchronized PeerEnrollment create(Path root, String repoId, int B, int epoch, String bootstrapHash)
            throws IOException {
        Path directory = PrivateFiles.directory(Config.stateDirectory(root));
        Path guard = directory.resolve("peer-enrollment.lock");
        if (Files.isSymbolicLink(guard)) throw new IOException("invalid enrollment lock");
        try (var channel = java.nio.channels.FileChannel.open(
                guard,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS)) {
            PrivateFiles.restrict(guard, false);
            var lock = channel.lock();
            try {
                return createNew(root, repoId, B, epoch, bootstrapHash);
            } finally {
                lock.release();
            }
        }
    }

    private static PeerEnrollment createNew(Path root, String repoId, int B, int epoch, String bootstrapHash)
            throws IOException {
        Path state = PrivateFiles.directory(Config.stateDirectory(root));
        Path file = state.resolve(FILE);
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) || Config.exists(root))
            throw new IOException("root already has local repository/enrollment state");
        Open descriptor = new Open(
                repoId, ObjectEnvelope.FORMAT_MAJOR, B, epoch, bootstrapHash, enrolledActor(state), randomId(), true);
        PrivateFiles.write(
                file, new String(PeerWire.encode(descriptor.json()), java.nio.charset.StandardCharsets.UTF_8));
        return new PeerEnrollment(root, descriptor);
    }

    public static PeerEnrollment load(Path root) throws IOException {
        return new PeerEnrollment(root, descriptor(root, true));
    }

    /** Read-only check for resuming an interrupted introduction to this exact repository. */
    public static boolean matches(Path root, io.fginc.syncr.engine.PeerInvite invite) throws IOException {
        Open open = descriptor(root, false);
        return open.repoId().equals(invite.repoId())
                && open.B() == invite.objectSize()
                && open.epoch() == invite.epoch()
                && open.bootstrapHash().equals(invite.bootstrapHash());
    }

    private static Open descriptor(Path root, boolean restrict) throws IOException {
        Path state = Config.stateDirectory(root);
        Path file = state.resolve(FILE);
        if (Files.isSymbolicLink(state)
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || Files.size(file) > 65_536) throw new IOException("invalid enrollment descriptor");
        if (restrict) PrivateFiles.restrict(file, false);
        Open descriptor = Open.from(PeerWire.decode(Files.readAllBytes(file)));
        if (!descriptor.locked()) throw new IOException("invalid enrollment key state");
        return descriptor;
    }

    @Override
    public Path root() {
        return root;
    }

    @Override
    public Open open() {
        return descriptor;
    }

    @Override
    public byte[] authKey() throws IOException {
        throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
    }

    @Override
    public void observe(Open peer) throws IOException {
        if (peer.epoch() == descriptor.epoch() && !peer.bootstrapHash().equals(descriptor.bootstrapHash())) {
            PeerEpochAccess.reviewConflict(root, descriptor.epoch(), descriptor.bootstrapHash(), peer.bootstrapHash());
            // Preserve both trusted-descriptor and pinned-peer alternatives; neither becomes an accepted key.
            PeerEpochAccess.observe(
                    root,
                    new Identifier(HexFormat.of().parseHex(descriptor.repoId())),
                    peer.epoch(),
                    peer.bootstrapHash());
            throw new PeerException(PeerException.Code.ROOT_REVIEW_REQUIRED);
        }
        PeerEpochAccess.observe(
                root, new Identifier(HexFormat.of().parseHex(descriptor.repoId())), peer.epoch(), peer.bootstrapHash());
    }

    @Override
    public PeerException.Code refusal() {
        return PeerEpochAccess.refusal(root).orElse(null);
    }

    @Override
    public Set<String> retiredActors() {
        return Set.of();
    }

    @Override
    public Control control(String namespace, String name) throws IOException {
        throw new PeerException(PeerException.Code.NOT_FOUND);
    }

    @Override
    public AutoCloseable onChange(Runnable callback) {
        return PeerEpochAccess.onChange(root, callback);
    }

    /**
     * Allocates the durable local actor the peer is asked to approve.
     *
     * <p>It comes from this root's own state store, not from a fresh identifier, so the actor in
     * the printed descriptor is exactly the actor the joined workspace publishes under. Approving
     * one actor and then unlocking under another would leave the grant unusable, and minting a
     * replacement at unlock is never a substitute for explicit approval.
     */
    private static String enrolledActor(Path state) throws IOException {
        try (io.fginc.syncr.state.h2.StateStore store = io.fginc.syncr.state.h2.StateStore.open(state)) {
            return Identifier.parse(store.actor().value()).hex();
        } catch (RuntimeException e) {
            throw new IOException("cannot allocate a durable local actor for enrollment", e);
        }
    }

    private static String randomId() {
        return HexFormat.of().formatHex(Identifier.random(RandomSource.secure()).bytes());
    }

    /** Fetches only the exact pinned bootstrap into protected staging; this is not a retained/authenticated object. */
    public Path stageBootstrap(PeerSession session) throws IOException {
        var key = io.fginc.syncr.engine.Workspace.bootstrapKey(descriptor.epoch());
        Path directory = PrivateFiles.directory(Config.stateDirectory(root).resolve("peer-enrollment-stage"));
        Path file = Files.createTempFile(directory, "bootstrap-", ".pending");
        PrivateFiles.restrict(file, false);
        boolean complete = false;
        try (var channel = java.nio.channels.FileChannel.open(
                file, java.nio.file.StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            OutputStream output = java.nio.channels.Channels.newOutputStream(channel);
            session.controlGet(key.namespace(), key.name(), descriptor.bootstrapHash(), output);
            channel.force(true);
            complete = true;
            return file;
        } finally {
            if (!complete) Files.deleteIfExists(file);
        }
    }
}
