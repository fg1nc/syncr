package io.fginc.syncr.testkit;

import io.fginc.syncr.storage.spi.ObjectKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/** The registry behind {@link MemoryStorageProviderFactory}: one store, clock and fault statistics per name. */
public final class MemoryStores {

    private record Named(
            SharedStore store, VirtualClock clock, FaultStats stats, List<FaultyProvider> sessions, boolean[] armed) {}

    private static final Map<String, Named> STORES = new ConcurrentHashMap<>();

    private MemoryStores() {}

    /** The object requests an {@link Interceptor} sees. */
    public enum Request {
        GET,
        PUT
    }

    /**
     * Runs on the requesting thread before an object is read or written, holding no lock of the
     * store: it can wait on a latch to stop a client inside a request, or throw what a provider would.
     */
    public interface Interceptor {
        Interceptor NONE = (request, key) -> {};

        void before(Request request, ObjectKey key);
    }

    static FaultyProvider open(String name, FaultConfig faults, long seed) {
        Named named = STORES.computeIfAbsent(
                name,
                n -> new Named(
                        new SharedStore(), new VirtualClock(), new FaultStats(), new ArrayList<>(), new boolean[1]));
        synchronized (named) {
            FaultyProvider provider = new FaultyProvider(
                    named.store(),
                    named.clock(),
                    new Random(seed ^ named.sessions().size()),
                    faults,
                    named.stats());
            named.sessions().add(provider);
            if (!named.armed()[0]) {
                provider.heal(); // faults start only once the test arms the store, so setup never fails
            }
            return provider;
        }
    }

    /** Stores whose name is {@code name} or lies beneath it; the engine scopes a repository as {@code <name>/<repoId>}. */
    private static List<Named> matching(String name) {
        List<Named> out = new ArrayList<>();
        STORES.forEach((key, named) -> {
            if (key.equals(name) || key.startsWith(name + "/")) {
                out.add(named);
            }
        });
        return out;
    }

    /** Advances the store's clock, which makes delayed and truncated objects progress. */
    public static void tick(String name, long ticks) {
        matching(name).forEach(n -> n.clock().advance(ticks));
    }

    /** Turns the configured faults on for every current and future session of the store. */
    public static void arm(String name) {
        matching(name).forEach(n -> {
            synchronized (n) {
                n.armed()[0] = true;
                n.sessions().forEach(FaultyProvider::arm);
            }
        });
    }

    /** Installs {@code interceptor} on every session of the existing stores {@code name} matches. */
    public static void intercept(String name, Interceptor interceptor) {
        matching(name).forEach(n -> n.store().interceptor = interceptor);
    }

    /** Removes an object behind the back of every client, which is no operation of the provider itself. */
    public static void drop(String name, ObjectKey key) {
        matching(name).forEach(n -> {
            synchronized (n.store()) {
                if (n.store().objects.remove(key) != null) n.store().touched(key.namespace());
            }
        });
    }

    /** Ends every fault on every session of the store. */
    public static void heal(String name) {
        matching(name).forEach(n -> {
            synchronized (n) {
                n.armed()[0] = false;
                n.sessions().forEach(FaultyProvider::heal);
            }
        });
    }

    public static FaultStats stats(String name) {
        FaultStats total = new FaultStats();
        matching(name).forEach(n -> n.stats().addTo(total));
        return total;
    }

    public static void forget(String name) {
        STORES.keySet().removeIf(key -> key.equals(name) || key.startsWith(name + "/"));
    }

    /** Releases every store. A store otherwise keeps its objects for as long as the JVM runs. */
    public static void forgetAll() {
        STORES.clear();
    }
}
