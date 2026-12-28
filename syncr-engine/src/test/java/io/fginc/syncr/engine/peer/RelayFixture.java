package io.fginc.syncr.engine.peer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.HexFormat;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * Operator-side material for relay adapter tests: one relay endpoint certificate, one admission
 * issuer key and the reciprocal credentials it signs. Nothing here is client code.
 */
public final class RelayFixture {
    private static final String PASSWORD = "changeit";

    public final KeyPair issuer;
    public final String issuerId;
    public final String keyId = hex(16);
    public final String pairId = hex(16);
    public final String relayId;
    public final SSLContext relayTls;

    /**
     * One validity window for every credential this fixture mints. The relay pairs two channels
     * only when their credentials agree on notBefore and expiresAt, so a window stamped per call
     * leaves two halves minted either side of a second boundary permanently unpairable, as a
     * PAIR_MISMATCH that reads like a routing fault. An operator's issuer mints both halves of a
     * pair in one call for the same reason.
     */
    private final Instant notBefore = Instant.now().minusSeconds(10);

    private final Instant expiresAt = notBefore.plusSeconds(600);
    private final Path directory;

    public RelayFixture(Path directory) throws Exception {
        this.directory = Files.createDirectories(directory);
        issuer = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        issuerId = RelayCredential.fingerprint(issuer.getPublic());
        Path store = directory.resolve("relay.p12");
        keytool(store);
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(store)) {
            keys.load(input, PASSWORD.toCharArray());
        }
        relayId = RelayCredential.fingerprint(((X509Certificate) keys.getCertificate("relay")).getPublicKey());
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, PASSWORD.toCharArray());
        relayTls = SSLContext.getInstance("TLSv1.3");
        relayTls.init(managers.getKeyManagers(), null, new SecureRandom());
    }

    public RelayCredential credential(String repoId, String deviceId, String peerDeviceId) throws Exception {
        return credential(repoId, deviceId, peerDeviceId, relayId, pairId, notBefore, expiresAt);
    }

    public RelayCredential credential(
            String repoId,
            String deviceId,
            String peerDeviceId,
            String relay,
            String pair,
            Instant notBefore,
            Instant expiresAt)
            throws Exception {
        RelayCredential.Claims claims = new RelayCredential.Claims(
                1,
                relay,
                issuerId,
                pair,
                repoId,
                deviceId,
                peerDeviceId,
                hex(16),
                notBefore.getEpochSecond(),
                expiresAt.getEpochSecond(),
                keyId);
        // The signed bytes do not depend on the signature, so any 64 bytes do to compute them.
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(issuer.getPrivate());
        signer.update(new RelayCredential(claims, new byte[64]).signedMessage());
        return new RelayCredential(claims, signer.sign());
    }

    public RelayConfiguration.Entry entry(String repoId, InetSocketAddress relay, String credentialName) {
        return entry(repoId, relay, credentialName, relayId);
    }

    public RelayConfiguration.Entry entry(
            String repoId, InetSocketAddress relay, String credentialName, String pinned) {
        return new RelayConfiguration.Entry(
                repoId, relay.getHostString(), relay.getPort(), pinned, issuer.getPublic(), credentialName, true);
    }

    /** Writes the credential where {@link RelayConfiguration} expects it and returns the entry. */
    public RelayConfiguration.Entry install(Path configDir, RelayCredential credential, InetSocketAddress relay)
            throws IOException {
        String name = credential.claims().deviceId().substring(0, 16) + ".credential";
        RelayConfiguration.Entry entry = entry(credential.claims().repoId(), relay, name);
        credential.save(RelayConfiguration.credentialFile(configDir, entry));
        new RelayConfiguration(java.util.List.of(entry)).save(configDir);
        return entry;
    }

    /** {@code bytes} is the identifier width in bytes; RELAY.md's Hex16 is sixteen bytes. */
    public static String hex(int bytes) {
        byte[] value = new byte[bytes];
        new SecureRandom().nextBytes(value);
        return HexFormat.of().formatHex(value);
    }

    private void keytool(Path store) throws Exception {
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        Process process = new ProcessBuilder(
                        keytool.toString(),
                        "-genkeypair",
                        "-alias",
                        "relay",
                        "-keyalg",
                        "RSA",
                        "-keysize",
                        "2048",
                        "-sigalg",
                        "SHA256withRSA",
                        "-dname",
                        "CN=syncr relay test",
                        "-validity",
                        "3650",
                        "-storetype",
                        "PKCS12",
                        "-keystore",
                        store.toString(),
                        "-storepass",
                        PASSWORD,
                        "-keypass",
                        PASSWORD)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .start();
        if (process.waitFor() != 0) {
            throw new IOException(
                    "keytool failed: " + new String(process.getInputStream().readAllBytes()));
        }
    }
}
