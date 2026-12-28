package io.fginc.syncr.engine.peer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * A running {@link TestRelay} plus the operator credentials two devices need to meet on it. Both routes
 * are opened concurrently because a relay route only exists while both clients are online.
 */
public final class RelayDaemon implements AutoCloseable {
    public final RelayFixture fixture;
    private final TestRelay relay;

    public RelayDaemon(Path directory) throws Exception {
        fixture = new RelayFixture(directory);
        relay = new TestRelay(fixture);
    }

    public InetSocketAddress address() {
        return relay.address();
    }

    /** Connections the relay ever received: zero means no device tried it. */
    public int acceptedChannels() {
        return relay.acceptedChannels();
    }

    /**
     * Waits until the relay has noticed that earlier channels are gone. A device may hold only one
     * channel per pair and repository, so a route reopened in the same instant as its predecessor
     * closed is refused as a duplicate; a real client backs off and retries instead.
     */
    public void awaitQuiet() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (relay.activeChannels() > 0 && System.nanoTime() < deadline) Thread.sleep(20);
    }

    public Routes pair(PeerIdentity first, PeerIdentity second, String repoId, Consumer<RelayEvent> events)
            throws Exception {
        RelayConfiguration.Entry entry = fixture.entry(repoId, address(), "a.credential");
        RelayCredential credentialFirst = fixture.credential(repoId, first.deviceId(), second.deviceId());
        RelayCredential credentialSecond = fixture.credential(repoId, second.deviceId(), first.deviceId());
        CompletableFuture<RelayRoute> opening = CompletableFuture.supplyAsync(() -> {
            try {
                return new RelayTransport(first, events).open(entry, credentialFirst);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        RelayRoute secondRoute = new RelayTransport(second, events).open(entry, credentialSecond);
        return new Routes(opening.get(30, TimeUnit.SECONDS), secondRoute);
    }

    @Override
    public void close() {
        relay.close();
    }

    record Routes(RelayRoute first, RelayRoute second) {}
}
