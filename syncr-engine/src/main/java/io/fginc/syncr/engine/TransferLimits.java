package io.fginc.syncr.engine;

import io.fginc.syncr.storage.spi.Capabilities;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** One fair payload budget per direction, shared by all roots, peers and provider retries. */
public final class TransferLimits {
    private TransferLimits() {}

    private static final class Global {
        static final Budget UP = from("SYNCR_UPLOAD_KIB_PER_SECOND");
        static final Budget DOWN = from("SYNCR_DOWNLOAD_KIB_PER_SECOND");
    }

    private static Budget from(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) return new Budget(0);
        try {
            int rate = Integer.parseInt(value);
            if (rate >= 0) return new Budget(rate);
        } catch (NumberFormatException ignored) {
            // Report the setting rather than its potentially sensitive contents.
        }
        return new Budget(-1);
    }

    public static Budget upload() {
        return Global.UP.checked("SYNCR_UPLOAD_KIB_PER_SECOND");
    }

    public static Budget download() {
        return Global.DOWN.checked("SYNCR_DOWNLOAD_KIB_PER_SECOND");
    }

    public static final class Budget {
        private final long bytesPerSecond;
        private final ReentrantLock turn = new ReentrantLock(true);

        Budget(int kib) {
            bytesPerSecond = kib * 1024L;
        }

        private Budget checked(String key) {
            if (bytesPerSecond < 0) throw new EngineException(key + " must be a nonnegative integer in KiB/s");
            return this;
        }

        /** Keep each turn short, including at the lowest rate. Idle time never earns credit. */
        public int chunk(int length) {
            return bytesPerSecond == 0 ? length : (int) Math.min(length, Math.min(65536, bytesPerSecond / 10));
        }

        public void pace(int count) throws InterruptedIOException {
            if (bytesPerSecond == 0 || count <= 0) return;
            try {
                turn.lockInterruptibly();
                try {
                    TimeUnit.NANOSECONDS.sleep((count * 1_000_000_000L + bytesPerSecond - 1) / bytesPerSecond);
                } finally {
                    turn.unlock();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("transfer interrupted");
            }
        }

        ReplayableSource source(ReplayableSource source) {
            if (bytesPerSecond == 0) return source;
            return () -> new InputStream() {
                final InputStream in = source.open();

                @Override
                public int read() throws IOException {
                    int result = in.read();
                    if (result != -1) pace(1);
                    return result;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    java.util.Objects.checkFromIndexSize(off, len, b.length);
                    int n = in.read(b, off, chunk(len));
                    pace(n);
                    return n;
                }

                @Override
                public void close() throws IOException {
                    in.close();
                }
            };
        }

        OutputStream destination(OutputStream out) {
            if (bytesPerSecond == 0) return out;
            return new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    pace(1);
                    out.write(b);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    java.util.Objects.checkFromIndexSize(off, len, b.length);
                    while (len > 0) {
                        int n = chunk(len);
                        pace(n);
                        out.write(b, off, n);
                        off += n;
                        len -= n;
                    }
                }

                @Override
                public void flush() throws IOException {
                    out.flush();
                }
            };
        }
    }

    static StorageProvider wrap(StorageProvider provider) {
        if ((upload().bytesPerSecond | download().bytesPerSecond) == 0) return provider;
        return new Limited(provider);
    }

    private record Limited(StorageProvider delegate) implements StorageProvider {
        @Override
        public Capabilities capabilities() {
            return delegate.capabilities();
        }

        @Override
        public int parallelTransfers() {
            return delegate.parallelTransfers();
        }

        @Override
        public ListPage list(String namespace, Optional<String> token) {
            return delegate.list(namespace, token);
        }

        @Override
        public long get(ObjectKey key, OutputStream destination, long maxLength) {
            return delegate.get(key, download().destination(destination), maxLength);
        }

        @Override
        public PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
            return delegate.put(key, upload().source(source), length);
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
}
