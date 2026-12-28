package io.fginc.syncr.storage.dropbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.StorageException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Signing in, with the browser played by an HTTP client and Dropbox by {@link FakeDropbox}. */
class DropboxLoginTest {

    private static final Duration LONG = Duration.ofMinutes(1);

    private static FakeDropbox fake;
    private static DropboxService service;
    private static final HttpClient browser = HttpClient.newHttpClient();

    @BeforeAll
    static void startServer() throws Exception {
        fake = FakeDropbox.start(Files.createTempDirectory("syncr-dropbox-login"));
        service = DropboxService.connect(
                Optional.of(fake.endpoint()),
                Optional.of(fake.keystore()),
                Optional.of(FakeDropbox.STORE_PASSWORD),
                LONG,
                LONG);
    }

    @AfterAll
    static void stopServer() {
        browser.close();
        fake.close();
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private static HttpResponse<String> visit(String url) throws Exception {
        return browser.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Map<String, String> asked(String url) {
        return FakeDropbox.form(URI.create(url).getRawQuery());
    }

    private static String back(String url, String more) {
        Map<String, String> asked = asked(url);
        return asked.get("redirect_uri") + "?state=" + URLEncoder.encode(asked.get("state"), StandardCharsets.UTF_8)
                + "&" + more;
    }

    private static StorageException failure(DropboxBrowserLogin login) {
        var thrown = assertThrows(
                CompletionException.class,
                () -> login.answer().orTimeout(20, TimeUnit.SECONDS).join());
        return assertInstanceOf(StorageException.class, thrown.getCause());
    }

    @Test
    void theBrowserBringsTheAnswerBackAndNothingListensAfterwards() throws Exception {
        try (var login =
                DropboxBrowserLogin.open(service, List.of(freePort()), LONG).orElseThrow()) {
            Map<String, String> asked = asked(login.url());
            assertEquals(DropboxLogin.APP_KEY, asked.get("client_id"));
            assertEquals("offline", asked.get("token_access_type"));
            assertEquals("S256", asked.get("code_challenge_method"));
            assertEquals("files.metadata.read files.content.read files.content.write", asked.get("scope"));

            String back = back(login.url(), "code=" + fake.authorize(login.url()));
            var page = visit(back);
            assertEquals(200, page.statusCode());
            assertTrue(page.body().contains("Dropbox is connected"), page.body());
            assertEquals(
                    FakeDropbox.REFRESH_TOKEN,
                    login.answer().get(20, TimeUnit.SECONDS).refreshToken());

            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (true) {
                try {
                    visit(back);
                } catch (ConnectException closed) {
                    break;
                } catch (java.io.IOException closing) {
                    // the connection was cut while the listener stopped
                }
                assertTrue(System.nanoTime() < deadline, "the listener is still open");
                Thread.sleep(50);
            }
        }
    }

    @Test
    void aRequestWithoutTheStateOfThisSignInDoesNotEndIt() throws Exception {
        try (var login =
                DropboxBrowserLogin.open(service, List.of(freePort()), LONG).orElseThrow()) {
            String redirect = asked(login.url()).get("redirect_uri");
            for (String query : List.of(
                    "",
                    "?code=stolen",
                    "?state=other&code=stolen",
                    "?state=other&error=access_denied",
                    "?code=%3Cscript%3E&state=%3Cscript%3E")) {
                var refused = visit(redirect + query);
                assertEquals(400, refused.statusCode(), query);
                assertFalse(refused.body().contains("<script>"), refused.body());
            }
            assertEquals(404, visit(redirect.replace("/dropbox", "/")).statusCode());
            assertFalse(login.answer().isDone());

            visit(back(login.url(), "code=" + fake.authorize(login.url())));
            assertEquals(
                    FakeDropbox.REFRESH_TOKEN,
                    login.answer().get(20, TimeUnit.SECONDS).refreshToken());
        }
    }

    @Test
    void refusalCancelAndSilenceEachSayWhatHappened() throws Exception {
        try (var login =
                DropboxBrowserLogin.open(service, List.of(freePort()), LONG).orElseThrow()) {
            var page = visit(back(login.url(), "error=access_denied&error_description=The+user+said+no"));
            assertTrue(page.body().contains("not connected"), page.body());
            StorageException refused = failure(login);
            assertEquals(FailureKind.AUTH_REQUIRED, refused.kind());
            assertTrue(refused.getMessage().contains("not allowed"), refused.getMessage());
        }
        try (var login =
                DropboxBrowserLogin.open(service, List.of(freePort()), LONG).orElseThrow()) {
            visit(back(login.url(), "code=bogus"));
            assertTrue(failure(login).getMessage().contains("refused the code"));
        }
        var cancelled =
                DropboxBrowserLogin.open(service, List.of(freePort()), LONG).orElseThrow();
        cancelled.close();
        assertTrue(failure(cancelled).getMessage().contains("cancelled"));
        try (var login = DropboxBrowserLogin.open(service, List.of(freePort()), Duration.ofMillis(50))
                .orElseThrow()) {
            assertTrue(failure(login).getMessage().contains("in time"));
        }
    }

    @Test
    void aTakenPortIsSkippedAndNoneLeftMeansACodeToPaste() throws Exception {
        try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int busy = taken.getLocalPort(), free = freePort();
            assertTrue(DropboxBrowserLogin.open(service, List.of(busy), LONG).isEmpty());
            try (var login =
                    DropboxBrowserLogin.open(service, List.of(busy, free), LONG).orElseThrow()) {
                assertEquals(
                        "http://localhost:" + free + "/dropbox",
                        asked(login.url()).get("redirect_uri"));
            }
        }
        DropboxLogin login = DropboxLogin.begin(FakeDropbox.APP_KEY, service);
        assertFalse(asked(login.url()).containsKey("redirect_uri"));
        assertFalse(asked(login.url()).containsKey("scope"), "the person's own app decides");
        assertThrows(StorageException.class, () -> login.finish("bogus"));
        assertEquals(
                FakeDropbox.REFRESH_TOKEN,
                login.finish(" " + fake.authorize(login.url()) + "\n").refreshToken(),
                "a mistyped code can be corrected");
    }
}
