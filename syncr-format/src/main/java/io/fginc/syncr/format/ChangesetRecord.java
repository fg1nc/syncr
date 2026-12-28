package io.fginc.syncr.format;

import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.Version;
import java.util.Optional;

/**
 * One version record of a changeset: the model's {@link Version} plus, for
 * files, the manifest that reconstructs its bytes. The version's content
 * digest and length must agree with the manifest.
 */
public record ChangesetRecord(Version version, Optional<FileManifest> manifest) {

    public ChangesetRecord {
        boolean file = version.kind() == Kind.FILE;
        if (file != manifest.isPresent()) {
            throw new FormatException("a FILE record needs a manifest and nothing else may carry one");
        }
        if (file) {
            FileManifest m = manifest.get();
            if (m.fileLength() != version.content().length()
                    || !m.digestHex().equals(version.content().digest())) {
                throw new FormatException("manifest disagrees with the version's content for " + version.path());
            }
        }
    }

    public static ChangesetRecord of(Version version) {
        return new ChangesetRecord(version, Optional.empty());
    }

    public static ChangesetRecord of(Version version, FileManifest manifest) {
        return new ChangesetRecord(version, Optional.of(manifest));
    }
}
