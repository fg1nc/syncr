package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PassphraseFilesTest {
    @Test
    void plainFilesAndReferencesDoNotCrossOver(@TempDir Path temp) throws Exception {
        Path plain = Files.writeString(temp.resolve("notes.pass"), " syncr-keychain-v1 alpha  \r\n");
        assertEquals(" syncr-keychain-v1 alpha  ", new String(PassphraseFiles.read(plain, ignored -> fail())));
        Path ref = Files.writeString(temp.resolve("notes.syncr-keychain"), "syncr-keychain-v1 alpha\n");
        assertEquals("from store", new String(PassphraseFiles.read(ref, account -> {
            assertEquals("alpha", account);
            return "from store".toCharArray();
        })));
        assertThrows(
                IOException.class,
                () -> PassphraseFiles.read(ref, ignored -> {
                    throw new IOException("locked");
                }));
        Files.writeString(ref, "syncr-keychain-v1 wrong account");
        assertThrows(IOException.class, () -> PassphraseFiles.read(ref, ignored -> fail()));
    }

    @Test
    void emptyAndMalformedValuesAreRefusedAndInputBytesCleared() {
        for (byte[] input : new byte[][] {{'\n'}, {(byte) 0xfe}}) {
            assertThrows(IOException.class, () -> PassphraseFiles.decode(input));
            assertEquals(0, input[0]);
        }
    }
}
