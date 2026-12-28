package io.fginc.syncr.storage.dropbox;

import com.dropbox.core.DbxException;
import com.dropbox.core.DbxHost;
import com.dropbox.core.DbxRequestConfig;
import com.dropbox.core.InvalidAccessTokenException;
import com.dropbox.core.NetworkIOException;
import com.dropbox.core.RateLimitException;
import com.dropbox.core.oauth.DbxCredential;
import com.dropbox.core.oauth.DbxOAuthException;
import com.dropbox.core.v2.DbxClientV2;
import com.dropbox.core.v2.files.DeleteErrorException;
import com.dropbox.core.v2.files.DownloadErrorException;
import com.dropbox.core.v2.files.FileMetadata;
import com.dropbox.core.v2.files.FolderMetadata;
import com.dropbox.core.v2.files.ListFolderContinueErrorException;
import com.dropbox.core.v2.files.ListFolderErrorException;
import com.dropbox.core.v2.files.ListFolderLongpollResult;
import com.dropbox.core.v2.files.ListFolderResult;
import com.dropbox.core.v2.files.Metadata;
import com.dropbox.core.v2.files.UploadErrorException;
import com.dropbox.core.v2.files.WriteError;
import com.dropbox.core.v2.files.WriteMode;
import io.fginc.syncr.storage.spi.Capabilities;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.PutOutcome;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/** See the package documentation. One SDK client per provider instance; the SDK refreshes the access token itself. */
public final class DropboxStorageProvider implements StorageProvider {

    private static final Capabilities CAPABILITIES =
            new Capabilities(true, true, false, true, false, false, false, true);

    private final DropboxStorageProviderFactory.Settings settings;
    private final DbxRequestConfig config;
    private final DbxHost host;
    private final DbxCredential credential;
    private volatile DbxClientV2 client;

    private DropboxStorageProvider(
            DropboxStorageProviderFactory.Settings settings,
            DbxRequestConfig config,
            DbxHost host,
            DbxCredential credential) {
        this.settings = settings;
        this.config = config;
        this.host = host;
        this.credential = credential;
    }

    /**
     * The SDK client. Against the real hosts the SDK refreshes the access
     * token itself; against a test endpoint no constructor takes both a
     * credential and a host, so the token is refreshed here and the client
     * rebuilt when it nears expiry.
     */
    private DbxClientV2 client() {
        if (settings.endpoint().isEmpty()) {
            return client;
        }
        synchronized (credential) {
            if (credential.aboutToExpire() || client == null) {
                try {
                    credential.refresh(config, host, null);
                } catch (DbxOAuthException e) {
                    throw new StorageException(
                            FailureKind.AUTH_REQUIRED,
                            "Dropbox refused the refresh token; run 'syncr dropbox login' again",
                            null,
                            e);
                } catch (DbxException e) {
                    throw classify(e, "refresh the Dropbox token");
                }
                client = new DbxClientV2(config, credential.getAccessToken(), host);
            }
            return client;
        }
    }

    static DropboxStorageProvider open(DropboxStorageProviderFactory.Settings settings, String refreshToken) {
        // Reading waits longer than the longest list_folder/longpoll.
        Duration reading = Duration.ofMillis(Math.max(settings.timeout().toMillis(), 500_000));
        DropboxService service = DropboxService.connect(
                settings.endpoint(), settings.trustStore(), settings.trustStorePassword(), settings.timeout(), reading);
        DbxCredential credential = new DbxCredential("", 0L, refreshToken, settings.appKey());
        DropboxStorageProvider provider =
                new DropboxStorageProvider(settings, service.config(), service.host(), credential);
        provider.probe();
        if (settings.endpoint().isEmpty()) {
            provider.client = new DbxClientV2(service.config(), credential);
        }
        return provider;
    }

    /** Refreshes once at open, so a revoked or wrong refresh token is a clean AUTH_REQUIRED, not a later surprise. */
    private void probe() {
        try {
            credential.refresh(config, host, null);
        } catch (DbxOAuthException e) {
            throw new StorageException(
                    FailureKind.AUTH_REQUIRED,
                    "Dropbox refused the refresh token; run 'syncr dropbox login' again",
                    null,
                    e);
        } catch (DbxException e) {
            throw classify(e, "reach Dropbox");
        }
    }

    @Override
    public Capabilities capabilities() {
        return CAPABILITIES;
    }

    private String folder(String namespace) {
        StringBuilder sb = new StringBuilder(settings.root());
        for (String segment : namespace.split("/")) {
            if (!segment.isEmpty()) {
                sb.append('/').append(segment);
            }
        }
        return sb.toString();
    }

    private String path(ObjectKey key) {
        return folder(key.namespace()) + "/" + key.name();
    }

    private static StorageException classify(DbxException e, String what) {
        if (e instanceof InvalidAccessTokenException) {
            return new StorageException(
                    FailureKind.AUTH_REQUIRED, "Dropbox rejected the token trying to " + what, null, e);
        }
        if (e instanceof RateLimitException r) {
            return new StorageException(
                    FailureKind.RATE_LIMITED,
                    "Dropbox rate limit (retry after " + r.getBackoffMillis() / 1000 + " s) trying to " + what,
                    Duration.ofMillis(r.getBackoffMillis()),
                    e);
        }
        if (e instanceof NetworkIOException) {
            return new StorageException(
                    FailureKind.RETRYABLE_TRANSPORT,
                    "cannot reach Dropbox trying to " + what + ": " + e.getMessage(),
                    null,
                    e);
        }
        return new StorageException(
                FailureKind.RETRYABLE_TRANSPORT, "Dropbox error trying to " + what + ": " + e.getMessage(), null, e);
    }

    private static StorageException write(WriteError w, String what, DbxException e) {
        if (w.isInsufficientSpace()) {
            return new StorageException(FailureKind.QUOTA_EXCEEDED, "Dropbox is full trying to " + what, null, e);
        }
        if (w.isNoWritePermission() || w.isTeamFolder() || w.isAccessRestricted()) {
            return new StorageException(FailureKind.FORBIDDEN, "no permission to " + what, null, e);
        }
        if (w.isTooManyWriteOperations()) {
            return new StorageException(
                    FailureKind.RATE_LIMITED, "too many write operations trying to " + what, null, e);
        }
        return new StorageException(FailureKind.RETRYABLE_TRANSPORT, "Dropbox refused to " + what + ": " + w, null, e);
    }

    @Override
    public ListPage list(String namespace, Optional<String> pageToken) {
        String dir = folder(namespace);
        ListFolderResult result;
        try {
            result = pageToken.isPresent()
                    ? client().files().listFolderContinue(pageToken.get())
                    : client().files()
                            .listFolderBuilder(dir)
                            .withLimit((long) settings.pageSize())
                            .start();
        } catch (ListFolderErrorException e) {
            if (e.errorValue.isPath() && e.errorValue.getPathValue().isNotFound()) {
                return new ListPage(List.of(), Optional.empty());
            }
            throw classify(e, "list " + dir);
        } catch (ListFolderContinueErrorException e) {
            if (e.errorValue.isReset()) {
                throw new StorageException(
                        FailureKind.RETRYABLE_TRANSPORT,
                        "Dropbox reset the listing cursor for " + dir + "; list again");
            }
            throw classify(e, "continue listing " + dir);
        } catch (DbxException e) {
            throw classify(e, "list " + dir);
        }
        List<String> names = new ArrayList<>();
        List<String> children = new ArrayList<>();
        for (Metadata m : result.getEntries()) {
            String name = m.getName();
            if (name.startsWith(".")) {
                continue;
            }
            if (m instanceof FileMetadata) {
                names.add(name);
            } else if (m instanceof FolderMetadata) {
                children.add(name);
            }
        }
        Collections.sort(names);
        Collections.sort(children);
        Optional<String> next = result.getHasMore() ? Optional.of(result.getCursor()) : Optional.empty();
        return new ListPage(names, children, next);
    }

    @Override
    public long get(ObjectKey key, OutputStream destination, long maxLength) {
        String file = path(key);
        try (com.dropbox.core.DbxDownloader<FileMetadata> downloader =
                client().files().download(file)) {
            long size = downloader.getResult().getSize();
            if (size > maxLength) {
                throw new StorageException(
                        FailureKind.INTEGRITY_FAILURE, key + " is " + size + " bytes, caller accepts " + maxLength);
            }
            long copied;
            try (InputStream in = downloader.getInputStream()) {
                byte[] buf = new byte[64 * 1024];
                copied = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    copied += n;
                    if (copied > maxLength) {
                        throw new StorageException(
                                FailureKind.INTEGRITY_FAILURE, key + " exceeds " + maxLength + " bytes");
                    }
                    destination.write(buf, 0, n);
                }
            }
            if (copied != size) {
                throw new StorageException(
                        FailureKind.RETRYABLE_TRANSPORT, key + ": got " + copied + " of " + size + " bytes");
            }
            return copied;
        } catch (DownloadErrorException e) {
            if (e.errorValue.isPath() && e.errorValue.getPathValue().isNotFound()) {
                throw new StorageException(FailureKind.NOT_FOUND, key.toString(), null, e);
            }
            throw classify(e, "read " + key);
        } catch (DbxException e) {
            throw classify(e, "read " + key);
        } catch (IOException e) {
            throw new StorageException(
                    FailureKind.RETRYABLE_TRANSPORT, "cannot read " + key + ": " + e.getMessage(), null, e);
        }
    }

    @Override
    public PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
        String file = path(key);
        // Dropbox stores whatever arrives, so the declaration is checked against the source before anything is sent.
        long actual = measure(source, key);
        if (actual != length) {
            throw new StorageException(
                    FailureKind.INTEGRITY_FAILURE, key + ": source has " + actual + " bytes, declared " + length);
        }
        try (InputStream in = source.open()) {
            client().files()
                    .uploadBuilder(file)
                    .withMode(WriteMode.ADD)
                    .withAutorename(false)
                    .withMute(true)
                    .uploadAndFinish(in, length);
            return PutOutcome.CONFIRMED;
        } catch (UploadErrorException e) {
            if (e.errorValue.isPath()) {
                WriteError reason = e.errorValue.getPathValue().getReason();
                if (reason.isConflict()) {
                    return sameBytes(key, file, source, length) ? PutOutcome.CONFIRMED : refuse(key);
                }
                throw write(reason, "write " + key, e);
            }
            if (e.errorValue.isPayloadTooLarge()) {
                throw new StorageException(
                        FailureKind.INTEGRITY_FAILURE, key + " is too large for one upload", null, e);
            }
            throw classify(e, "write " + key);
        } catch (DbxException e) {
            throw classify(e, "write " + key);
        } catch (IOException e) {
            throw new StorageException(
                    FailureKind.RETRYABLE_TRANSPORT, "cannot write " + key + ": " + e.getMessage(), null, e);
        }
    }

    private static long measure(ReplayableSource source, ObjectKey key) {
        try (InputStream in = source.open()) {
            long n = 0;
            byte[] buf = new byte[64 * 1024];
            int r;
            while ((r = in.read(buf)) > 0) {
                n += r;
            }
            return n;
        } catch (IOException e) {
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot read the source of " + key, null, e);
        }
    }

    private static PutOutcome refuse(ObjectKey key) {
        throw new StorageException(FailureKind.INTEGRITY_FAILURE, "different bytes under existing " + key);
    }

    /** Dropbox uploads are atomic: an existing name either holds our bytes (a retry) or someone else's. */
    private boolean sameBytes(ObjectKey key, String file, ReplayableSource source, long length) {
        try (com.dropbox.core.DbxDownloader<FileMetadata> downloader =
                client().files().download(file)) {
            if (downloader.getResult().getSize() != length) {
                return false;
            }
            try (InputStream a = downloader.getInputStream();
                    InputStream b = source.open()) {
                byte[] bufA = new byte[8192];
                byte[] bufB = new byte[8192];
                while (true) {
                    int na = a.readNBytes(bufA, 0, bufA.length);
                    int nb = b.readNBytes(bufB, 0, bufB.length);
                    if (na != nb || !Arrays.equals(bufA, 0, na, bufB, 0, nb)) {
                        return false;
                    }
                    if (na == 0) {
                        return true;
                    }
                }
            }
        } catch (DbxException e) {
            throw classify(e, "compare " + key);
        } catch (IOException e) {
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot compare " + key, null, e);
        }
    }

    @Override
    public void delete(ObjectKey key) {
        String file = path(key);
        try {
            client().files().deleteV2(file);
        } catch (DeleteErrorException e) {
            if (e.errorValue.isPathLookup() && e.errorValue.getPathLookupValue().isNotFound()) {
                return;
            }
            if (e.errorValue.isPathWrite()) {
                throw write(e.errorValue.getPathWriteValue(), "delete " + key, e);
            }
            throw classify(e, "delete " + key);
        } catch (DbxException e) {
            throw classify(e, "delete " + key);
        }
    }

    /** A recursive cursor over the namespace; {@link #awaitChange} blocks on it. */
    @Override
    public Optional<String> changeCursor(String namespace) {
        String dir = folder(namespace);
        try {
            return Optional.of(client().files()
                    .listFolderGetLatestCursorBuilder(dir)
                    .withRecursive(true)
                    .start()
                    .getCursor());
        } catch (ListFolderErrorException e) {
            if (e.errorValue.isPath() && e.errorValue.getPathValue().isNotFound()) {
                return Optional.empty(); // nothing to watch yet; the caller polls until the folder exists
            }
            throw classify(e, "watch " + dir);
        } catch (DbxException e) {
            throw classify(e, "watch " + dir);
        }
    }

    @Override
    public boolean awaitChange(String cursor, Duration timeout) {
        long seconds = Math.max(30, Math.min(480, timeout.toSeconds()));
        try {
            ListFolderLongpollResult result = client().files().listFolderLongpoll(cursor, seconds);
            if (result.getBackoff() != null && result.getBackoff() > 0) {
                Thread.sleep(Math.min(result.getBackoff(), 60) * 1000);
            }
            return result.getChanges();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (DbxException e) {
            throw classify(e, "long-poll");
        }
    }

    @Override
    public void close() {}
}
