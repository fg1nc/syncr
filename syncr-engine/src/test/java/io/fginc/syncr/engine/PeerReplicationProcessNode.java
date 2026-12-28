package io.fginc.syncr.engine;

import io.fginc.syncr.engine.peer.PeerEndpoint;
import io.fginc.syncr.engine.peer.PeerIdentity;
import io.fginc.syncr.engine.peer.PeerTrustStore;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** A crash fixture: credentials remain in protected files and Runtime.halt intentionally skips close. */
public final class PeerReplicationProcessNode {
    private PeerReplicationProcessNode() {}

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]), device = Path.of(args[1]);
        try (var ws = Workspace.openPeer(
                        root, Files.readString(device.resolve("secret")).toCharArray());
                var trust = new PeerTrustStore(device)) {
            var identity = PeerIdentity.load(device.resolve("identity"));
            var repository = new WorkspacePeerRepository(
                    ws, ws.retainedStore().orElseThrow().generation());
            var replication = new PeerReplicator(ws);
            try (var endpoint = new PeerEndpoint(identity, trust, List.of(repository))) {
                endpoint.activeHandler(replication.handler());
                if (args[2].equals("listen")) {
                    var address = endpoint.listen(new InetSocketAddress("127.0.0.1", 0));
                    System.out.println("READY " + address.getPort());
                    System.out.flush();
                    System.in.read();
                } else {
                    try (var session = endpoint.connect(
                            new InetSocketAddress("127.0.0.1", Integer.parseInt(args[3])),
                            args[4],
                            repository.open().repoId())) {
                        for (int step = 0; step < 256; step++) {
                            var report = replication.replicate(session, args[2].equals("crash-object") ? 1 : 128);
                            if (args[2].equals("crash-object") && report.downloaded() > 0) {
                                System.out.println("OBJECT_DURABLE");
                                System.out.flush();
                                Runtime.getRuntime().halt(71);
                            }
                            if (report.inventoryComplete() && report.pending() == 0) {
                                if (args[2].equals("crash-retained")) {
                                    System.out.println("HISTORY_DURABLE");
                                    System.out.flush();
                                    Runtime.getRuntime().halt(72);
                                }
                                replication.apply();
                                System.out.println("COMPLETE " + ws.actor().hex() + " "
                                        + ws.retainedStore()
                                                .orElseThrow()
                                                .generation()
                                                .hex());
                                return;
                            }
                        }
                        throw new AssertionError("receiver did not finish bounded recovery work");
                    }
                }
            }
        }
    }
}
