package io.fginc.syncr.benchmark;

import io.fginc.syncr.storage.spi.Capabilities;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.storage.spi.StorageProviderFactory;
import java.io.OutputStream;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Wraps a provider and counts what the engine asks of it. A cost model can only predict requests
 * and bytes from the code it reads; this reports what a publication or a poll actually issued, on
 * the same paths a real backend would see.
 *
 * <p>Counts are per repository, not per scenario: a benchmark takes a snapshot before and after
 * the work it is measuring.
 */
public final class CountingProvider implements StorageProvider {

    /**
     * Requests and bytes, as a provider sees them, with the namespaces they fell in: where the
     * traffic goes is the difference between a manifest read and a whole repository re-read.
     */
    public record Counts(
            long lists,
            long listedEntries,
            long gets,
            long bytesRead,
            long puts,
            long bytesWritten,
            Map<String, Long> getsByNamespace) {

        public Counts minus(Counts earlier) {
            Map<String, Long> difference = new java.util.TreeMap<>(getsByNamespace);
            earlier.getsByNamespace.forEach((namespace, count) -> difference.merge(namespace, -count, Long::sum));
            difference.values().removeIf(count -> count == 0);
            return new Counts(
                    lists - earlier.lists,
                    listedEntries - earlier.listedEntries,
                    gets - earlier.gets,
                    bytesRead - earlier.bytesRead,
                    puts - earlier.puts,
                    bytesWritten - earlier.bytesWritten,
                    difference);
        }
    }

    /** Shared by every provider instance the engine opens for one repository. */
    public static final class Meter {
        private final AtomicLong lists = new AtomicLong();
        private final AtomicLong listedEntries = new AtomicLong();
        private final AtomicLong gets = new AtomicLong();
        private final AtomicLong bytesRead = new AtomicLong();
        private final AtomicLong puts = new AtomicLong();
        private final AtomicLong bytesWritten = new AtomicLong();
        private final Map<String, Long> getsByNamespace = new java.util.concurrent.ConcurrentHashMap<>();

        public Counts snapshot() {
            return new Counts(
                    lists.get(),
                    listedEntries.get(),
                    gets.get(),
                    bytesRead.get(),
                    puts.get(),
                    bytesWritten.get(),
                    new java.util.TreeMap<>(getsByNamespace));
        }
    }

    /**
     * Keeps the delegate's id. The engine scopes a repository's configuration by provider id and
     * knows only the ids it ships, so a counting wrapper has to be the provider it wraps rather
     * than a new one.
     */
    public static final class Factory implements StorageProviderFactory {

        private final StorageProviderFactory delegate;
        private final Meter meter;

        public Factory(StorageProviderFactory delegate, Meter meter) {
            this.delegate = delegate;
            this.meter = meter;
        }

        @Override
        public String id() {
            return delegate.id();
        }

        @Override
        public int spiMajorVersion() {
            return Providers.SPI_MAJOR_VERSION;
        }

        @Override
        public StorageProvider open(Map<String, String> config, Credentials credentials) {
            return new CountingProvider(delegate.open(config, credentials), meter);
        }
    }

    private final StorageProvider delegate;
    private final Meter meter;

    private CountingProvider(StorageProvider delegate, Meter meter) {
        this.delegate = delegate;
        this.meter = meter;
    }

    @Override
    public Capabilities capabilities() {
        return delegate.capabilities();
    }

    @Override
    public int parallelTransfers() {
        return delegate.parallelTransfers();
    }

    @Override
    public ListPage list(String namespace, Optional<String> pageToken) {
        ListPage page = delegate.list(namespace, pageToken);
        meter.lists.incrementAndGet();
        meter.listedEntries.addAndGet(
                page.names().size() + page.childNamespaces().size());
        return page;
    }

    @Override
    public long get(ObjectKey key, OutputStream destination, long maxLength) {
        long read = delegate.get(key, destination, maxLength);
        meter.gets.incrementAndGet();
        meter.bytesRead.addAndGet(read);
        meter.getsByNamespace.merge(key.namespace(), 1L, Long::sum);
        // BENCHMARK_TRACE=1 prints a stack for every 97th read. A count says a scenario reads
        // more than it should; only the caller says which loop is doing it, and every surprise in
        // the first run of this harness was found this way.
        if (System.getenv("BENCHMARK_TRACE") != null && meter.gets.get() % 97 == 0) {
            new Throwable("get " + key.namespace() + "/" + key.name()).printStackTrace(System.out);
        }
        return read;
    }

    @Override
    public PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
        PutOutcome outcome = delegate.put(key, source, length);
        meter.puts.incrementAndGet();
        // What the wire carried, whether or not the object was already there: a retry and a first
        // write cost the same upload.
        meter.bytesWritten.addAndGet(length);
        return outcome;
    }

    @Override
    public void delete(ObjectKey key) {
        delegate.delete(key);
    }

    @Override
    public Optional<String> changeToken(String namespace) {
        return delegate.changeToken(namespace);
    }

    @Override
    public Optional<String> changeCursor(String namespace) {
        return delegate.changeCursor(namespace);
    }

    @Override
    public boolean awaitChange(String cursor, Duration timeout) {
        return delegate.awaitChange(cursor, timeout);
    }

    @Override
    public void close() {
        delegate.close();
    }
}
