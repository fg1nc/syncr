package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.ProviderForm;
import io.fginc.syncr.storage.spi.Providers;
import java.util.*;
import org.junit.jupiter.api.Test;

class ProviderPromptTest {
    private static ProviderForm form(String id) {
        return Providers.discover().factory(id).orElseThrow().form();
    }

    private static class Session implements ProviderPrompt.Terminal {
        final Queue<String> answers;
        final List<String> masked = new ArrayList<>();
        final List<String> messages = new ArrayList<>();

        Session(String... answers) {
            this.answers = new ArrayDeque<>(List.of(answers));
        }

        public String read(String prompt, boolean secret) {
            if (secret) masked.add(prompt);
            return answers.remove();
        }

        public void message(String text) {
            messages.add(text);
        }
    }

    @Test
    void allInstalledBackendsDescribeSetup() {
        for (String id : List.of("filesystem", "sftp", "webdav", "ftp", "dropbox", "s3", "gdrive")) {
            assertTrue(form(id).fields().stream().anyMatch(f -> f.required() && !f.secret()), id);
        }
    }

    @Test
    void setupNamesTheExperimentalBackends() {
        for (String id : List.of("filesystem", "sftp", "webdav", "ftp", "dropbox", "s3", "gdrive")) {
            boolean experimental = id.equals("s3") || id.equals("gdrive");
            assertEquals(experimental, form(id).label().endsWith("(experimental)"), id);
        }
        var session = new Session("folder_id", "id", "secret", "token");
        new ProviderPrompt().collect("gdrive", form("gdrive"), Map.of(), null, session);
        assertTrue(session.messages.getFirst().startsWith("Google Drive (experimental) — Not yet tested"));
    }

    @Test
    void retriesInvalidAnswersAndKeepsCredentialsOutOfConfiguration() {
        var session = new Session("bad bucket", "test-bucket/prefix", "us-west-2", "key", " secret ", "");
        var target = new ProviderPrompt().collect("s3", form("s3"), Map.of(), null, session);
        assertEquals(Map.of("root", "test-bucket/prefix"), target.config());
        assertEquals("us-west-2", target.credentials().get("region").orElseThrow());
        assertEquals(" secret ", target.credentials().get("secretAccessKey").orElseThrow());
        assertEquals(3, session.masked.size());
        assertTrue(session.messages.stream().anyMatch(m -> m.contains("Invalid Bucket")));
        assertFalse(session.messages.toString().contains(" secret "));
    }

    @Test
    void anExistingFileSuppliesTheCredentials() {
        var session = new Session("folder_id");
        var credentials = Credentials.of(Map.of("clientId", "id", "clientSecret", "secret", "refreshToken", "token"));
        var target = new ProviderPrompt().collect("gdrive", form("gdrive"), Map.of(), credentials, session);
        assertSame(credentials, target.credentials());
        assertTrue(session.masked.isEmpty());
        assertEquals(Map.of("root", "folder_id"), target.config());
    }

    @Test
    void numericBoundsAndChoicesAreCheckedWithoutEchoingTheAnswer() {
        var fields = form("ftp").fields();
        var port =
                fields.stream().filter(f -> f.key().equals("port")).findFirst().orElseThrow();
        for (String value : List.of("65536", "0", "-1", "1.5", "overflow", "9999999999999999"))
            assertThrows(IllegalArgumentException.class, () -> port.parse(value));
        assertEquals("65535", port.parse("65535"));
        var protocol = fields.stream()
                .filter(f -> f.key().equals("protocol"))
                .findFirst()
                .orElseThrow();
        assertEquals(List.of("ftps", "ftp"), protocol.choices());
        assertThrows(IllegalArgumentException.class, () -> protocol.parse("http"));
        var url = form("webdav").fields().getFirst();
        assertFalse(assertThrows(IllegalArgumentException.class, () -> url.parse("https://user:PRIVATE@example.com/"))
                .getMessage()
                .contains("PRIVATE"));
    }
}
