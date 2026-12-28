package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import java.util.List;

/** Everything needed to rebuild one file's bytes: length, plaintext digest and the ordered entries. */
public record FileManifest(long fileLength, byte[] digest, List<ManifestEntry> entries) {

    public FileManifest {
        if (digest.length != Sha256.LENGTH) {
            throw new FormatException("file digest must be 32 bytes");
        }
        digest = digest.clone();
        entries = List.copyOf(entries);
        long total = 0;
        for (ManifestEntry e : entries) {
            total += e.length();
        }
        if (total != fileLength) {
            throw new FormatException("manifest entries cover " + total + " bytes, file is " + fileLength);
        }
    }

    @Override
    public byte[] digest() {
        return digest.clone();
    }

    public String digestHex() {
        return Sha256.hex(digest);
    }
}
