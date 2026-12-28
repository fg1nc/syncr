package io.fginc.syncr.engine;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** Shared by one-shot commands and daemon restarts. A Keychain reference never falls back to text. */
public final class PassphraseFiles {
    private PassphraseFiles() {}

    @FunctionalInterface
    interface Lookup {
        char[] find(String account) throws IOException;
    }

    public static boolean keychain(Path path) {
        return path != null
                && path.getFileName() != null
                && path.getFileName().toString().endsWith(".syncr-keychain");
    }

    public static char[] read(Path file) throws IOException {
        return read(file, PassphraseFiles::lookup);
    }

    static char[] read(Path file, Lookup lookup) throws IOException {
        if (keychain(file)) {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 180) {
                throw new IOException("expected a regular Syncr Keychain reference file");
            }
            String text = Files.readString(file).strip();
            String prefix = "syncr-keychain-v1 ";
            if (!text.startsWith(prefix)
                    || !text.substring(prefix.length()).matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}")) {
                throw new IOException("invalid Syncr Keychain reference");
            }
            return lookup.find(text.substring(prefix.length()));
        }
        byte[] source = Files.readAllBytes(file);
        return decode(source);
    }

    static char[] decode(byte[] source) throws IOException {
        try {
            int end = source.length;
            while (end > 0 && (source[end - 1] == '\r' || source[end - 1] == '\n')) end--;
            if (end == 0) throw new IOException("empty passphrase");
            var buffer = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(source, 0, end));
            char[] chars = new char[buffer.remaining()];
            buffer.get(chars);
            if (buffer.hasArray()) Arrays.fill(buffer.array(), '\0');
            return chars;
        } finally {
            Arrays.fill(source, (byte) 0);
        }
    }

    private static char[] lookup(String account) throws IOException {
        if (!System.getProperty("os.name", "").startsWith("Mac"))
            throw new IOException("macOS Keychain is unavailable on this system");
        Process process = new ProcessBuilder(
                        "/usr/bin/security", "find-generic-password", "-s", "io.fginc.syncr", "-a", account, "-w")
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        try (var output = process.getInputStream()) {
            process.getOutputStream().close();
            if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0)
                throw new IOException(
                        "Cannot read the Syncr Keychain item. Check the account and unlock the login keychain.");
            byte[] secret = output.readNBytes(4097);
            if (secret.length > 4096) {
                Arrays.fill(secret, (byte) 0);
                throw new IOException("Syncr Keychain item exceeds 4096 bytes");
            }
            return decode(secret);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("Syncr Keychain lookup interrupted", ex);
        } finally {
            process.destroyForcibly();
        }
    }
}
