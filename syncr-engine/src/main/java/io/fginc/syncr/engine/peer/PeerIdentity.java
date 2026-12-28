package io.fginc.syncr.engine.peer;

import io.fginc.syncr.engine.PrivateFiles;
import io.fginc.syncr.format.Sha256;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.DERBitString;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.ExtensionsGenerator;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x509.TBSCertificate;
import org.bouncycastle.asn1.x509.Time;
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator;

/** One installation's Ed25519 key. Local owner-only bytes, never a root actor or password. */
public final class PeerIdentity {
    private static final int MAX_FILE = 16_384;
    private final PrivateKey key;
    private final X509Certificate certificate;
    private final Path source;

    private PeerIdentity(PrivateKey key, X509Certificate certificate, Path source) throws GeneralSecurityException {
        validate(certificate);
        Signature signature = Signature.getInstance("Ed25519");
        byte[] challenge = new SecureRandom().generateSeed(32);
        signature.initSign(key);
        signature.update(challenge);
        byte[] proof = signature.sign();
        signature.initVerify(certificate.getPublicKey());
        signature.update(challenge);
        if (!signature.verify(proof)) throw new GeneralSecurityException("device key mismatch");
        this.source = source.toAbsolutePath().normalize();
        this.key = key;
        this.certificate = certificate;
    }

    /** Explicit creation; an existing identity is never overwritten or silently regenerated. */
    public static synchronized PeerIdentity create(Path file) throws IOException, GeneralSecurityException {
        Path absolute = file.toAbsolutePath().normalize();
        PrivateFiles.directory(absolute.getParent());
        Path guard = absolute.resolveSibling(absolute.getFileName() + ".lock");
        if (Files.isSymbolicLink(guard)) throw new IOException("invalid identity lock");
        try (var channel = java.nio.channels.FileChannel.open(
                guard,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS)) {
            PrivateFiles.restrict(guard, false);
            java.nio.channels.FileLock lock = channel.lock();
            try {
                return createNew(absolute);
            } finally {
                lock.release();
            }
        }
    }

    private static PeerIdentity createNew(Path file) throws IOException, GeneralSecurityException {
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("device identity already exists");
        KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Instant now = Instant.now();
        PeerIdentity identity = new PeerIdentity(
                pair.getPrivate(),
                certificate(pair, now.minus(5, ChronoUnit.MINUTES), now.plus(365, ChronoUnit.DAYS)),
                file);
        byte[] privateBytes = pair.getPrivate().getEncoded();
        try {
            PrivateFiles.write(
                    file,
                    "syncr-device-1\n" + Base64.getEncoder().encodeToString(privateBytes) + "\n"
                            + Base64.getEncoder().encodeToString(identity.certificate.getEncoded()) + "\n");
        } finally {
            Arrays.fill(privateBytes, (byte) 0);
        }
        return identity;
    }

    /** Explicit local certificate renewal keeps the same SPKI and all approved fingerprints. */
    public static synchronized PeerIdentity renewCertificate(Path file) throws IOException, GeneralSecurityException {
        Path absolute = file.toAbsolutePath().normalize();
        Path guard = absolute.resolveSibling(absolute.getFileName() + ".lock");
        if (Files.isSymbolicLink(guard)) throw new IOException("invalid identity lock");
        try (var channel = java.nio.channels.FileChannel.open(
                guard,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS)) {
            PrivateFiles.restrict(guard, false);
            var lock = channel.lock();
            try {
                return load(absolute, true);
            } finally {
                lock.release();
            }
        }
    }

    public static PeerIdentity load(Path file) throws IOException, GeneralSecurityException {
        return load(file, false);
    }

    private static PeerIdentity load(Path file, boolean renew) throws IOException, GeneralSecurityException {
        if (Files.isSymbolicLink(file) || Files.size(file) > MAX_FILE)
            throw new IOException("invalid device identity file");
        PrivateFiles.restrict(file, false);
        String[] lines = Files.readString(file).split("\n");
        if (lines.length != 3 || !lines[0].equals("syncr-device-1"))
            throw new IOException("invalid device identity file");
        byte[] keyBytes;
        byte[] certBytes;
        try {
            keyBytes = Base64.getDecoder().decode(lines[1]);
            certBytes = Base64.getDecoder().decode(lines[2]);
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid device identity encoding");
        }
        try {
            PrivateKey key = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(keyBytes));
            X509Certificate cert = (X509Certificate)
                    CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(certBytes));
            if (renew) {
                validateProfile(cert);
                Instant now = Instant.now();
                cert = certificate(
                        new KeyPair(cert.getPublicKey(), key),
                        now.minus(5, ChronoUnit.MINUTES),
                        now.plus(365, ChronoUnit.DAYS));
            }
            PeerIdentity identity = new PeerIdentity(key, cert, file);
            if (renew)
                PrivateFiles.write(
                        file,
                        "syncr-device-1\n" + Base64.getEncoder().encodeToString(keyBytes) + "\n"
                                + Base64.getEncoder().encodeToString(cert.getEncoded()) + "\n");
            return identity;
        } finally {
            Arrays.fill(keyBytes, (byte) 0);
        }
    }

    Path source() throws IOException {
        return source.toRealPath();
    }

    public String deviceId() {
        return fingerprint(certificate);
    }

    PrivateKey privateKey() {
        return key;
    }

    X509Certificate certificate() {
        return certificate;
    }

    static String fingerprint(X509Certificate certificate) {
        return Sha256.hex(Sha256.of(certificate.getPublicKey().getEncoded()));
    }

    static void validate(X509Certificate certificate) throws GeneralSecurityException {
        certificate.checkValidity();
        validateProfile(certificate);
    }

    private static void validateProfile(X509Certificate certificate) throws GeneralSecurityException {
        if (!certificate.getSigAlgOID().equals("1.3.101.112")
                || !certificate.getPublicKey().getAlgorithm().matches("Ed25519|EdDSA")
                || !certificate.getIssuerX500Principal().equals(certificate.getSubjectX500Principal())
                || certificate.getBasicConstraints() != -1
                || certificate.hasUnsupportedCriticalExtension())
            throw new GeneralSecurityException("unsupported peer certificate");
        boolean[] usage = certificate.getKeyUsage();
        var extended = certificate.getExtendedKeyUsage();
        if (usage == null
                || !usage[0]
                || extended == null
                || !extended.contains("1.3.6.1.5.5.7.3.1")
                || !extended.contains("1.3.6.1.5.5.7.3.2"))
            throw new GeneralSecurityException("unsupported peer certificate usage");
        certificate.verify(certificate.getPublicKey());
    }

    // BC's maintained ASN.1 encoder constructs the X.509 profile; JCA generates and signs the key.
    private static X509Certificate certificate(KeyPair pair, Instant start, Instant end)
            throws GeneralSecurityException, IOException {
        AlgorithmIdentifier algorithm = new AlgorithmIdentifier(new ASN1ObjectIdentifier("1.3.101.112"));
        V3TBSCertificateGenerator builder = new V3TBSCertificateGenerator();
        builder.setSerialNumber(new ASN1Integer(new BigInteger(159, new SecureRandom()).add(BigInteger.ONE)));
        builder.setSignature(algorithm);
        X500Name name = new X500Name("CN=syncr peer");
        builder.setIssuer(name);
        builder.setSubject(name);
        builder.setStartDate(new Time(Date.from(start)));
        builder.setEndDate(new Time(Date.from(end)));
        builder.setSubjectPublicKeyInfo(
                SubjectPublicKeyInfo.getInstance(pair.getPublic().getEncoded()));
        ExtensionsGenerator extensions = new ExtensionsGenerator();
        extensions.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
        extensions.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(new KeyPurposeId[] {
            KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth
        }));
        builder.setExtensions(extensions.generate());
        TBSCertificate tbs = builder.generateTBSCertificate();
        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(pair.getPrivate());
        signature.update(tbs.getEncoded("DER"));
        byte[] encoded = new DERSequence(
                        new org.bouncycastle.asn1.ASN1Encodable[] {tbs, algorithm, new DERBitString(signature.sign())})
                .getEncoded("DER");
        return (X509Certificate)
                CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(encoded));
    }

    @Override
    public String toString() {
        return "PeerIdentity[" + deviceId() + "]";
    }
}
