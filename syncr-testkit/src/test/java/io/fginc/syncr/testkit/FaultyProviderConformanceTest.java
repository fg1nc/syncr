package io.fginc.syncr.testkit;

import io.fginc.syncr.storage.spi.StorageProvider;

/** A healed fault provider is a provider like any other and must pass the shared suite. */
class FaultyProviderConformanceTest extends ProviderConformance {

    private SharedStore store;

    @Override
    protected StorageProvider open() {
        store = new SharedStore();
        return openPeer();
    }

    @Override
    protected StorageProvider openPeer() {
        FaultyProvider session = new FaultyProvider(
                store, new VirtualClock(), new java.util.Random(0), FaultConfig.none(), new FaultStats());
        session.heal();
        return session;
    }
}
