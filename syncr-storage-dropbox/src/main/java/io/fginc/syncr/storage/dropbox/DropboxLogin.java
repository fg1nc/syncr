package io.fginc.syncr.storage.dropbox;

import com.dropbox.core.DbxAppInfo;
import com.dropbox.core.DbxAuthFinish;
import com.dropbox.core.DbxException;
import com.dropbox.core.DbxPKCEWebAuth;
import com.dropbox.core.DbxSessionStore;
import com.dropbox.core.DbxWebAuth;
import com.dropbox.core.NetworkIOException;
import com.dropbox.core.TokenAccessType;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.StorageException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * One Dropbox sign-in: the OAuth code flow with PKCE, which needs no client
 * secret. {@link #begin} shows a code to paste back, for any app key.
 * {@link DropboxBrowserLogin} brings the code back by itself, for the app
 * syncr ships with. Only a refresh token comes out of either, and it works
 * with the app key it was granted to and no other.
 */
public final class DropboxLogin {

    /**
     * The key of syncr's own Dropbox app. It identifies the app and is
     * public; its secret is not needed and must never be here. The app is
     * limited to a folder of its own, under {@code Apps} in the account.
     */
    public static final String APP_KEY = "jzo7aed41vhgsuu";

    /** Where repositories go inside the folder of the app when nobody chose. */
    public static final String DEFAULT_ROOT = "/repositories";

    /** The least syncr's own app must be allowed: list, read, and write or delete files. */
    private static final List<String> SCOPES =
            List.of("files.metadata.read", "files.content.read", "files.content.write");

    public record Granted(String refreshToken, Optional<String> accountId) {}

    private final DbxPKCEWebAuth auth;
    private final String url;

    private DropboxLogin(DbxPKCEWebAuth auth, String url) {
        this.auth = auth;
        this.url = url;
    }

    /** The app key to use for what was asked: syncr's own when nothing was. */
    public static String keyFor(String appKey) {
        return appKey == null || appKey.isBlank() ? APP_KEY : appKey.strip();
    }

    /** A sign-in that ends with a code the person pastes back. */
    public static DropboxLogin begin(String appKey) {
        return begin(keyFor(appKey), service());
    }

    static DropboxLogin begin(String appKey, DropboxService service) {
        return begin(appKey, service, DbxWebAuth.newRequestBuilder().withNoRedirect());
    }

    /** A sign-in whose code comes back to {@code redirectUri}, which the app must have registered. */
    static DropboxLogin begin(String appKey, DropboxService service, String redirectUri, DbxSessionStore state) {
        return begin(appKey, service, DbxWebAuth.newRequestBuilder().withRedirectUri(redirectUri, state));
    }

    private static DropboxLogin begin(String appKey, DropboxService service, DbxWebAuth.Request.Builder request) {
        if (appKey.equals(APP_KEY)) request.withScope(SCOPES);
        DbxPKCEWebAuth auth = new DbxPKCEWebAuth(service.config(), new DbxAppInfo(appKey, null, service.host()));
        return new DropboxLogin(
                auth,
                auth.authorize(
                        request.withTokenAccessType(TokenAccessType.OFFLINE).build()));
    }

    static DropboxService service() {
        return DropboxService.connect(
                Optional.empty(), Optional.empty(), Optional.empty(), Duration.ofSeconds(30), Duration.ofSeconds(30));
    }

    /** The address to open in a browser. */
    public String url() {
        return url;
    }

    public Granted finish(String code) {
        try {
            return granted(auth.finishFromCode(code.strip()));
        } catch (DbxException e) {
            throw refused(e);
        }
    }

    /**
     * Finishes with the parameters Dropbox sent to the redirect address.
     *
     * @throws Unrelated when they do not belong to this sign-in, which can still finish
     */
    Granted finish(String redirectUri, DbxSessionStore state, Map<String, String[]> parameters) throws Unrelated {
        try {
            return granted(auth.finishFromRedirect(redirectUri, state, parameters));
        } catch (DbxWebAuth.BadRequestException | DbxWebAuth.BadStateException | DbxWebAuth.CsrfException e) {
            throw new Unrelated(e);
        } catch (DbxWebAuth.NotApprovedException e) {
            throw new StorageException(FailureKind.AUTH_REQUIRED, "access to Dropbox was not allowed", null, e);
        } catch (DbxWebAuth.ProviderException e) {
            throw new StorageException(
                    FailureKind.AUTH_REQUIRED, "Dropbox could not sign in: " + e.getMessage(), null, e);
        } catch (DbxException e) {
            throw refused(e);
        }
    }

    /** A request that is not the answer to this sign-in. */
    static final class Unrelated extends Exception {
        private static final long serialVersionUID = 1L;

        Unrelated(Throwable cause) {
            super(cause);
        }
    }

    private static StorageException refused(DbxException e) {
        return e instanceof NetworkIOException
                ? new StorageException(
                        FailureKind.RETRYABLE_TRANSPORT,
                        "cannot reach Dropbox to check the code: " + e.getMessage(),
                        null,
                        e)
                : new StorageException(
                        FailureKind.AUTH_REQUIRED, "Dropbox refused the code: " + e.getMessage(), null, e);
    }

    private static Granted granted(DbxAuthFinish finish) {
        if (finish.getRefreshToken() == null) {
            throw new StorageException(
                    FailureKind.AUTH_REQUIRED, "no refresh token was issued; the app must allow offline access");
        }
        return new Granted(finish.getRefreshToken(), Optional.ofNullable(finish.getAccountId()));
    }
}
