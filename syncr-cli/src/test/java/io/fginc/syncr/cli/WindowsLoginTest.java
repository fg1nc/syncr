package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Document;
import org.xml.sax.InputSource;

/** The login task of the native Windows app, without registering one. */
class WindowsLoginTest {

    private static final String SID = "S-1-5-21-1-2-3-1001";

    private static Document parse(String xml) throws Exception {
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
    }

    private static String text(Document doc, String tag) {
        return doc.getElementsByTagName(tag).item(0).getTextContent();
    }

    @Test
    void theTaskStartsTheAppWithTheExactConfiguration() throws Exception {
        Path app = Path.of("apps & tools", "SyncrTray.exe");
        Path config = Path.of("my config", "syncr");
        Document icon = parse(WindowsLogin.render(app, config, SID, "desktop"));
        assertEquals(app.toString(), text(icon, "Command"));
        assertEquals("--login --config \"" + config + "\"", text(icon, "Arguments"));
        assertEquals(SID, text(icon, "UserId"));
        Document hidden = parse(WindowsLogin.render(app, config, SID, "background"));
        assertEquals("--background --config \"" + config + "\"", text(hidden, "Arguments"));
    }

    @Test
    void theModeIsReadBackFromEitherInstallation() {
        Path app = Path.of("SyncrTray.exe");
        Path config = Path.of("config");
        String desktop = WindowsLogin.render(app, config, SID, "desktop");
        assertEquals("desktop", WindowsLogin.mode(desktop));
        assertEquals("background", WindowsLogin.mode(WindowsLogin.render(app, config, SID, "background")));
        // What packaging/service.ps1 registers under the same name.
        assertEquals("desktop", WindowsLogin.mode("<Arguments>-File \"service.ps1\" run -WithTray</Arguments>"));
        assertEquals("background", WindowsLogin.mode("<Arguments>-File \"service.ps1\" run</Arguments>"));
        // The trigger has its own Enabled element; only the one in Settings turns the task off.
        assertEquals("off", WindowsLogin.mode(desktop.replace("<Settings>", "<Settings><Enabled>false</Enabled>")));
    }

    @Test
    void theAppIsTheOneBesideTheCommand(@TempDir Path folder) throws Exception {
        Path command = folder.resolve("syncr.exe");
        assertTrue(WindowsLogin.app(command).isEmpty());
        Files.createFile(folder.resolve(WindowsLogin.APP));
        assertFalse(WindowsLogin.app(command).isEmpty());
    }

    @Test
    void theTaskFileIsInTheOneEncodingSchtasksReads() {
        assertArrayEquals(new byte[] {(byte) 0xFF, (byte) 0xFE, '<', 0}, WindowsLogin.encoded("<"));
    }
}
