package io.fginc.syncr.engine.peer;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.Workspace;
import io.fginc.syncr.engine.WorkspacePeerRepository;
import io.fginc.syncr.storage.spi.Providers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

final class PeerTestSupport implements AutoCloseable {
    static final String PASSPHRASE = "peer test local protected input";
    final Path base, rootA, rootB, configA, configB;
    final Workspace a, b;
    final PeerIdentity identityA, identityB;
    final PeerTrustStore trustA, trustB;
    final WorkspacePeerRepository repoA, repoB;

    PeerTestSupport(Path base) throws Exception {
        this.base = base;
        rootA = Files.createDirectories(base.resolve("root-a"));
        rootB = Files.createDirectories(base.resolve("root-b"));
        configA = base.resolve("device-a");
        configB = base.resolve("device-b");
        a = Workspace.init(
                rootA,
                "filesystem",
                Map.of("root", base.resolve("backend").toString()),
                PASSPHRASE.toCharArray(),
                new WireSize(WireSize.MIN),
                Providers.discover());
        b = Workspace.connect(
                rootB,
                "filesystem",
                Map.of("root", base.resolve("backend").toString()),
                a.config().repoId(),
                PASSPHRASE.toCharArray(),
                Providers.discover());
        identityA = PeerIdentity.create(configA.resolve("identity"));
        identityB = PeerIdentity.create(configB.resolve("identity"));
        trustA = new PeerTrustStore(configA);
        trustB = new PeerTrustStore(configB);
        repoA = new WorkspacePeerRepository(a, Identifier.random(RandomSource.secure()));
        repoB = new WorkspacePeerRepository(b, Identifier.random(RandomSource.secure()));
        approve();
    }

    void approve() throws Exception {
        trustA.approve(
                identityB.deviceId(),
                repoA.open().repoId(),
                rootA,
                repoA.open().actorId(),
                repoB.open().actorId());
        trustB.approve(
                identityA.deviceId(),
                repoB.open().repoId(),
                rootB,
                repoB.open().actorId(),
                repoA.open().actorId());
    }

    PeerEndpoint endpointA() throws Exception {
        return new PeerEndpoint(identityA, trustA, List.of(repoA));
    }

    PeerEndpoint endpointB() throws Exception {
        return new PeerEndpoint(identityB, trustB, List.of(repoB));
    }

    static String hex(Identifier id) {
        return HexFormat.of().formatHex(id.bytes());
    }

    @Override
    public void close() throws java.io.IOException {
        trustA.close();
        trustB.close();
        a.close();
        b.close();
    }
}
