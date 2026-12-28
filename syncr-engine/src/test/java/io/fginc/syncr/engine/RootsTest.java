package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The registry holds paths only and round-trips through its properties file. */
class RootsTest {

    @TempDir
    Path dir;

    @Test
    void entriesRoundTripAndReplaceByRoot() throws IOException {
        Path config = dir.resolve("config");
        Roots roots = Roots.load(config);
        assertTrue(roots.entries().isEmpty());
        roots.put(new Roots.Entry(dir.resolve("a"), Optional.of(dir.resolve("a.pass")), Optional.empty()));
        roots.put(new Roots.Entry(dir.resolve("b"), Optional.empty(), Optional.of(dir.resolve("b.creds"))));
        roots.put(new Roots.Entry(dir.resolve("a"), Optional.empty(), Optional.empty()));
        roots.save();
        String text = Files.readString(config.resolve(Roots.FILE_NAME));
        assertTrue(text.contains("root.0.path"), text);
        assertFalse(text.contains("a.pass"), "the replaced entry is gone: " + text);

        Roots again = Roots.load(config);
        assertEquals(2, again.entries().size());
        assertEquals(
                Optional.empty(), again.find(dir.resolve("a")).orElseThrow().passphraseFile());
        assertEquals(
                Optional.of(dir.resolve("b.creds").toAbsolutePath().normalize()),
                again.find(dir.resolve("b")).orElseThrow().credentialsFile());
        assertTrue(again.remove(dir.resolve("b")));
        assertFalse(again.remove(dir.resolve("b")));
        again.save();
        assertEquals(1, Roots.load(config).entries().size());
    }

    /**
     * Every launcher has to mean the same directory by SYNCR_CONFIG. The release shim turns it
     * into the system property; a from-source install has no shim, and a variable read by one and
     * ignored by the other puts `daemon start` and `daemon stop` on two different daemons.
     */
    @Test
    void theEnvironmentNamesTheConfigurationDirectory() {
        Map<String, String> environment =
                Map.of("SYNCR_CONFIG", "/etc/syncr-here", "XDG_CONFIG_HOME", "/home/someone/.config");
        assertEquals(Path.of("/etc/syncr-here"), Roots.configDirectory(environment::get));
    }

    @Test
    void xdgIsUsedWhenSyncrConfigIsUnsetOrEmpty() {
        assertEquals(
                Path.of("/home/someone/.config", "syncr"),
                Roots.configDirectory(Map.of("XDG_CONFIG_HOME", "/home/someone/.config")::get));
        // An exported but empty variable is an unset one, not a request to use the process's
        // working directory.
        Map<String, String> blank = Map.of("SYNCR_CONFIG", "  ", "XDG_CONFIG_HOME", "/home/someone/.config");
        assertEquals(Path.of("/home/someone/.config", "syncr"), Roots.configDirectory(blank::get));
    }

    @Test
    void theHomeDirectoryIsTheLastResort() {
        assertEquals(Path.of(System.getProperty("user.home"), ".config", "syncr"), Roots.configDirectory(name -> null));
    }
}
