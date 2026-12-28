package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RetainedPlatformTest {
    @TempDir
    Path directory;

    @Test
    void filesystemWithoutDirectoryDurabilityIsRefusedBeforeWriting() throws Exception {
        try (var zip = FileSystems.newFileSystem(directory.resolve("unsupported.zip"), Map.of("create", "true"))) {
            Path retained = zip.getPath("/retained");
            IOException error = assertThrows(IOException.class, () -> RetainedFiles.directory(retained));
            assertTrue(error.getMessage().contains("POSIX"));
            assertFalse(Files.exists(retained));
        }
    }
}
