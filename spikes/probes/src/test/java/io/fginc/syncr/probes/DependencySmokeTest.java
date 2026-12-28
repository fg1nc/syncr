package io.fginc.syncr.probes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dropbox.core.DbxPKCEWebAuth;
import com.dropbox.core.DbxRequestConfig;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HexFormat;
import org.apache.commons.net.ftp.FTPSClient;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.junit.jupiter.api.Test;

/**
 * SYN-004, ADR-002: the dependencies the roadmap names load and behave on the
 * Java 25 baseline. Each test prints the version it exercised so the run log
 * is the evidence.
 */
class DependencySmokeTest {

    @Test
    void runsOnTheJava25Baseline() {
        System.out.println("Java " + Runtime.version() + " " + System.getProperty("java.vendor"));
        assertEquals(25, Runtime.version().feature());
    }

    @Test
    void h2OpensAndAnswersOnJava25() throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:h2:mem:probe", "sa", "");
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT H2VERSION()")) {
            rs.next();
            System.out.println("H2 " + rs.getString(1));
            assertEquals(org.h2.engine.Constants.VERSION, rs.getString(1));
        }
    }

    @Test
    void hsqldbOpensAndAnswersOnJava25() throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:hsqldb:mem:probe", "SA", "");
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("CALL DATABASE_VERSION()")) {
            rs.next();
            System.out.println("HSQLDB " + rs.getString(1));
            assertFalse(rs.getString(1).isBlank());
        }
    }

    @Test
    void bouncyCastleArgon2idMatchesRfc9106() {
        // RFC 9106 section 5.3: Argon2id, t=3, m=32 KiB, p=4, password 32×0x01,
        // salt 16×0x02, secret 8×0x03, associated data 12×0x04, 32-byte tag.
        byte[] password = repeat((byte) 0x01, 32);
        Argon2Parameters params = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withIterations(3)
                .withMemoryAsKB(32)
                .withParallelism(4)
                .withSalt(repeat((byte) 0x02, 16))
                .withSecret(repeat((byte) 0x03, 8))
                .withAdditional(repeat((byte) 0x04, 12))
                .build();
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(params);
        byte[] tag = new byte[32];
        generator.generateBytes(password, tag);
        String hex = HexFormat.of().formatHex(tag);
        System.out.println("BouncyCastle " + new org.bouncycastle.jce.provider.BouncyCastleProvider().getVersionStr()
                + " Argon2id tag " + hex);
        assertEquals("0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659", hex);
    }

    @Test
    void commonsNetFtpsHostnameVerificationIsOffByDefaultAndCanBeEnabled() {
        FTPSClient client = new FTPSClient();
        System.out.println("Commons Net FTPSClient endpoint checking default: " + client.isEndpointCheckingEnabled());
        assertFalse(client.isEndpointCheckingEnabled(), "the documented default the plugin must override");
        client.setEndpointCheckingEnabled(true);
        assertTrue(client.isEndpointCheckingEnabled());
    }

    @Test
    void dropboxSdkBuildsAPkceFlowOnJava25() {
        DbxRequestConfig config = DbxRequestConfig.newBuilder("syncr-probe/0.0").build();
        DbxPKCEWebAuth auth = new DbxPKCEWebAuth(config, new com.dropbox.core.DbxAppInfo("probe-app-key"));
        System.out.println("Dropbox SDK " + com.dropbox.core.DbxSdkVersion.Version + " PKCE auth "
                + auth.getClass().getSimpleName());
        assertEquals("syncr-probe/0.0", config.getClientIdentifier());
    }

    private static byte[] repeat(byte value, int length) {
        byte[] out = new byte[length];
        java.util.Arrays.fill(out, value);
        return out;
    }
}
