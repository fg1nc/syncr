package io.fginc.syncr.storage.ftp;

import io.fginc.syncr.storage.spi.Capabilities;
import io.fginc.syncr.storage.spi.Credentials;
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
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPConnectionClosedException;
import org.apache.commons.net.ftp.FTPFile;
import org.apache.commons.net.ftp.FTPReply;
import org.apache.commons.net.ftp.FTPSClient;

/** See the package documentation. One control connection per provider instance, reopened by the operation that needs it. */
public final class FtpStorageProvider implements StorageProvider {

    static final String TEMP_PREFIX = ".tmp-";
    private static final Capabilities CAPABILITIES =
            new Capabilities(false, false, false, false, false, false, false, true);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final FtpStorageProviderFactory.Settings settings;
    private final Credentials credentials;
    private final Set<String> knownDirectories = ConcurrentHashMap.newKeySet();
    private FTPClient client;
    private boolean closed;

    private FtpStorageProvider(FtpStorageProviderFactory.Settings settings, Credentials credentials) {
        this.settings = settings;
        this.credentials = credentials;
    }

    static FtpStorageProvider connect(FtpStorageProviderFactory.Settings settings, Credentials credentials) {
        FtpStorageProvider provider = new FtpStorageProvider(settings, credentials);
        provider.client = provider.open();
        provider.mkdirs(settings.root());
        return provider;
    }

    /** Connects, negotiates TLS when asked (and refuses to go on without it), logs in, sets binary and passive mode. */
    private FTPClient open() {
        FTPClient c;
        if (settings.tls()) {
            FTPSClient s = new FTPSClient(false); // explicit: AUTH TLS on the plain port, never a silent downgrade
            s.setEndpointCheckingEnabled(true);
            // Commons Net's own default only checks certificate dates, not the chain: use the JVM's trust store,
            // or the configured one, so an unknown certificate is refused like a browser would.
            s.setTrustManager(settings.trustStore().map(this::trustManager).orElseGet(FtpStorageProvider::jvmTrust));
            c = s;
        } else {
            c = new FTPClient();
        }
        int millis = (int) settings.timeout().toMillis();
        c.setControlEncoding("UTF-8");
        c.setAutodetectUTF8(true);
        c.setConnectTimeout(millis);
        c.setDefaultTimeout(millis);
        c.setDataTimeout(settings.timeout());
        c.setControlKeepAliveTimeout(java.time.Duration.ofSeconds(30));
        String where = settings.user() + "@" + settings.host() + ":" + settings.port();
        try {
            c.connect(settings.host(), settings.port());
            if (!FTPReply.isPositiveCompletion(c.getReplyCode())) {
                throw failure(c, "connect to " + where);
            }
            if (!c.login(
                    settings.user(),
                    credentials.get(FtpStorageProviderFactory.PASSWORD).orElse(""))) {
                int code = c.getReplyCode();
                c.disconnect();
                throw new StorageException(
                        FailureKind.AUTH_REQUIRED, "authentication failed for " + where + " (" + code + ")");
            }
            if (c instanceof FTPSClient s) {
                s.execPBSZ(0);
                if (!FTPReply.isPositiveCompletion(s.getReplyCode())) {
                    throw new StorageException(
                            FailureKind.INVALID_CONFIGURATION,
                            where + " does not protect the data channel (PBSZ refused)");
                }
                s.execPROT("P");
                if (!FTPReply.isPositiveCompletion(s.getReplyCode())) {
                    throw new StorageException(
                            FailureKind.INVALID_CONFIGURATION,
                            where + " does not protect the data channel (PROT P refused)");
                }
            }
            c.setFileType(FTP.BINARY_FILE_TYPE);
            c.enterLocalPassiveMode();
            c.setUseEPSVwithIPv4(true);
            return c;
        } catch (SSLException e) {
            disconnectQuietly(c);
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION,
                    "TLS: " + e.getMessage() + " (is the server's CA in " + FtpStorageProviderFactory.TRUST_STORE
                            + "?)",
                    null,
                    e);
        } catch (IOException e) {
            disconnectQuietly(c);
            if (e.getCause() instanceof SSLException
                    || String.valueOf(e.getMessage()).contains("AUTH TLS")) {
                throw new StorageException(FailureKind.INVALID_CONFIGURATION, "TLS: " + e.getMessage(), null, e);
            }
            throw new StorageException(
                    FailureKind.RETRYABLE_TRANSPORT, "cannot reach " + where + ": " + e.getMessage(), null, e);
        } catch (StorageException e) {
            disconnectQuietly(c);
            throw e;
        }
    }

    private TrustManager trustManager(java.nio.file.Path trustStore) {
        try (InputStream in = Files.newInputStream(trustStore)) {
            KeyStore ks = KeyStore.getInstance(trustStore.toString().endsWith(".jks") ? "JKS" : "PKCS12");
            ks.load(
                    in,
                    credentials
                            .get(FtpStorageProviderFactory.TRUST_STORE_PASSWORD)
                            .map(String::toCharArray)
                            .orElse(null));
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            return tmf.getTrustManagers()[0];
        } catch (IOException | java.security.GeneralSecurityException e) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION,
                    "cannot load trust store " + trustStore + ": " + e.getMessage(),
                    null,
                    e);
        }
    }

    private static TrustManager jvmTrust() {
        try {
            return org.apache.commons.net.util.TrustManagerUtils.getDefaultTrustManager(null);
        } catch (java.security.GeneralSecurityException e) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION, "cannot load the JVM trust store: " + e.getMessage(), null, e);
        }
    }

    private static void disconnectQuietly(FTPClient c) {
        try {
            if (c.isConnected()) {
                c.disconnect();
            }
        } catch (IOException ignored) {
            // nothing else to release
        }
    }

    private interface Op<T> {
        T run(FTPClient c) throws IOException;
    }

    /** Runs an operation; a dropped control connection is reopened once and the operation tried again. */
    private synchronized <T> T withClient(String what, Op<T> op) {
        if (closed) {
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "provider closed");
        }
        // Closed here when an earlier operation failed and the server could not be reached again.
        if (!client.isConnected()) {
            reopen();
        }
        try {
            return op.run(client);
        } catch (FTPConnectionClosedException | java.net.SocketException | java.io.EOFException dropped) {
            reopen();
            try {
                return op.run(client);
            } catch (IOException e) {
                throw abandoned(what, e);
            }
        } catch (IOException e) {
            throw abandoned(what, e);
        }
    }

    private void reopen() {
        disconnectQuietly(client);
        client = open();
        knownDirectories.clear();
    }

    /**
     * The failure to report, after closing a connection that cannot be used again: a reply that was
     * not read, after a timeout for instance, would be taken for the answer to the next command.
     */
    private StorageException abandoned(String what, IOException e) {
        disconnectQuietly(client);
        return new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot " + what + ": " + e.getMessage(), null, e);
    }

    static StorageException classify(int code, String what) {
        return switch (code) {
            case 530, 332 ->
                new StorageException(
                        FailureKind.AUTH_REQUIRED, "authentication required (" + code + ") trying to " + what);
            case 550 ->
                new StorageException(FailureKind.NOT_FOUND, "not found or not permitted (550) trying to " + what);
            case 553 -> new StorageException(FailureKind.FORBIDDEN, "name not allowed (553) trying to " + what);
            case 552 ->
                new StorageException(FailureKind.QUOTA_EXCEEDED, "storage allocation exceeded (552) trying to " + what);
            case 522 ->
                new StorageException(
                        FailureKind.INVALID_CONFIGURATION,
                        "the server refused the encrypted data connection (522) trying to " + what
                                + "; it probably requires TLS session reuse, which syncr does not support"
                                + " (vsftpd: set require_ssl_reuse=NO)");
            case 421, 425, 426, 450, 451, 452 ->
                new StorageException(
                        FailureKind.RETRYABLE_TRANSPORT, "transient failure (" + code + ") trying to " + what);
            default -> new StorageException(FailureKind.RETRYABLE_TRANSPORT, "FTP " + code + " trying to " + what);
        };
    }

    private static StorageException failure(FTPClient c, String what) {
        return classify(c.getReplyCode(), what);
    }

    @Override
    public Capabilities capabilities() {
        return CAPABILITIES;
    }

    private String directory(String namespace) {
        StringBuilder sb = new StringBuilder(settings.root());
        for (String segment : namespace.split("/")) {
            if (!segment.isEmpty()) {
                sb.append('/').append(segment);
            }
        }
        return sb.toString();
    }

    private String path(ObjectKey key) {
        return directory(key.namespace()) + "/" + key.name();
    }

    private void mkdirs(String absolute) {
        withClient("create " + absolute, c -> {
            StringBuilder current = new StringBuilder();
            for (String segment : absolute.split("/")) {
                if (segment.isEmpty()) {
                    continue;
                }
                current.append('/').append(segment);
                String dir = current.toString();
                if (knownDirectories.contains(dir)) {
                    continue;
                }
                if (c.makeDirectory(dir) || c.changeWorkingDirectory(dir)) {
                    knownDirectories.add(dir);
                } else {
                    throw failure(c, "create directory " + dir);
                }
            }
            return null;
        });
    }

    @Override
    public ListPage list(String namespace, Optional<String> pageToken) {
        String dir = directory(namespace);
        List<String> names = new ArrayList<>();
        List<String> children = new ArrayList<>();
        withClient("list " + dir, c -> {
            FTPFile[] entries;
            if (c.hasFeature("MLST")) {
                entries = c.mlistDir(dir);
            } else {
                entries = c.listFiles(dir);
            }
            int code = c.getReplyCode();
            if (entries == null || (!FTPReply.isPositiveCompletion(code) && entries.length == 0)) {
                if (code == 550 || code == 450) {
                    return null; // absent directory: empty listing, never a deletion
                }
                throw classify(code, "list " + dir);
            }
            for (FTPFile f : entries) {
                String name = f.getName();
                int slash = name.lastIndexOf('/');
                if (slash >= 0) {
                    name = name.substring(slash + 1);
                }
                if (name.equals(".") || name.equals("..") || name.startsWith(TEMP_PREFIX) || name.startsWith(".")) {
                    continue;
                }
                if (f.isDirectory()) {
                    children.add(name);
                } else if (f.isFile()) {
                    names.add(name);
                }
            }
            return null;
        });
        Collections.sort(names);
        Collections.sort(children);
        int start = pageToken.map(Integer::parseInt).orElse(0);
        int end = Math.min(names.size(), start + settings.pageSize());
        Optional<String> next = end < names.size() ? Optional.of(Integer.toString(end)) : Optional.empty();
        return new ListPage(names.subList(start, end), start == 0 ? children : List.of(), next);
    }

    private Optional<Long> size(FTPClient c, String file) throws IOException {
        if (c.hasFeature("SIZE")) {
            String size = c.getSize(file);
            if (size != null) {
                return Optional.of(Long.parseLong(size.trim()));
            }
            if (c.getReplyCode() == 550) {
                return Optional.empty();
            }
        }
        FTPFile f = c.hasFeature("MLST") ? c.mlistFile(file) : null;
        if (f != null && f.isFile()) {
            return Optional.of(f.getSize());
        }
        FTPFile[] listed = c.listFiles(file);
        if (listed != null && listed.length == 1 && listed[0].isFile()) {
            return Optional.of(listed[0].getSize());
        }
        return Optional.empty();
    }

    @Override
    public long get(ObjectKey key, OutputStream destination, long maxLength) {
        String file = path(key);
        return withClient("read " + key, c -> {
            Optional<Long> size = size(c, file);
            if (size.isEmpty()) {
                throw new StorageException(FailureKind.NOT_FOUND, key.toString());
            }
            if (size.get() > maxLength) {
                throw new StorageException(
                        FailureKind.INTEGRITY_FAILURE,
                        key + " is " + size.get() + " bytes, caller accepts " + maxLength);
            }
            InputStream in = c.retrieveFileStream(file);
            if (in == null) {
                throw c.getReplyCode() == 550
                        ? new StorageException(FailureKind.NOT_FOUND, key.toString())
                        : failure(c, "read " + key);
            }
            long copied;
            try (in) {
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
            if (!c.completePendingCommand()) {
                throw failure(c, "finish reading " + key);
            }
            if (copied != size.get()) {
                throw new StorageException(FailureKind.INTEGRITY_FAILURE, key + " changed while reading");
            }
            return copied;
        });
    }

    @Override
    public PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
        String target = path(key);
        String dir = directory(key.namespace());
        mkdirs(dir);
        return withClient("write " + key, c -> {
            Optional<Long> existing = size(c, target);
            if (existing.isPresent()) {
                return reconcile(c, key, target, source, length, existing.get());
            }
            return store(c, key, target, source, length);
        });
    }

    /** Upload to a temporary name, verify the count, then rename into place. */
    private PutOutcome store(FTPClient c, ObjectKey key, String target, ReplayableSource source, long length)
            throws IOException {
        String temp = target.substring(0, target.lastIndexOf('/') + 1) + TEMP_PREFIX + key.name() + "-" + randomHex();
        long copied;
        try (InputStream in = source.open();
                OutputStream out = c.storeFileStream(temp)) {
            if (out == null) {
                throw failure(c, "write " + key);
            }
            byte[] buf = new byte[64 * 1024];
            copied = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                copied += n;
                if (copied > length) {
                    break;
                }
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            c.completePendingCommand();
            c.deleteFile(temp);
            throw e;
        }
        boolean completed = c.completePendingCommand();
        if (copied != length) {
            c.deleteFile(temp);
            throw new StorageException(
                    FailureKind.INTEGRITY_FAILURE, key + ": source has " + copied + " bytes, declared " + length);
        }
        if (!completed) {
            int code = c.getReplyCode();
            c.deleteFile(temp);
            throw classify(code, "write " + key);
        }
        if (!c.rename(temp, target)) {
            int code = c.getReplyCode();
            c.deleteFile(temp);
            throw classify(code, "rename into " + key);
        }
        return PutOutcome.CONFIRMED;
    }

    private PutOutcome reconcile(
            FTPClient c, ObjectKey key, String target, ReplayableSource source, long length, long existingLength)
            throws IOException {
        if (existingLength > length) {
            throw new StorageException(FailureKind.INTEGRITY_FAILURE, "different bytes under existing " + key);
        }
        boolean same = true;
        boolean prefix = existingLength < length;
        InputStream remote = c.retrieveFileStream(target);
        if (remote == null) {
            throw failure(c, "read " + key);
        }
        try (remote;
                InputStream local = source.open()) {
            byte[] bufA = new byte[8192];
            byte[] bufB = new byte[8192];
            while (true) {
                int na = remote.readNBytes(bufA, 0, bufA.length);
                if (na == 0) {
                    break;
                }
                int nb = local.readNBytes(bufB, 0, na);
                if (nb < na || !Arrays.equals(bufA, 0, na, bufB, 0, na)) {
                    same = false;
                    break;
                }
            }
        }
        c.completePendingCommand();
        if (!same) {
            throw new StorageException(FailureKind.INTEGRITY_FAILURE, "different bytes under existing " + key);
        }
        if (prefix) {
            // An interrupted upload landed under the final name: replace it with the whole object.
            if (!c.deleteFile(target)) {
                throw failure(c, "replace the incomplete " + key);
            }
            return store(c, key, target, source, length);
        }
        return PutOutcome.CONFIRMED;
    }

    /** The directory's modification time from MLST when the server offers it; empty otherwise. */
    @Override
    public Optional<String> changeToken(String namespace) {
        String dir = directory(namespace);
        return withClient("probe " + dir, c -> {
            if (!c.hasFeature("MLST")) {
                return Optional.empty();
            }
            FTPFile f = c.mlistFile(dir);
            if (f == null) {
                return c.getReplyCode() == 550 ? Optional.of("absent") : Optional.empty();
            }
            return f.getTimestamp() == null
                    ? Optional.empty()
                    : Optional.of(Long.toString(f.getTimestamp().getTimeInMillis()));
        });
    }

    @Override
    public void delete(ObjectKey key) {
        String file = path(key);
        withClient("delete " + key, c -> {
            if (!c.deleteFile(file) && c.getReplyCode() != 550) {
                throw failure(c, "delete " + key);
            }
            return null;
        });
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (client.isConnected()) {
                client.logout();
            }
        } catch (IOException ignored) {
            // disconnecting anyway
        }
        disconnectQuietly(client);
    }

    private static String randomHex() {
        byte[] b = new byte[8];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }
}
