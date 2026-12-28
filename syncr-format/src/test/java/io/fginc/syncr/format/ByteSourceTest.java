package io.fginc.syncr.format;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ByteSourceTest {

    @TempDir
    Path directory;

    @Test
    void opensRegularFilesButRefusesALinkReplacedAfterCapture() throws IOException {
        Path captured = directory.resolve("captured");
        Path secret = directory.resolve("secret");
        byte[] expected = new byte[] {1, 2, 3};
        Files.write(captured, expected);
        Files.write(secret, new byte[] {9});
        ByteSource source = ByteSource.of(captured);
        try (var input = source.open()) {
            assertArrayEquals(expected, input.readAllBytes());
        }
        Files.delete(captured);
        try {
            Files.createSymbolicLink(captured, secret);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            assumeTrue(
                    false, "symbolic links are not available: " + e.getClass().getSimpleName());
        }
        assertThrows(IOException.class, source::open);
    }
}
