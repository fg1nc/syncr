package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Bootstrap;
import io.fginc.syncr.format.MembershipRecord;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Properties;

/** A frozen, encrypted rotation pair. The caller holds the root's state-store lock throughout stage/resume. */
final class PendingRotation {
    static final String DIRECTORY = "pending-rotation";
    static final String READY = "ready.properties";
    private static final String MEMBERSHIP = "membership.b64";
    private static final String BOOTSTRAP = "bootstrap.b64";

    private PendingRotation() {}

    static void stage(Path root, Config config, int epoch, byte[] membership, byte[] bootstrap) {
        Path directory = directory(root);
        if (epoch < 2
                || epoch > Workspace.MAX_EPOCHS
                || membership.length != config.size().b()
                || bootstrap.length != config.size().b()) {
            throw new EngineException("invalid pending rotation dimensions");
        }
        try {
            PrivateFiles.directory(directory);
            PrivateFiles.forceDirectory(directory.getParent());
            if (Files.exists(directory.resolve(READY), LinkOption.NOFOLLOW_LINKS)) {
                throw new EngineException(
                        "a frozen rotation is pending; reopen this root to resume its identical bytes");
            }
            // Each write forces its file before its atomic rename. The manifest is the
            // completion marker and is published only after both ciphertext files exist.
            PrivateFiles.write(
                    directory.resolve(MEMBERSHIP), Base64.getEncoder().encodeToString(membership));
            PrivateFiles.write(directory.resolve(BOOTSTRAP), Base64.getEncoder().encodeToString(bootstrap));
            String manifest = "repository=" + config.repoId().encoded() + "\nepoch=" + epoch
                    + "\nsize=" + config.size().b() + "\nmembershipHash=" + hash(membership)
                    + "\nbootstrapHash=" + hash(bootstrap) + "\n";
            PrivateFiles.write(directory.resolve(READY), manifest);
        } catch (IOException e) {
            throw new EngineException("cannot freeze the rotation locally; nothing has been uploaded", e);
        }
    }

    static void resume(Path root, Config config, StorageProvider provider) {
        Path directory = directory(root);
        Path ready = directory.resolve(READY);
        if (!Files.exists(ready, LinkOption.NOFOLLOW_LINKS)) {
            return; // incomplete staging never caused a remote write
        }
        if (Files.isSymbolicLink(directory)) {
            throw new EngineException("refusing symbolic link for pending rotation");
        }
        try {
            Properties metadata = new Properties();
            metadata.load(new ByteArrayInputStream(readBounded(ready, 4096)));
            int epoch = Integer.parseInt(metadata.getProperty("epoch"));
            int size = Integer.parseInt(metadata.getProperty("size"));
            if (!config.repoId().encoded().equals(metadata.getProperty("repository"))
                    || size != config.size().b()
                    || epoch < 2
                    || epoch > Workspace.MAX_EPOCHS) {
                throw new EngineException("pending rotation belongs to another repository or format");
            }
            EpochAnchor.State anchor = EpochAnchor.read(root, config.repoId());
            if (epoch < anchor.floor()) {
                throw new EngineException(
                        "pending rotation is older than the observed epoch; preserve it for recovery");
            }
            byte[] membership = ciphertext(directory.resolve(MEMBERSHIP), size);
            byte[] bootstrap = ciphertext(directory.resolve(BOOTSTRAP), size);
            if (!hash(membership).equals(metadata.getProperty("membershipHash"))
                    || !hash(bootstrap).equals(metadata.getProperty("bootstrapHash"))) {
                throw new EngineException("pending rotation ciphertext is damaged; preserve it for recovery");
            }
            Bootstrap.Header header = Bootstrap.header(bootstrap);
            if (!header.repoId().equals(config.repoId()) || !header.size().equals(config.size())) {
                throw new EngineException("pending bootstrap identity does not match the repository");
            }
            if (anchor.accepted() == epoch && !anchor.bootstrapHash().equals(hash(bootstrap))) {
                throw new EngineException("pending bootstrap conflicts with the already accepted epoch");
            }
            ConfirmedWrites.put(
                    provider,
                    new ObjectKey(MembershipRecord.NAMESPACE, MembershipRecord.name(epoch)),
                    membership,
                    "pending membership record");
            ConfirmedWrites.put(provider, Workspace.bootstrapKey(epoch), bootstrap, "pending bootstrap");
            EpochAnchor.observe(root, config.repoId(), epoch);
            // Remove the completion marker first. Interruption during cleanup must never
            // leave an actionable manifest whose ciphertext files have already disappeared.
            Files.delete(ready);
            PrivateFiles.forceDirectory(directory);
            Files.deleteIfExists(directory.resolve(MEMBERSHIP));
            Files.deleteIfExists(directory.resolve(BOOTSTRAP));
        } catch (IOException | IllegalArgumentException e) {
            throw new EngineException(
                    "cannot resume the frozen rotation; preserve pending state and retry reopening", e);
        }
    }

    private static byte[] ciphertext(Path file, int size) throws IOException {
        int encodedLength = Math.multiplyExact((size + 2) / 3, 4);
        byte[] bytes =
                Base64.getDecoder().decode(new String(readBounded(file, encodedLength), StandardCharsets.US_ASCII));
        if (bytes.length != size) {
            throw new EngineException("pending ciphertext has an invalid length");
        }
        return bytes;
    }

    private static byte[] readBounded(Path file, int maximum) throws IOException {
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(maximum + 1);
            if (bytes.length > maximum) {
                throw new EngineException("pending rotation file exceeds its bound");
            }
            return bytes;
        }
    }

    private static Path directory(Path root) {
        return Config.stateDirectory(root).resolve(DIRECTORY);
    }

    private static String hash(byte[] bytes) {
        return Sha256.hex(Sha256.of(bytes));
    }
}
