package io.fginc.syncr.testkit;

import io.fginc.syncr.storage.spi.Capabilities;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.storage.spi.StorageProviderFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Deterministic faults at the SPI boundary around any real adapter. This
 * tests the engine's response to the same failure on every backend; it is
 * deliberately not evidence of a server's own fault or status behavior.
 */
public final class ProviderFaults {
    public enum Fault {
        NONE,
        PARTITION,
        THROTTLE,
        QUOTA,
        AUTH,
        FORBIDDEN,
        DELAYED_LISTING,
        CORRUPTION,
        UNKNOWN_WRITE
    }

    public enum Operation {
        LIST,
        GET,
        PUT
    }

    private Fault fault = Fault.NONE;
    private Operation operation;
    private int hits;
    private final Map<ObjectKey, byte[]> uploadHashes = new HashMap<>();
    private int identicalRetries;

    public void arm(Fault fault, Operation operation) {
        this.fault = fault;
        this.operation = operation;
        this.hits = 0;
    }

    public void heal() {
        fault = Fault.NONE;
    }

    public int hits() {
        return hits;
    }

    public int identicalRetries() {
        return identicalRetries;
    }

    /** Keeps the provider id/configuration and creates independently closeable real sessions. */
    public StorageProviderFactory wrap(StorageProviderFactory factory) {
        return new StorageProviderFactory() {
            @Override
            public String id() {
                return factory.id();
            }

            @Override
            public int spiMajorVersion() {
                return factory.spiMajorVersion();
            }

            @Override
            public StorageProvider open(Map<String, String> config, Credentials credentials) {
                return wrap(factory.open(config, credentials));
            }
        };
    }

    private Fault before(Operation op, String namespace) {
        if (fault == Fault.NONE || operation != op) {
            return Fault.NONE;
        }
        if (fault == Fault.CORRUPTION && !namespace.startsWith("objects/")) {
            return Fault.NONE;
        }
        if (fault == Fault.DELAYED_LISTING && !namespace.startsWith("commits")) {
            return Fault.NONE;
        }
        hits++;
        FailureKind kind = switch (fault) {
            case PARTITION -> FailureKind.RETRYABLE_TRANSPORT;
            case THROTTLE -> FailureKind.RATE_LIMITED;
            case QUOTA -> FailureKind.QUOTA_EXCEEDED;
            case AUTH -> FailureKind.AUTH_REQUIRED;
            case FORBIDDEN -> FailureKind.FORBIDDEN;
            default -> null;
        };
        if (kind != null) {
            throw new StorageException(
                    kind,
                    "injected provider " + op + " failure",
                    fault == Fault.THROTTLE ? Duration.ofSeconds(7) : null,
                    null);
        }
        return fault;
    }

    private void recordUpload(ObjectKey key, ReplayableSource source) {
        try (InputStream in = source.open()) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
            byte[] hash = digest.digest();
            byte[] previous = uploadHashes.putIfAbsent(key, hash);
            if (previous != null) {
                if (!Arrays.equals(previous, hash)) {
                    throw new AssertionError("retry changed bytes under the same object key");
                }
                identicalRetries++;
            }
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new AssertionError("cannot inspect replayable test source", e);
        }
    }

    private StorageProvider wrap(StorageProvider delegate) {
        return new StorageProvider() {
            @Override
            public Capabilities capabilities() {
                return delegate.capabilities();
            }

            @Override
            public ListPage list(String namespace, Optional<String> token) {
                if (before(Operation.LIST, namespace) == Fault.DELAYED_LISTING) {
                    return new ListPage(List.of(), Optional.empty());
                }
                return delegate.list(namespace, token);
            }

            @Override
            public long get(ObjectKey key, OutputStream destination, long maxLength) {
                Fault active = before(Operation.GET, key.namespace());
                if (active != Fault.CORRUPTION) {
                    return delegate.get(key, destination, maxLength);
                }
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                delegate.get(key, buffer, maxLength);
                byte[] bytes = buffer.toByteArray();
                if (bytes.length != 0) {
                    bytes[bytes.length - 1] ^= 1;
                }
                try {
                    destination.write(bytes);
                } catch (IOException e) {
                    throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "test destination failed", null, e);
                }
                return bytes.length;
            }

            @Override
            public PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
                recordUpload(key, source);
                Fault active = before(Operation.PUT, key.namespace());
                PutOutcome result = delegate.put(key, source, length);
                return active == Fault.UNKNOWN_WRITE ? PutOutcome.UNKNOWN : result;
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
        };
    }
}
