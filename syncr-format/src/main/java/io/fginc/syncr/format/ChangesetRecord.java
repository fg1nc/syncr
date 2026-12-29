package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.Version;
import java.util.Optional;

/**
 * One version record of a changeset: the model's {@link Version} plus, for
 * files, the manifest that reconstructs its bytes. The version's content
 * digest and length must agree with the manifest. A checkpoint may hold a
 * file without a manifest: the version is known and its content is not kept.
 */
public record ChangesetRecord(Version version, Optional<FileManifest> manifest) {

    public ChangesetRecord {
        boolean file = version.kind() == Kind.FILE;
        if (!file && manifest.isPresent()) {
            throw new FormatException("only a FILE record may carry a manifest");
        }
        if (manifest.isPresent()) {
            FileManifest m = manifest.get();
            if (m.fileLength() != version.content().length()
                    || !m.digestHex().equals(version.content().digest())) {
                throw new FormatException("manifest disagrees with the version's content for " + version.path());
            }
        }
    }

    /** For a directory or a deletion. */
    public static ChangesetRecord of(Version version) {
        if (version.kind() == Kind.FILE) {
            throw new FormatException("a FILE record needs a manifest");
        }
        return new ChangesetRecord(version, Optional.empty());
    }

    public static ChangesetRecord of(Version version, FileManifest manifest) {
        return new ChangesetRecord(version, Optional.of(manifest));
    }

    /** For a file whose content its author gave up. */
    public static ChangesetRecord withoutContent(Version version) {
        return new ChangesetRecord(version, Optional.empty());
    }

    public boolean contentKept() {
        return manifest.isPresent();
    }
}
