package io.fginc.syncr.storage.spi;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Bytes a provider can read more than once: an upload that must be retried
 * after an ambiguous outcome reopens the same source and sends the same
 * bytes. The engine freezes ciphertext in its spool before the first attempt,
 * so a source is normally a file.
 */
@FunctionalInterface
public interface ReplayableSource {

    InputStream open() throws IOException;

    static ReplayableSource of(byte[] bytes) {
        byte[] copy = bytes.clone();
        return () -> new ByteArrayInputStream(copy);
    }

    static ReplayableSource of(Path file) {
        return () -> Files.newInputStream(file);
    }
}
