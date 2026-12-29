package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Optional;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.xml.sax.InputSource;

/**
 * The login service definition, without installing one: the actions that talk
 * to launchctl change a machine, and what is worth pinning here is the document
 * they hand it.
 */
@DisabledOnOs(
        value = OS.WINDOWS,
        disabledReason = "launchd is macOS; the fixtures below are POSIX paths a Windows Path.of reshapes")
class LoginServiceTest {

    private static final Path CONFIG = Path.of("/Users/someone/.config/syncr");
    private static final Path EXECUTABLE = Path.of("/opt/homebrew/bin/syncr");

    // A well-formedness check must also work during a network partition.
    private static DocumentBuilderFactory offlineParser() throws javax.xml.parsers.ParserConfigurationException {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        return factory;
    }

    @Test
    void menuLaunchStartsOnlyTheAppWithTheExactConfig() throws Exception {
        var config = Path.of("/tmp/space & custom");
        String xml = LoginService.renderDesktop(Path.of("/Applications/Syncr.app/Contents/MacOS/SyncrMenuBar"), config);
        var doc = offlineParser().newDocumentBuilder().parse(new InputSource(new java.io.StringReader(xml)));
        assertTrue(doc.getDocumentElement().getTextContent().contains(config.toString()));
        assertTrue(xml.contains("SYNCR_CONFIG"));
        assertTrue(xml.contains("<key>AssociatedBundleIdentifiers</key><string>io.fginc.syncr.menubar</string>"));
        assertFalse(xml.contains("<string>daemon</string>"));
        assertFalse(xml.contains("KeepAlive"));
    }

    @Test
    void theDefinitionIsWellFormedXml() throws Exception {
        String plist = LoginService.render(EXECUTABLE, CONFIG);
        // A plist launchd cannot parse is a service that never starts, and the
        // failure surfaces at login rather than here unless this is checked.
        offlineParser().newDocumentBuilder().parse(new InputSource(new java.io.StringReader(plist)));
    }

    @Test
    void itStartsThisExecutableAsADaemonWithoutPrompting() {
        String plist = LoginService.render(EXECUTABLE, CONFIG);
        assertTrue(plist.contains("<string>/opt/homebrew/bin/syncr</string>"), plist);
        assertTrue(plist.contains("<string>daemon</string><string>run</string>"), plist);
        // A login service has no terminal to answer a passphrase prompt on.
        assertTrue(plist.contains("<string>--no-prompt</string>"), plist);
        assertTrue(plist.contains("<key>RunAtLoad</key><true/>"), plist);
    }

    @Test
    void aDeliberateStopIsNotRestarted() {
        // KeepAlive only on an unsuccessful exit: a crash comes back, and
        // `syncr daemon stop` stays stopped instead of being restarted
        // underneath the person who just asked for it.
        assertTrue(LoginService.render(EXECUTABLE, CONFIG)
                .contains("<key>KeepAlive</key><dict><key>SuccessfulExit</key><false/></dict>"));
    }

    @Test
    void theConfigurationDirectoryTravelsInTheDefinition() {
        String plist = LoginService.render(EXECUTABLE, CONFIG);
        // A launchd job inherits no login shell, so an XDG_CONFIG_HOME that only
        // a shell profile exports would not reach it and the service would open
        // a different registry from the one the install command just read.
        assertTrue(plist.contains("<key>XDG_CONFIG_HOME</key><string>/Users/someone/.config</string>"), plist);
    }

    @Test
    void theXdgHomeIsTheParentOfAConfigDirectoryCalledSyncr() {
        assertEquals(Path.of("/Users/someone/.config"), LoginService.xdgHome(CONFIG));
    }

    @Test
    void anUnusualConfigDirectoryIsUsedAsItIs() {
        // Only the conventional <xdg>/syncr has a parent worth exporting; a
        // directory named anything else would send the daemon one level up.
        Path odd = Path.of("/tmp/somewhere-else");
        assertEquals(odd, LoginService.xdgHome(odd));
    }

    @Test
    void outputGoesSomewhereReadableBeforeTheDaemonLogsAnything() {
        String plist = LoginService.render(EXECUTABLE, CONFIG);
        // A service that fails on startup writes nothing to the daemon's own
        // log, so the launchd stream has to land somewhere findable.
        assertTrue(plist.contains("<key>StandardOutPath</key>"), plist);
        assertTrue(plist.contains("/Users/someone/.config/syncr/launchd.log"), plist);
    }

    @Test
    void aPathWithXmlSyntaxInItCannotBreakTheDocument() throws Exception {
        Path awkward = Path.of("/tmp/a & b/<syncr>/'quoted\"");
        String plist = LoginService.render(awkward.resolve("syncr"), awkward);
        assertFalse(plist.contains("/tmp/a & b"), "raw ampersand would end the document early");
        assertTrue(plist.contains("&amp;"), plist);
        offlineParser().newDocumentBuilder().parse(new InputSource(new java.io.StringReader(plist)));
    }

    @Test
    void theLabelMatchesTheOneTheDistributionScriptUses() {
        // packaging/service.sh installs under the same label. Two labels would
        // mean two services fighting over one daemon socket.
        assertEquals("io.fginc.syncr", LoginService.LABEL);
        assertTrue(LoginService.plist().toString().endsWith("Library/LaunchAgents/io.fginc.syncr.plist"));
    }

    @Test
    void theJobOfAProcessIsReadFromWhatLaunchdPrints() {
        String printed = """
                gui/501/io.fginc.syncr = {
                \tactive count = 1
                \tstate = running
                \tprogram = /opt/homebrew/bin/syncr
                \tpid = 4242
                }
                """;
        assertEquals(Optional.of(4242L), LoginService.jobPid(printed));
        assertEquals(Optional.empty(), LoginService.jobPid(printed.replace("pid = 4242", "last exit code = 0")));
        String jobs = "PID\tStatus\tLabel\n-\t0\tio.fginc.syncr\n4242\t0\tcom.example.sync\n";
        assertEquals(Optional.of("com.example.sync"), LoginService.listed(jobs, 4242));
        assertEquals(Optional.empty(), LoginService.listed(jobs, 42));
    }
}
