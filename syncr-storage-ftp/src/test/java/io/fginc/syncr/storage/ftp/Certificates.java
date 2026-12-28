package io.fginc.syncr.storage.ftp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** A self-signed certificate for 127.0.0.1 made by the JDK's keytool at test time. */
final class Certificates {

    static final String PASSWORD = "changeit";

    private Certificates() {}

    static Path selfSigned(Path dir) throws IOException, InterruptedException {
        Path keystore = dir.resolve("server.p12");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        Process kt = new ProcessBuilder(
                        keytool.toString(),
                        "-genkeypair",
                        "-alias",
                        "ftp",
                        "-keyalg",
                        "EC",
                        "-groupname",
                        "secp256r1",
                        "-dname",
                        "CN=127.0.0.1",
                        "-ext",
                        "SAN=ip:127.0.0.1",
                        "-validity",
                        "2",
                        "-storetype",
                        "PKCS12",
                        "-keystore",
                        keystore.toString(),
                        "-storepass",
                        PASSWORD,
                        "-keypass",
                        PASSWORD)
                .redirectErrorStream(true)
                .start();
        String out = new String(kt.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (kt.waitFor() != 0) {
            throw new IOException("keytool failed: " + out);
        }
        return keystore;
    }
}
