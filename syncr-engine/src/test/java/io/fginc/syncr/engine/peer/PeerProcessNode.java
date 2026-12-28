package io.fginc.syncr.engine.peer;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.engine.Workspace;
import io.fginc.syncr.engine.WorkspacePeerRepository;
import io.fginc.syncr.storage.spi.Providers;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;

/** Independent JVM fixture: passphrase/key bytes come only from protected local files. */
public final class PeerProcessNode {
    private PeerProcessNode() {}

    public static void main(String[] args) throws Exception {
        Path config = Path.of(args[1]);
        try (var ws = Workspace.open(
                        Path.of(args[0]),
                        Files.readString(config.resolve("secret")).toCharArray(),
                        Providers.discover());
                var trust = new PeerTrustStore(config)) {
            var identity = PeerIdentity.load(config.resolve("identity"));
            var generation = new Identifier(HexFormat.of().parseHex(Files.readString(config.resolve("generation"))));
            var repository = new WorkspacePeerRepository(ws, generation);
            try (var endpoint = new PeerEndpoint(identity, trust, List.of(repository))) {
                if (args[2].equals("listen")) {
                    endpoint.onAccepted(session -> System.out.println("AUTHENTICATED " + session.authenticated()));
                    var address = endpoint.listen(new InetSocketAddress("127.0.0.1", 0));
                    System.out.println("READY " + address.getPort());
                    System.out.flush();
                    System.in.read();
                } else {
                    var address = new InetSocketAddress("127.0.0.1", Integer.parseInt(args[3]));
                    try (var session =
                            endpoint.connect(address, args[4], repository.open().repoId())) {
                        if (!session.authenticated()) throw new AssertionError("current epoch was not authenticated");
                        for (int i = 0; i < 20; i++) session.ping();
                        var receipt = session.controlGet(
                                "meta",
                                "bootstrap",
                                repository.open().bootstrapHash(),
                                OutputStream.nullOutputStream());
                        if (receipt.bytes() != repository.open().B()) throw new AssertionError("incomplete control");
                        System.out.println("PASS " + identity.deviceId() + " "
                                + repository.open().actorId() + " "
                                + repository.open().storeGeneration());
                    }
                }
            }
        }
    }
}
