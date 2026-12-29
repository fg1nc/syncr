package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.peer.PeerIdentity;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Starts a daemon on a P2P folder and a second folder while the heap has too little room to check
 * a passphrase, then releases the memory. Give it a G1 heap of {@value #HEAP_MIB} MiB.
 */
public final class PeerLowMemoryProcessNode {
    static final int HEAP_MIB = 256;

    /** Leaves enough for everything but the 64 MiB of one passphrase check. */
    private static final int BALLAST_MIB = 185;

    private static final String PASSPHRASE = "low memory test local protected input";
    private static final String OTHER = "11".repeat(32);

    private static List<byte[]> ballast = new ArrayList<>();

    private PeerLowMemoryProcessNode() {}

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]).toRealPath();
        Path config = dir.resolve("config");
        Path passphrase = Files.writeString(dir.resolve("passphrase"), PASSPHRASE);
        Path peerRoot = Files.createDirectories(dir.resolve("peer"));
        Path second = Files.createDirectories(dir.resolve("second"));
        WireSize size = new WireSize(WireSize.MIN);
        String repoId;
        try (Workspace ws = Workspace.initPeer(peerRoot, PASSPHRASE.toCharArray(), size)) {
            repoId = ws.config().repoId().hex();
        }
        Workspace.initPeer(second, PASSPHRASE.toCharArray(), size).close();
        PeerIdentity.create(PeerConfiguration.identityFile(config));
        // Inbound only: with the folder hosted the runtime waits for the device to call.
        new PeerConfiguration(
                        new PeerConfiguration.Listener("127.0.0.1", 0),
                        List.of(new PeerConfiguration.Entry(
                                peerRoot, OTHER, repoId, "22".repeat(16), "127.0.0.1", 1, true)))
                .save(config);
        Roots roots = Roots.load(config);
        roots.put(new Roots.Entry(peerRoot, Optional.of(passphrase), Optional.empty()));
        roots.put(new Roots.Entry(second, Optional.of(passphrase), Optional.empty()));
        roots.save();

        for (int i = 0; i < BALLAST_MIB * 64; i++) ballast.add(new byte[16 * 1024]);
        try (Daemon daemon = Daemon.start(config, roots, Daemon.PassphraseSource.NONE, RootSession.Listener.NONE)) {
            require(daemon.awaitRootsOpen(Duration.ofSeconds(60)), "the start did not finish");
            require(daemon.sessions().isEmpty(), "a folder opened without the memory to: the test proves nothing");
            List<Daemon.Unopened> unopened = daemon.unopened();
            require(unopened.size() == 2, "not every folder is reported: " + unopened);
            require(
                    unopened.stream()
                            .allMatch(u -> u.reason().contains("not enough memory")
                                    && u.reason().contains("Retrying")),
                    unopened.toString());
            require(peerStatus(daemon).contains("[root-not-hosted]"), peerStatus(daemon));

            ballast = null;
            await(() -> daemon.sessions().size() == 2 && daemon.unopened().isEmpty(), daemon);
            await(() -> !peerStatus(daemon).contains("[root-not-hosted]"), daemon);
        }
        System.out.println("RECOVERED");
        System.exit(0);
    }

    private static String peerStatus(Daemon daemon) {
        return String.join("\n", daemon.handle("peer-status"));
    }

    private static void await(BooleanSupplier met, Daemon daemon) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!met.getAsBoolean()) {
            require(
                    System.nanoTime() < deadline,
                    "unopened: " + daemon.unopened() + "\nevents: " + daemon.events() + "\n" + peerStatus(daemon));
            Thread.sleep(100);
        }
    }

    private static void require(boolean condition, String otherwise) {
        if (condition) return;
        System.out.println("FAILED " + otherwise);
        System.exit(1);
    }
}
