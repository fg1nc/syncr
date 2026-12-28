package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What the daemon starts with when the command line says nothing. */
class DaemonConfigTest {

    @Test
    void anAbsentFileIsTheBuiltInDefaults(@TempDir Path dir) throws IOException {
        DaemonConfig config = DaemonConfig.load(dir);
        assertFalse(config.exists());
        assertTrue(config.ui());
        assertEquals(0, config.uiPort());
        assertEquals(List.of(), config.uiOrigins());
        assertEquals(Optional.empty(), config.uiPasswordFile());
    }

    @Test
    void whatIsSavedIsWhatIsReadBack(@TempDir Path dir) throws IOException {
        DaemonConfig.load(dir)
                .uiPort(7777)
                .uiOrigins(
                        List.of("https://mini.example.ts.net", " ", "https://mini.example.ts.net", "http://b.example"))
                .uiPasswordFile(dir.resolve("ui.pass"))
                .save();

        DaemonConfig read = DaemonConfig.load(dir);
        assertTrue(read.exists());
        assertEquals(7777, read.uiPort());
        // Blanks dropped, duplicates dropped, order kept.
        assertEquals(List.of("https://mini.example.ts.net", "http://b.example"), read.uiOrigins());
        assertEquals(Optional.of(dir.resolve("ui.pass")), read.uiPasswordFile());
        assertTrue(read.ui());

        // Removing every origin removes them from the file rather than leaving the old keys.
        read.uiOrigins(List.of()).ui(false).save();
        DaemonConfig again = DaemonConfig.load(dir);
        assertEquals(List.of(), again.uiOrigins());
        assertFalse(again.ui());
        assertFalse(Files.readString(again.file()).contains("ts.net"));
    }

    @Test
    void theFileHoldsNoSecret(@TempDir Path dir) throws IOException {
        DaemonConfig.load(dir).uiPasswordFile(dir.resolve("ui.pass")).save();
        String written = Files.readString(DaemonConfig.load(dir).file());
        assertTrue(written.contains("ui.passwordFile"), written);
        assertFalse(written.contains("password="), "the file names where the password is, never what it is");
    }

    @Test
    void aValueThatIsNotOneIsRefusedWhereItIs(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(DaemonConfig.FILE_NAME);
        Files.writeString(file, "formatVersion=1\nui.port=not-a-port\n");
        EngineException port = assertThrows(EngineException.class, () -> DaemonConfig.load(dir));
        assertTrue(port.getMessage().contains("ui.port"), port.getMessage());
        assertTrue(port.getMessage().contains(file.toString()), port.getMessage());

        Files.writeString(file, "formatVersion=1\nui.port=70000\n");
        assertThrows(EngineException.class, () -> DaemonConfig.load(dir));

        Files.writeString(file, "formatVersion=1\nui.enabled=maybe\n");
        EngineException flag = assertThrows(EngineException.class, () -> DaemonConfig.load(dir));
        assertTrue(flag.getMessage().contains("true or false"), flag.getMessage());

        // A file from a release that knows more than this one is refused by the version fence.
        Files.writeString(file, "formatVersion=99\nui.port=7777\n");
        assertThrows(EngineException.class, () -> DaemonConfig.load(dir));
    }
}
