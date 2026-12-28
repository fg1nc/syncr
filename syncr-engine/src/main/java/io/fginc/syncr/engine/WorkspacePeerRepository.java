package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.ObjectEnvelope;
import io.fginc.syncr.engine.peer.PeerException;
import io.fginc.syncr.engine.peer.PeerRepository;
import io.fginc.syncr.engine.peer.PeerWire;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.stream.Collectors;

/** Real workspace adapter; generation is supplied by the retained-store owner (SYN-046). */
public final class WorkspacePeerRepository implements PeerRepository {
    private final Workspace workspace;
    private final Identifier generation;

    public WorkspacePeerRepository(Workspace workspace, Identifier generation) {
        this.workspace = workspace;
        this.generation = generation;
    }

    @Override
    public Path root() {
        return workspace.root();
    }

    @Override
    public Open open() throws IOException {
        var anchor = PeerEpochAccess.anchor(root(), workspace.config().repoId());
        if (anchor.acceptedEpoch() != workspace.epoch())
            throw new PeerException(PeerException.Code.KEY_UPDATE_REQUIRED);
        return new Open(
                hex(workspace.config().repoId()),
                ObjectEnvelope.FORMAT_MAJOR,
                workspace.config().size().b(),
                workspace.epoch(),
                anchor.bootstrapHash(),
                hex(workspace.actor()),
                hex(generation),
                false);
    }

    @Override
    public byte[] authKey() throws IOException {
        var anchor = PeerEpochAccess.anchor(root(), workspace.config().repoId());
        ObjectKey key = Workspace.bootstrapKey(workspace.epoch());
        String observed = control(key.namespace(), key.name()).hash();
        if (!observed.equals(anchor.bootstrapHash())) {
            PeerEpochAccess.reviewConflict(root(), workspace.epoch(), anchor.bootstrapHash(), observed);
            throw new PeerException(PeerException.Code.ROOT_REVIEW_REQUIRED);
        }
        return PeerEpochAccess.authKey(workspace);
    }

    @Override
    public void observe(Open peer) throws IOException {
        PeerEpochAccess.observe(root(), workspace.config().repoId(), peer.epoch(), peer.bootstrapHash());
    }

    @Override
    public PeerException.Code refusal() {
        var refusal = PeerEpochAccess.refusal(root());
        if (refusal.isPresent()) return refusal.get();
        var anchor = PeerEpochAccess.anchor(root(), workspace.config().repoId());
        if (anchor.recreated()) return PeerException.Code.ROOT_REVIEW_REQUIRED;
        if (anchor.observedFloor() > workspace.epoch() || workspace.fenced().isPresent())
            return PeerException.Code.KEY_UPDATE_REQUIRED;
        return null;
    }

    @Override
    public Set<String> retiredActors() {
        return workspace.membership().stream()
                .flatMap(m -> m.retired().stream())
                .map(r -> hex(r.actor()))
                .collect(Collectors.toUnmodifiableSet());
    }

    @Override
    public Control control(String namespace, String name) throws IOException {
        if (!PeerWire.controlKey(namespace, name)) throw new PeerException(PeerException.Code.NOT_AUTHORIZED);
        ObjectKey key = new ObjectKey(namespace, name);
        int size = workspace.config().size().b();
        MessageDigest hash = Sha256.newDigest();
        try {
            long length = workspace
                    .history()
                    .get(
                            key,
                            new OutputStream() {
                                @Override
                                public void write(int b) {
                                    hash.update((byte) b);
                                }

                                @Override
                                public void write(byte[] bytes, int offset, int length) {
                                    hash.update(bytes, offset, length);
                                }
                            },
                            size);
            if (length != size) throw new PeerException(PeerException.Code.INVALID_OBJECT);
            return new Control(Sha256.hex(hash.digest()), size, out -> {
                try {
                    if (workspace.history().get(key, out, size) != size)
                        throw new PeerException(PeerException.Code.INVALID_OBJECT);
                } catch (StorageException e) {
                    throw failure(e);
                }
            });
        } catch (StorageException e) {
            throw failure(e);
        }
    }

    private static PeerException failure(StorageException e) {
        return new PeerException(
                e.kind() == FailureKind.NOT_FOUND ? PeerException.Code.NOT_FOUND : PeerException.Code.INVALID_OBJECT);
    }

    @Override
    public AutoCloseable onChange(Runnable callback) {
        return PeerEpochAccess.onChange(root(), callback);
    }

    private static String hex(Identifier id) {
        return HexFormat.of().formatHex(id.bytes());
    }
}
