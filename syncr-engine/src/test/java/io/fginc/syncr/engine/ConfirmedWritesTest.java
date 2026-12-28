package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.fginc.syncr.storage.spi.Capabilities;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ConfirmedWritesTest {
    private static final ObjectKey KEY = new ObjectKey("meta", "control");
    private static final byte[] BYTES = {1, 2, 3};

    @ParameterizedTest
    @EnumSource(
            value = PutOutcome.class,
            names = {"CONFIRMED", "UNKNOWN"})
    void onlyExactReadbackMakesControlPublicationSuccessful(PutOutcome outcome) {
        Stub provider = new Stub(outcome, BYTES);
        ConfirmedWrites.put(provider, KEY, BYTES, "control record");
        assertArrayEquals(BYTES, provider.uploaded);
        assertEquals(1, provider.reads);
    }

    @ParameterizedTest
    @EnumSource(
            value = PutOutcome.class,
            names = {"CONFIRMED", "UNKNOWN"})
    void conflictingRemoteBytesAreNeverAcknowledged(PutOutcome outcome) {
        Stub provider = new Stub(outcome, new byte[] {9, 9, 9});
        assertThrows(EngineException.class, () -> ConfirmedWrites.put(provider, KEY, BYTES, "control record"));
        assertArrayEquals(BYTES, provider.uploaded);
    }

    @Test
    void ambiguousMissingUploadIsNotReportedAsSuccessful() {
        Stub provider = new Stub(PutOutcome.UNKNOWN, null);
        assertThrows(EngineException.class, () -> ConfirmedWrites.put(provider, KEY, BYTES, "control record"));
        assertArrayEquals(BYTES, provider.uploaded);
    }

    private static final class Stub implements StorageProvider {
        final PutOutcome outcome;
        final byte[] stored;
        byte[] uploaded;
        int reads;

        Stub(PutOutcome outcome, byte[] stored) {
            this.outcome = outcome;
            this.stored = stored;
        }

        @Override
        public PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
            assertEquals(KEY, key);
            try (var input = source.open()) {
                uploaded = input.readAllBytes();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            return outcome;
        }

        @Override
        public long get(ObjectKey key, OutputStream destination, long maxLength) {
            assertEquals(KEY, key);
            reads++;
            if (stored == null) {
                throw new StorageException(FailureKind.NOT_FOUND, "not visible");
            }
            try {
                destination.write(stored);
                return stored.length;
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public Capabilities capabilities() {
            return Capabilities.minimum();
        }

        @Override
        public ListPage list(String namespace, Optional<String> token) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {}
    }
}
