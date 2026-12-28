package io.fginc.syncr.storage.sftp;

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
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.keyverifier.KnownHostsServerKeyVerifier;
import org.apache.sshd.client.keyverifier.RejectAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.SshException;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;

/**
 * See the package documentation. One SSH session per provider instance, reopened when it drops.
 *
 * <p>A provider outlives any one connection: the daemon holds it for as long as it hosts the
 * folder, and an SSH session dies whenever the network, the server or a sleeping laptop says so.
 * Every operation therefore goes through {@link #sftp()}, which reconnects when the session it
 * holds is no longer open. Without that, a server that came back stayed unreachable until the
 * daemon was restarted: the client reported "client is closed" for every later call, and the
 * folder's owed commits waited on a restart nobody knew to perform.
 */
public final class SftpStorageProvider implements StorageProvider {

    static final String TEMP_PREFIX = ".tmp-";
    private static final Capabilities CAPABILITIES =
            new Capabilities(false, false, false, false, true, false, false, true);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SftpStorageProviderFactory.Settings settings;

    /**
     * Kept so the session can be made again. It is the same exposure as the authenticated session
     * this object already holds, and it is still never written anywhere.
     */
    private final Credentials credentials;

    private final String root;
    private final int pageSize;

    /** Directories seen to exist, so that a put does not stat its whole path again. A put that finds one gone clears it. */
    private final Set<String> knownDirectories = ConcurrentHashMap.newKeySet();

    private SshClient client;
    private ClientSession session;
    private SftpClient sftp;
    private boolean closed;

    private SftpStorageProvider(SftpStorageProviderFactory.Settings settings, Credentials credentials) {
        this.settings = settings;
        this.credentials = credentials;
        String given = settings.root();
        this.root = given.endsWith("/") && given.length() > 1 ? given.substring(0, given.length() - 1) : given;
        this.pageSize = settings.pageSize();
    }

    static SftpStorageProvider connect(SftpStorageProviderFactory.Settings settings, Credentials credentials) {
        SftpStorageProvider provider = new SftpStorageProvider(settings, credentials);
        provider.open();
        provider.mkdirs(settings.root());
        return provider;
    }

    /**
     * The live client, reconnecting first when the one held is not open any more.
     *
     * <p>Synchronized because the daemon polls a root and delivers to it from different threads,
     * and two of them arriving at a dead session must make one new one rather than two.
     */
    private synchronized SftpClient sftp() {
        if (closed) {
            throw new StorageException(FailureKind.RETRYABLE_TRANSPORT, "provider closed");
        }
        if (session != null && session.isOpen() && sftp != null && sftp.isOpen()) {
            return sftp;
        }
        release();
        open();
        return sftp;
    }

    /**
     * Runs one operation, and when the session it used had already died, reconnects and runs it
     * once more. The same shape as the FTP provider's reopen-once, and it is needed because a
     * session can die between the check and the call, or half-way through the call: the client
     * reports the session as open until it notices the dead socket, which can come after a write
     * to that socket has failed.
     *
     * <p>Only a transport failure is retried, and only when the session that failed is gone. An
     * integrity or permission failure is the server's answer, and asking twice does not change it.
     */
    private <T> T once(java.util.function.Supplier<T> operation) {
        SftpClient used = sftp();
        try {
            return operation.get();
        } catch (StorageException failed) {
            if (failed.kind() != FailureKind.RETRYABLE_TRANSPORT || (used.isOpen() && !socketFailed(failed))) {
                throw failed;
            }
            synchronized (this) {
                // Another thread may have reconnected already; replacing a live session would
                // abandon whatever is running on it.
                if (sftp == used) {
                    release();
                    open();
                }
            }
            return operation.get();
        }
    }

    /** Whether the SSH library reports that the connection itself failed, rather than an answer from the server. */
    private static boolean socketFailed(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof SshException && t.getCause() instanceof IOException) {
                return true;
            }
        }
        return false;
    }

    /** Opens a session and an SFTP channel, and leaves this provider holding them. */
    private void open() {
        SshClient opening = SshClient.setUpDefaultClient();
        opening.setServerKeyVerifier(
                new KnownHostsServerKeyVerifier(RejectAllServerKeyVerifier.INSTANCE, settings.knownHosts()));
        HostKeys.preferKnownHostKeyTypes(opening, settings);
        Optional<String> keyPassphrase = credentials.get(SftpStorageProviderFactory.KEY_PASSPHRASE);
        keyPassphrase.ifPresent(p -> opening.setFilePasswordProvider(FilePasswordProvider.of(p)));
        opening.start();
        ClientSession opened = null;
        try {
            opened = opening.connect(settings.user(), settings.host(), settings.port())
                    .verify(settings.timeout())
                    .getSession();
            if (settings.identity().isPresent()) {
                try (InputStream in =
                        java.nio.file.Files.newInputStream(settings.identity().get())) {
                    Iterable<KeyPair> keys = SecurityUtils.loadKeyPairIdentities(
                            opened,
                            NamedResource.ofName(settings.identity().get().toString()),
                            in,
                            keyPassphrase.map(FilePasswordProvider::of).orElse(null));
                    if (keys != null) {
                        keys.forEach(opened::addPublicKeyIdentity);
                    }
                }
            }
            credentials.get(SftpStorageProviderFactory.PASSWORD).ifPresent(opened::addPasswordIdentity);
            opened.auth().verify(settings.timeout());
            this.client = opening;
            this.session = opened;
            this.sftp = SftpClientFactory.instance().createSftpClient(session);
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            if (opened != null) {
                opened.close(true);
            }
            opening.stop();
            throw classify(e, settings);
        }
    }

    private static StorageException classify(Exception e, SftpStorageProviderFactory.Settings settings) {
        if (e instanceof StorageException se) {
            return se;
        }
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        String where = settings.user() + "@" + settings.host() + ":" + settings.port();
        if (e instanceof SshException ssh) {
            int code = ssh.getDisconnectCode();
            if (code == org.apache.sshd.common.SshConstants.SSH2_DISCONNECT_HOST_KEY_NOT_VERIFIABLE) {
                return new StorageException(
                        FailureKind.INVALID_CONFIGURATION,
                        "host key of " + settings.host() + " is not in " + settings.knownHosts() + "; add it first",
                        null,
                        e);
            }
            if (code == org.apache.sshd.common.SshConstants.SSH2_DISCONNECT_NO_MORE_AUTH_METHODS_AVAILABLE
                    || message.toLowerCase(java.util.Locale.ROOT).contains("auth")) {
                return new StorageException(
                        FailureKind.AUTH_REQUIRED, "authentication failed for " + where + ": " + message, null, e);
            }
        }
        if (message.toLowerCase(java.util.Locale.ROOT).contains("host key")) {
            return new StorageException(
                    FailureKind.INVALID_CONFIGURATION,
                    "host key of " + settings.host() + " is not in " + settings.knownHosts() + "; add it first",
                    null,
                    e);
        }
        return new StorageException(FailureKind.RETRYABLE_TRANSPORT, "cannot reach " + where + ": " + message, null, e);
    }

    @Override
    public Capabilities capabilities() {
        return CAPABILITIES;
    }

    /** Requests of several transfers interleave on the one SFTP channel; answers carry their request's id. */
    @Override
    public int parallelTransfers() {
        return 4;
    }

    private String path(String namespace) {
        return root + "/" + namespace;
    }

    private String path(ObjectKey key) {
        return path(key.namespace()) + "/" + key.name();
    }

    private static boolean status(IOException e, int status) {
        return e instanceof SftpException sftpException && sftpException.getStatus() == status;
    }

    private static boolean missing(IOException e) {
        return status(e, SftpConstants.SSH_FX_NO_SUCH_FILE) || status(e, SftpConstants.SSH_FX_NO_SUCH_PATH);
    }

    static StorageException transport(String what, IOException e) {
        if (status(e, SftpConstants.SSH_FX_PERMISSION_DENIED)) {
            return new StorageException(FailureKind.FORBIDDEN, what + ": permission denied", null, e);
        }
        if (status(e, SftpConstants.SSH_FX_NO_SPACE_ON_FILESYSTEM)) {
            return new StorageException(FailureKind.QUOTA_EXCEEDED, what + ": remote filesystem full", null, e);
        }
        if (status(e, SftpConstants.SSH_FX_FAILURE)
                && (what.startsWith("cannot write ") || what.startsWith("cannot rename into "))) {
            return new StorageException(
                    FailureKind.RETRYABLE_TRANSPORT,
                    what + ": server refused the write. Check remote free space, quota and permissions",
                    null,
                    e);
        }
        if (status(e, SftpConstants.SSH_FX_QUOTA_EXCEEDED)) {
            return new StorageException(FailureKind.QUOTA_EXCEEDED, what + ": quota exceeded", null, e);
        }
        return new StorageException(FailureKind.RETRYABLE_TRANSPORT, what + ": " + e.getMessage(), null, e);
    }

    private void mkdirs(String absolute) {
        String[] segments = absolute.split("/");
        StringBuilder current = new StringBuilder();
        for (String segment : segments) {
            if (segment.isEmpty()) {
                continue;
            }
            current.append('/').append(segment);
            String dir = current.toString();
            if (knownDirectories.contains(dir)) {
                continue;
            }
            try {
                sftp().stat(dir);
            } catch (IOException absent) {
                if (!missing(absent)) {
                    throw transport("cannot stat " + dir, absent);
                }
                try {
                    sftp().mkdir(dir);
                } catch (IOException e) {
                    if (status(e, SftpConstants.SSH_FX_FILE_ALREADY_EXISTS)) {
                        knownDirectories.add(dir);
                        continue; // another writer created it meanwhile
                    }
                    try {
                        if (sftp().stat(dir).isDirectory()) {
                            knownDirectories.add(dir);
                            continue;
                        }
                    } catch (IOException ignored) {
                        // reported below
                    }
                    throw transport("cannot create " + dir, e);
                }
            }
            knownDirectories.add(dir);
        }
    }

    @Override
    public ListPage list(String namespace, Optional<String> pageToken) {
        return once(() -> listOnce(namespace, pageToken));
    }

    private ListPage listOnce(String namespace, Optional<String> pageToken) {
        String dir = path(namespace);
        List<String> names = new ArrayList<>();
        List<String> children = new ArrayList<>();
        if (!exists(dir)) {
            return new ListPage(List.of(), Optional.empty());
        }
        try {
            for (SftpClient.DirEntry entry : sftp().readDir(dir)) {
                String name = entry.getFilename();
                if (name.equals(".") || name.equals("..") || name.startsWith(TEMP_PREFIX) || name.startsWith(".")) {
                    continue;
                }
                if (entry.getAttributes().isDirectory()) {
                    children.add(name);
                } else if (entry.getAttributes().isRegularFile()) {
                    names.add(name);
                }
            }
        } catch (java.io.UncheckedIOException e) {
            if (missing(e.getCause())) {
                return new ListPage(List.of(), Optional.empty());
            }
            throw transport("cannot list " + dir, e.getCause());
        } catch (IOException e) {
            if (missing(e)) {
                return new ListPage(List.of(), Optional.empty());
            }
            throw transport("cannot list " + dir, e);
        }
        Collections.sort(names);
        Collections.sort(children);
        int start = pageToken.map(Integer::parseInt).orElse(0);
        int end = Math.min(names.size(), start + pageSize);
        Optional<String> next = end < names.size() ? Optional.of(Integer.toString(end)) : Optional.empty();
        return new ListPage(names.subList(start, end), start == 0 ? children : List.of(), next);
    }

    @Override
    public long get(ObjectKey key, OutputStream destination, long maxLength) {
        return once(() -> getOnce(key, destination, maxLength));
    }

    private long getOnce(ObjectKey key, OutputStream destination, long maxLength) {
        String file = path(key);
        long size;
        try {
            size = sftp().stat(file).getSize();
        } catch (IOException e) {
            if (missing(e)) {
                throw new StorageException(FailureKind.NOT_FOUND, key.toString(), null, e);
            }
            throw transport("cannot stat " + key, e);
        }
        if (size > maxLength) {
            throw new StorageException(
                    FailureKind.INTEGRITY_FAILURE, key + " is " + size + " bytes, caller accepts " + maxLength);
        }
        try (InputStream in = sftp().read(file)) {
            long copied = 0;
            byte[] buffer = new byte[64 * 1024];
            while (true) {
                // A successful stat is only a hint: the source may grow before or during the read.
                int allowed = (int) Math.min(buffer.length, maxLength - copied);
                int count = in.read(buffer, 0, allowed == 0 ? 1 : allowed);
                if (count < 0) {
                    break;
                }
                if (count > maxLength - copied) {
                    throw new StorageException(
                            FailureKind.INTEGRITY_FAILURE, key + " exceeds " + maxLength + " bytes while reading");
                }
                destination.write(buffer, 0, count);
                copied += count;
            }
            if (copied != size) {
                throw new StorageException(FailureKind.INTEGRITY_FAILURE, key + " changed while reading");
            }
            return copied;
        } catch (IOException e) {
            if (missing(e)) {
                throw new StorageException(FailureKind.NOT_FOUND, key.toString(), null, e);
            }
            throw transport("cannot read " + key, e);
        }
    }

    @Override
    public PutOutcome put(ObjectKey key, ReplayableSource source, long length) {
        return once(() -> putOnce(key, source, length));
    }

    private PutOutcome putOnce(ObjectKey key, ReplayableSource source, long length) {
        String target = path(key);
        if (exists(target)) {
            return sameBytes(target, source, length) ? PutOutcome.CONFIRMED : refuse(key);
        }
        String dir = path(key.namespace());
        String temp = dir + "/" + TEMP_PREFIX + key.name() + "-" + randomHex();
        boolean renamed = false;
        try {
            mkdirs(dir);
            long copied;
            try {
                copied = write(temp, source);
            } catch (IOException e) {
                if (!missing(e)) {
                    throw e;
                }
                // A directory this session knew was removed since: look again and create it once more.
                knownDirectories.clear();
                mkdirs(dir);
                copied = write(temp, source);
            }
            if (copied != length) {
                throw new StorageException(
                        FailureKind.INTEGRITY_FAILURE, key + ": source has " + copied + " bytes, declared " + length);
            }
            try {
                sftp().rename(temp, target);
                renamed = true;
            } catch (IOException raced) {
                // SFTP rename does not replace: another writer landed the name first. Identical bytes are a retry.
                if (exists(target)) {
                    return sameBytes(target, source, length) ? PutOutcome.CONFIRMED : refuse(key);
                }
                throw transport("cannot rename into " + key, raced);
            }
            return PutOutcome.CONFIRMED;
        } catch (IOException e) {
            throw transport("cannot write " + key, e);
        } finally {
            if (!renamed) {
                try {
                    sftp().remove(temp);
                } catch (IOException ignored) {
                    // a leftover is invisible to listings
                }
            }
        }
    }

    private long write(String temp, ReplayableSource source) throws IOException {
        try (InputStream in = source.open();
                OutputStream out = sftp().write(
                                temp,
                                EnumSet.of(
                                        SftpClient.OpenMode.Write,
                                        SftpClient.OpenMode.Create,
                                        SftpClient.OpenMode.Exclusive))) {
            return in.transferTo(out);
        }
    }

    private boolean exists(String file) {
        try {
            sftp().stat(file);
            return true;
        } catch (IOException e) {
            if (missing(e)) {
                return false;
            }
            throw transport("cannot stat " + file, e);
        }
    }

    private static PutOutcome refuse(ObjectKey key) {
        throw new StorageException(FailureKind.INTEGRITY_FAILURE, "different bytes under existing " + key);
    }

    private boolean sameBytes(String existing, ReplayableSource source, long length) {
        try {
            if (sftp().stat(existing).getSize() != length) {
                return false;
            }
            try (InputStream a = sftp().read(existing);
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
        } catch (IOException e) {
            throw transport("cannot compare " + existing, e);
        }
    }

    /** The remote directory's modification time; it moves when a direct entry appears or goes. */
    @Override
    public Optional<String> changeToken(String namespace) {
        return once(() -> changeTokenOnce(namespace));
    }

    private Optional<String> changeTokenOnce(String namespace) {
        String dir = path(namespace);
        try {
            SftpClient.Attributes attributes = sftp().stat(dir);
            return Optional.ofNullable(attributes.getModifyTime()).map(t -> Long.toString(t.toMillis()));
        } catch (IOException e) {
            if (missing(e)) {
                return Optional.of("absent");
            }
            throw transport("cannot stat " + dir, e);
        }
    }

    @Override
    public void delete(ObjectKey key) {
        once(() -> {
            deleteOnce(key);
            return null;
        });
    }

    private void deleteOnce(ObjectKey key) {
        try {
            sftp().remove(path(key));
        } catch (IOException e) {
            if (!missing(e)) {
                throw transport("cannot delete " + key, e);
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        release();
    }

    /** Drops whatever is held, whether it is alive or already dead. */
    private void release() {
        if (sftp != null) {
            try {
                sftp.close();
            } catch (IOException ignored) {
                // the session goes down with the client below
            }
            sftp = null;
        }
        if (session != null) {
            session.close(false);
            session = null;
        }
        if (client != null) {
            client.stop();
            client = null;
        }
    }

    private static String randomHex() {
        byte[] b = new byte[8];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }
}
