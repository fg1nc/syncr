package io.fginc.syncr.testkit;

import io.fginc.syncr.storage.spi.Capabilities;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

/**
 * A provider as weak as STORAGE-PLUGINS.md allows, with every weakness turned
 * into a seeded fault: partitions, lost and ambiguous puts, truncated uploads
 * that complete later or when the same bytes are put again, delayed
 * visibility, stale, duplicated and reordered listings. {@link #heal()} turns
 * the faults off so a scenario can end in quiescence, and a healed instance
 * passes the conformance suite like any real provider.
 *
 * <p>One instance per client; all instances share one {@link SharedStore}.
 */
public final class FaultyProvider implements StorageProvider {

    private final SharedStore store;
    private final VirtualClock clock;
    private final Random rng;
    private final FaultConfig cfg;
    private final FaultStats stats;
    private volatile boolean healed;
    private volatile long partitionedUntil = -1;

    FaultyProvider(SharedStore store, VirtualClock clock, Random rng, FaultConfig cfg, FaultStats stats) {
        this.store = store;
        this.clock = clock;
        this.rng = rng;
        this.cfg = cfg;
        this.stats = stats;
    }

    /** A fresh, already healed provider over its own store: the conformance-suite shape. */
    public static FaultyProvider healthy() {
        FaultyProvider p = new FaultyProvider(
                new SharedStore(), new VirtualClock(), new Random(0), FaultConfig.none(), new FaultStats());
        p.heal();
        return p;
    }

    /** Re-enables the configured faults after {@link #heal()}. */
    public void arm() {
        healed = false;
    }

    public void heal() {
        synchronized (store) {
            healed = true;
            partitionedUntil = -1;
            // Everything still in flight completes and becomes visible now.
            for (SharedStore.Stored s : store.objects.values()) {
                s.visibleAt = Math.min(s.visibleAt, clock.now());
                s.completeAt = Math.min(s.completeAt, clock.now());
            }
        }
    }

    private boolean chance(double p) {
        return !healed && p > 0 && rng.nextDouble() < p;
    }

    private void checkPartition() {
        synchronized (store) {
            long now = clock.now();
            if (now < partitionedUntil) {
                throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "partitioned until " + partitionedUntil);
            }
            if (chance(cfg.partition())) {
                partitionedUntil = now + 1 + rng.nextInt(Math.max(1, cfg.partitionLength()));
                stats.record(FaultStats.Kind.PARTITION);
                throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "partition starts");
            }
        }
    }

    @Override
    public Capabilities capabilities() {
        return longPoll
                ? new Capabilities(true, true, false, false, false, false, false, false)
                : Capabilities.minimum();
    }

    private volatile boolean longPoll;

    /** Makes this session behave like a backend that can wait for changes (Dropbox), for the remote loop's tests. */
    public void enableLongPoll() {
        longPoll = true;
    }

    private long generationBeneath(String namespace) {
        synchronized (store) {
            long sum = 0;
            for (Map.Entry<String, Long> e : store.generations.entrySet()) {
                if (e.getKey().equals(namespace) || e.getKey().startsWith(namespace + "/")) {
                    sum += e.getValue();
                }
            }
            return sum;
        }
    }

    @Override
    public Optional<String> changeCursor(String namespace) {
        checkPartition();
        return longPoll ? Optional.of(namespace + "@" + generationBeneath(namespace)) : Optional.empty();
    }

    @Override
    public boolean awaitChange(String cursor, java.time.Duration timeout) {
        if (!longPoll) {
            throw new StorageException(FailureKind.UNSUPPORTED, "long polling is not enabled on this session");
        }
        int at = cursor.lastIndexOf('@');
        String namespace = cursor.substring(0, at);
        long since = Long.parseLong(cursor.substring(at + 1));
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            checkPartition();
            if (generationBeneath(namespace) != since) {
                return true;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return generationBeneath(namespace) != since;
    }

    @Override
    public ListPage list(String namespace, Optional<String> pageToken) {
        synchronized (store) {
            checkPartition();
            long now = clock.now();
            List<String> visible = new ArrayList<>();
            java.util.Set<String> children = new java.util.TreeSet<>();
            String prefix = namespace + "/";
            store.objects.forEach((key, stored) -> {
                if (stored.visibleAt > now) {
                    return;
                }
                if (key.namespace().equals(namespace)) {
                    visible.add(key.name());
                } else if (key.namespace().startsWith(prefix)) {
                    String rest = key.namespace().substring(prefix.length());
                    int slash = rest.indexOf('/');
                    children.add(slash < 0 ? rest : rest.substring(0, slash));
                }
            });
            Collections.sort(visible);
            int start = pageToken.map(Integer::parseInt).orElse(0);
            int end = Math.min(visible.size(), start + cfg.pageSize());
            List<String> page = new ArrayList<>(visible.subList(start, end));
            if (!page.isEmpty() && chance(cfg.staleListing())) {
                page.remove(rng.nextInt(page.size()));
                stats.record(FaultStats.Kind.STALE_LISTING);
            }
            if (!page.isEmpty() && chance(cfg.duplicateEntry())) {
                page.add(page.get(rng.nextInt(page.size())));
                stats.record(FaultStats.Kind.DUPLICATE_ENTRY);
            }
            if (page.size() > 1 && chance(cfg.reorder())) {
                Collections.shuffle(page, rng);
                stats.record(FaultStats.Kind.REORDERED_PAGE);
            }
            Optional<String> next = end < visible.size() ? Optional.of(Integer.toString(end)) : Optional.empty();
            return new ListPage(page, start == 0 ? new ArrayList<>(children) : List.of(), next);
        }
    }

    @Override
    public Optional<String> changeToken(String namespace) {
        synchronized (store) {
            checkPartition();
            Long generation = store.generations.get(namespace);
            return Optional.of(generation == null ? "absent" : Long.toString(generation));
        }
    }

    @Override
    public long get(ObjectKey key, OutputStream destination, long maxLength) {
        store.interceptor.before(MemoryStores.Request.GET, key);
        byte[] view;
        synchronized (store) {
            checkPartition();
            SharedStore.Stored stored = store.objects.get(key);
            if (stored == null || stored.visibleAt > clock.now()) {
                throw new StorageException(FailureKind.NOT_FOUND, key.toString());
            }
            view = stored.view(clock.now());
            if (view.length > maxLength) {
                throw new StorageException(
                        FailureKind.INTEGRITY_FAILURE,
                        key + " is " + view.length + " bytes, caller accepts " + maxLength);
            }
        }
        try {
            destination.write(view);
        } catch (IOException e) {
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot write " + key, null, e);
        }
        return view.length;
    }

    @Override
    public PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
        store.interceptor.before(MemoryStores.Request.PUT, key);
        checkPartition();
        byte[] bytes = readAll(source, length, key);
        long now = clock.now();
        synchronized (store) {
            SharedStore.Stored existing = store.objects.get(key);
            if (existing != null) {
                if (!Arrays.equals(existing.bytes, bytes)) {
                    throw new StorageException(FailureKind.INTEGRITY_FAILURE, "different bytes under existing " + key);
                }
                // A retry with identical bytes completes a truncated upload.
                existing.completeAt = Math.min(existing.completeAt, now);
                return chance(cfg.unknownPut()) ? unknown() : PutOutcome.CONFIRMED;
            }
            if (chance(cfg.lostPut())) {
                stats.record(FaultStats.Kind.LOST_PUT);
                return PutOutcome.UNKNOWN;
            }
            long visibleAt = now;
            if (chance(cfg.visibilityDelay())) {
                visibleAt = now + 1 + rng.nextInt(Math.max(1, cfg.delayLength()));
                stats.record(FaultStats.Kind.VISIBILITY_DELAY);
            }
            long completeAt = visibleAt;
            int visibleLength = bytes.length;
            if (bytes.length > 1 && chance(cfg.truncatedPut())) {
                completeAt = visibleAt + 1 + rng.nextInt(Math.max(1, cfg.delayLength()));
                visibleLength = rng.nextInt(bytes.length);
                stats.record(FaultStats.Kind.TRUNCATED_PUT);
            }
            store.objects.put(key, new SharedStore.Stored(bytes, visibleAt, completeAt, visibleLength));
            store.touched(key.namespace());
            return chance(cfg.unknownPut()) ? unknown() : PutOutcome.CONFIRMED;
        }
    }

    private static byte[] readAll(ReplayableSource source, long length, ObjectKey key) {
        try (InputStream in = source.open()) {
            byte[] bytes = in.readAllBytes();
            if (bytes.length != length) {
                throw new StorageException(
                        FailureKind.INTEGRITY_FAILURE,
                        key + ": source has " + bytes.length + " bytes, declared " + length);
            }
            return bytes;
        } catch (IOException e) {
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot read source for " + key, null, e);
        }
    }

    private PutOutcome unknown() {
        stats.record(FaultStats.Kind.UNKNOWN_PUT);
        return PutOutcome.UNKNOWN;
    }

    @Override
    public void close() {}
}
