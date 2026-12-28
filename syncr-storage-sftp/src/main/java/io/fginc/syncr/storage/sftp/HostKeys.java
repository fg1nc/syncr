package io.fginc.syncr.storage.sftp;

import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ServerTrust;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.config.hosts.KnownHostEntry;
import org.apache.sshd.client.config.hosts.KnownHostHashValue;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.client.session.ClientSession.ClientSessionEvent;
import org.apache.sshd.common.NamedFactory;
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.apache.sshd.common.signature.Signature;

/**
 * The known-hosts file as a thing a person can be asked about: what key a
 * server offers, whether the file already answers for it, and the one line
 * that records a decision to trust it.
 *
 * <p>This is the whole of the trust-on-first-use path, deliberately apart from
 * {@link SftpStorageProvider}: a provider that is syncing never learns a host
 * key, it only ever verifies one. Nothing here authenticates, so a probe of a
 * server that turns out to be the wrong one has still been told no password.
 */
final class HostKeys {

    /** The marker OpenSSH writes on a line that must never verify again. */
    private static final String REVOKED = "revoked";

    private HostKeys() {}

    /** A probe's answer, with the key itself kept for {@link #trust}. */
    private record Probed(PublicKey key, ServerTrust.Offer offer) {}

    static ServerTrust.Offer probe(SftpStorageProviderFactory.Settings settings) {
        return ask(settings).offer();
    }

    /**
     * Writes the accepted key into the known-hosts file, after the server has
     * presented it a second time. The gap between reading a fingerprint and
     * clicking yes is short, but it is not zero, and what gets written is the
     * key that is on offer now rather than the one that was on offer then.
     */
    static ServerTrust.Offer trust(SftpStorageProviderFactory.Settings settings, String fingerprint) {
        Probed probed = ask(settings);
        ServerTrust.Offer offer = probed.offer();
        String where = offer.host() + ":" + offer.port();
        if (!offer.fingerprint().equals(fingerprint)) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION,
                    where + " now offers " + offer.keyType() + " " + offer.fingerprint() + ", not the " + fingerprint
                            + " that was accepted; nothing was written");
        }
        return switch (offer.status()) {
            // Two windows, or a retry: the line is already there and adding it again would only
            // make the file harder to read.
            case TRUSTED -> offer;
            case CONFLICT ->
                throw new StorageException(
                        FailureKind.INVALID_CONFIGURATION,
                        settings.knownHosts() + " already holds a different key for " + where + " ("
                                + String.join(", ", offer.alreadyTrusted())
                                + "); it was not replaced. Either the server's key changed or this is not the"
                                + " server. Ask whoever runs it, then edit the file by hand.");
            case UNKNOWN -> {
                append(settings, probed.key());
                yield new ServerTrust.Offer(
                        offer.host(),
                        offer.port(),
                        offer.keyType(),
                        offer.fingerprint(),
                        offer.store(),
                        ServerTrust.Status.TRUSTED,
                        offer.alreadyTrusted());
            }
        };
    }

    /**
     * Opens far enough to see the host key and no further: the verifier keeps
     * the key and refuses, which ends the session before authentication could
     * offer anything to a server nobody has vouched for yet.
     */
    private static Probed ask(SftpStorageProviderFactory.Settings settings) {
        SshClient client = SshClient.setUpDefaultClient();
        AtomicReference<PublicKey> seen = new AtomicReference<>();
        client.setServerKeyVerifier((session, address, key) -> {
            seen.compareAndSet(null, key);
            return false;
        });
        // The same preference the real connection applies, so the key read here is the key that
        // connection will be offered rather than another of the server's keys.
        preferKnownHostKeyTypes(client, settings);
        client.start();
        try {
            ClientSession session = client.connect(settings.user(), settings.host(), settings.port())
                    .verify(settings.timeout())
                    .getSession();
            try {
                // The key arrives during the exchange, which outlives connect(); waiting for the
                // session to reach authentication or die is what makes the verifier run.
                session.waitFor(
                        EnumSet.of(ClientSessionEvent.WAIT_AUTH, ClientSessionEvent.CLOSED, ClientSessionEvent.TIMEOUT),
                        settings.timeout());
            } finally {
                session.close(true);
            }
        } catch (IOException | RuntimeException refused) {
            // Expected: the verifier said no. Anything else and there is simply no key to report.
            if (seen.get() == null) {
                throw new StorageException(
                        FailureKind.RETRYABLE_TRANSPORT,
                        "cannot reach " + settings.host() + ":" + settings.port() + ": "
                                + (refused.getMessage() == null
                                        ? refused.getClass().getSimpleName()
                                        : refused.getMessage()),
                        null,
                        refused);
            }
        } finally {
            client.stop();
        }
        PublicKey key = seen.get();
        if (key == null) {
            throw new StorageException(
                    FailureKind.RETRYABLE_TRANSPORT,
                    settings.host() + ":" + settings.port() + " answered without offering a host key");
        }
        return new Probed(key, compare(settings, key));
    }

    /** What the known-hosts file has to say about this server and this key. */
    private static ServerTrust.Offer compare(SftpStorageProviderFactory.Settings settings, PublicKey key) {
        String type = KeyUtils.getKeyType(key);
        String fingerprint = fingerprint(key);
        List<String> alreadyTrusted = new ArrayList<>();
        boolean revoked = false;
        boolean same = false;
        boolean differsInSameType = false;
        for (KnownHostEntry entry : entries(settings.knownHosts())) {
            if (!entry.isHostMatch(settings.host(), settings.port()) || entry.getKeyEntry() == null) {
                continue;
            }
            PublicKey stored = resolve(entry.getKeyEntry());
            if (stored == null) {
                continue;
            }
            String storedType = KeyUtils.getKeyType(stored);
            boolean matches = fingerprint(stored).equals(fingerprint);
            alreadyTrusted.add(storedType + " " + fingerprint(stored));
            if (REVOKED.equalsIgnoreCase(entry.getMarker()) && matches) {
                revoked = true;
            } else if (matches) {
                same = true;
            } else if (storedType.equals(type)) {
                differsInSameType = true;
            }
        }
        ServerTrust.Status status = revoked
                ? ServerTrust.Status.CONFLICT
                : same
                        ? ServerTrust.Status.TRUSTED
                        : differsInSameType ? ServerTrust.Status.CONFLICT : ServerTrust.Status.UNKNOWN;
        return new ServerTrust.Offer(
                settings.host(), settings.port(), type, fingerprint, settings.knownHosts(), status, alreadyTrusted);
    }

    /** One OpenSSH line, appended; a file without a final newline does not swallow it. */
    private static void append(SftpStorageProviderFactory.Settings settings, PublicKey key) {
        Path file = settings.knownHosts();
        String line = KnownHostHashValue.createHostPattern(settings.host(), settings.port()) + " "
                + PublicKeyEntry.toString(key) + System.lineSeparator();
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            boolean needsNewline = Files.isRegularFile(file) && Files.size(file) > 0 && !endsWithNewline(file);
            Files.writeString(
                    file,
                    needsNewline ? System.lineSeparator() + line : line,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new StorageException(
                    FailureKind.INVALID_CONFIGURATION, "cannot write " + file + ": " + e.getMessage(), null, e);
        }
    }

    private static boolean endsWithNewline(Path file) throws IOException {
        byte[] all = Files.readAllBytes(file);
        byte last = all[all.length - 1];
        return last == '\n' || last == '\r';
    }

    private static List<KnownHostEntry> entries(Path knownHosts) {
        if (!Files.isRegularFile(knownHosts)) {
            return List.of();
        }
        try {
            return KnownHostEntry.readKnownHostEntries(knownHosts);
        } catch (IOException | RuntimeException unreadable) {
            // A file that cannot be parsed trusts nothing, which is what the verifier will also
            // conclude; reporting it as a missing entry keeps one answer rather than two.
            return List.of();
        }
    }

    private static PublicKey resolve(AuthorizedKeyEntry entry) {
        try {
            return entry.resolvePublicKey(null, PublicKeyEntryResolver.IGNORING);
        } catch (IOException | GeneralSecurityException | RuntimeException unusable) {
            return null;
        }
    }

    /** OpenSSH's {@code SHA256:...}, the form a person compares against what the server's operator says. */
    static String fingerprint(PublicKey key) {
        return KeyUtils.getFingerPrint(BuiltinDigests.sha256, key);
    }

    /**
     * Like OpenSSH's HostKeyAlgorithms handling: the key types the known-hosts
     * file already holds for this host are offered first, so a server with
     * several host keys presents the one that can be verified rather than the
     * library's default favourite. A file with one ed25519 line then works
     * against a server that also has ECDSA and RSA keys.
     */
    static void preferKnownHostKeyTypes(SshClient client, SftpStorageProviderFactory.Settings settings) {
        List<String> known = new ArrayList<>();
        for (KnownHostEntry entry : entries(settings.knownHosts())) {
            if (entry.getKeyEntry() != null && entry.isHostMatch(settings.host(), settings.port())) {
                known.add(entry.getKeyEntry().getKeyType());
            }
        }
        if (known.isEmpty()) {
            return;
        }
        List<NamedFactory<Signature>> all = new ArrayList<>(client.getSignatureFactories());
        List<NamedFactory<Signature>> preferred = new ArrayList<>();
        for (String type : known) {
            for (NamedFactory<Signature> factory : all) {
                String name = factory.getName();
                boolean matches = name.equals(type)
                        || (type.equals("ssh-rsa") && (name.equals("rsa-sha2-512") || name.equals("rsa-sha2-256")));
                if (matches && !preferred.contains(factory)) {
                    preferred.add(factory);
                }
            }
        }
        if (preferred.isEmpty()) {
            return;
        }
        for (NamedFactory<Signature> factory : all) {
            if (!preferred.contains(factory)) {
                preferred.add(factory);
            }
        }
        client.setSignatureFactories(preferred);
    }
}
