package io.fginc.syncr.engine.peer;

import io.fginc.syncr.engine.PrivateFiles;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One operator-issued admission credential (RELAY.md section 2.3).
 *
 * <p>It is protected local input, never repository authorization: it says that an operator
 * allowed two device identities to request one route on one relay. It carries no epoch root,
 * passphrase, object key or peer grant, and using it still requires this device's private key.
 * The claims are re-encoded canonically because the issuer signature and the registration proof
 * are computed over exactly those bytes.
 */
public record RelayCredential(Claims claims, byte[] signature) {
    private static final byte[] DOMAIN = "syncr/relay/v1/credential".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_FILE = 16_384;

    public RelayCredential {
        if (claims == null || signature == null || signature.length != 64) {
            throw new IllegalArgumentException("invalid relay credential");
        }
        signature = signature.clone();
    }

    @Override
    public byte[] signature() {
        return signature.clone();
    }

    public record Claims(
            int version,
            String relayId,
            String issuerId,
            String pairId,
            String repoId,
            String deviceId,
            String peerDeviceId,
            String credentialId,
            long notBefore,
            long expiresAt,
            String keyId) {
        public Claims {
            if (version != 1 || notBefore < 0 || expiresAt <= notBefore) {
                throw new IllegalArgumentException("invalid relay credential claims");
            }
            hex(relayId, 32);
            hex(issuerId, 32);
            hex(pairId, 16);
            hex(repoId, 16);
            hex(deviceId, 32);
            hex(peerDeviceId, 32);
            hex(credentialId, 16);
            hex(keyId, 16);
            if (deviceId.equals(peerDeviceId)) throw new IllegalArgumentException("a device cannot pair with itself");
        }
    }

    /** Reads an owner-only credential file; nothing outside the exact schema is accepted. */
    public static RelayCredential load(Path file) throws IOException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new RelayException(RelayCode.CONFIGURATION, false, "missing relay credential file");
        }
        if (Files.size(file) > MAX_FILE) {
            throw new RelayException(RelayCode.CONFIGURATION, false, "oversized relay credential file");
        }
        PrivateFiles.restrict(file, false);
        return parse(Files.readAllBytes(file));
    }

    /** Writes the credential with owner-only permissions. */
    public void save(Path file) throws IOException {
        PrivateFiles.directory(file.getParent());
        PrivateFiles.write(file, new String(encoded(), StandardCharsets.UTF_8) + "\n");
    }

    public static RelayCredential parse(byte[] bytes) throws RelayException {
        Map<String, Object> object = RelayJson.decode(bytes);
        try {
            RelayJson.fields(object, "claims", "signature");
            if (!List.copyOf(object.keySet()).equals(List.of("claims", "signature"))) {
                throw new IllegalArgumentException("credential field order");
            }
            Map<String, Object> source = RelayJson.object(object.get("claims"));
            RelayJson.fields(
                    source,
                    "v",
                    "relayId",
                    "issuerId",
                    "pairId",
                    "repoId",
                    "deviceId",
                    "peerDeviceId",
                    "credentialId",
                    "notBefore",
                    "expiresAt",
                    "keyId");
            Claims claims = new Claims(
                    RelayJson.integer(source, "v"),
                    RelayJson.string(source, "relayId"),
                    RelayJson.string(source, "issuerId"),
                    RelayJson.string(source, "pairId"),
                    RelayJson.string(source, "repoId"),
                    RelayJson.string(source, "deviceId"),
                    RelayJson.string(source, "peerDeviceId"),
                    RelayJson.string(source, "credentialId"),
                    RelayJson.decimal(source, "notBefore"),
                    RelayJson.decimal(source, "expiresAt"),
                    RelayJson.string(source, "keyId"));
            return new RelayCredential(claims, parseHex(RelayJson.string(object, "signature"), 64));
        } catch (RuntimeException e) {
            throw new RelayException(RelayCode.CONFIGURATION, false, "invalid relay credential");
        }
    }

    /** The exact object REGISTER carries, in the contract's key order. */
    public Map<String, Object> json() {
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("claims", claimsJson());
        object.put("signature", hex(signature));
        return object;
    }

    public byte[] encoded() {
        return RelayJson.encode(json());
    }

    /**
     * Verifies the operator signature against the issuer key pinned in local configuration. The
     * relay verifies it again; checking here turns a foreign or corrupted file into a local
     * configuration error instead of an admission refusal.
     */
    public boolean verify(PublicKey issuerKey) {
        try {
            if (!fingerprint(issuerKey).equals(claims.issuerId())) return false;
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(issuerKey);
            verifier.update(signedMessage());
            return verifier.verify(signature);
        } catch (java.security.GeneralSecurityException e) {
            return false;
        }
    }

    public boolean current(Instant now) {
        long seconds = now.getEpochSecond();
        return seconds >= claims.notBefore() && seconds < claims.expiresAt();
    }

    /** {@code ASCII("syncr/relay/v1/credential") || u32be(length(claims)) || claims}. */
    byte[] signedMessage() {
        byte[] encodedClaims = RelayJson.encode(claimsJson());
        return ByteBuffer.allocate(DOMAIN.length + 4 + encodedClaims.length)
                .put(DOMAIN)
                .putInt(encodedClaims.length)
                .put(encodedClaims)
                .array();
    }

    static String fingerprint(PublicKey key) {
        return hex(sha256(key.getEncoded()));
    }

    static String hex(byte[] bytes) {
        return java.util.HexFormat.of().formatHex(bytes);
    }

    static void hex(String value, int bytes) {
        if (value == null || !value.matches("[0-9a-f]{" + (bytes * 2) + "}")) {
            throw new IllegalArgumentException("invalid fixed-width relay identifier");
        }
    }

    static byte[] parseHex(String value, int bytes) {
        hex(value, bytes);
        return java.util.HexFormat.of().parseHex(value);
    }

    /** Value equality: the signature is compared by content, not by array identity. */
    @Override
    public boolean equals(Object other) {
        return other instanceof RelayCredential value
                && claims.equals(value.claims)
                && java.util.Arrays.equals(signature, value.signature);
    }

    @Override
    public int hashCode() {
        return 31 * claims.hashCode() + java.util.Arrays.hashCode(signature);
    }

    /** Redacted: a credential must not reach a log, a status line or repository metadata. */
    @Override
    public String toString() {
        return "RelayCredential[redacted]";
    }

    private Map<String, Object> claimsJson() {
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("v", claims.version());
        object.put("relayId", claims.relayId());
        object.put("issuerId", claims.issuerId());
        object.put("pairId", claims.pairId());
        object.put("repoId", claims.repoId());
        object.put("deviceId", claims.deviceId());
        object.put("peerDeviceId", claims.peerDeviceId());
        object.put("credentialId", claims.credentialId());
        object.put("notBefore", Long.toString(claims.notBefore()));
        object.put("expiresAt", Long.toString(claims.expiresAt()));
        object.put("keyId", claims.keyId());
        return object;
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
