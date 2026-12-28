package io.fginc.syncr.ui;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.engine.Config;
import io.fginc.syncr.engine.PathContainment;
import io.fginc.syncr.engine.PeerInvite;
import io.fginc.syncr.engine.Roots;
import io.fginc.syncr.engine.SecretPlacement;
import io.fginc.syncr.engine.StorePlacement;
import io.fginc.syncr.engine.peer.PeerEnrollment;
import io.fginc.syncr.filesystem.IgnoreDefaults;
import io.fginc.syncr.filesystem.IgnorePreview;
import io.fginc.syncr.filesystem.IgnoreRules;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Local setup preview. Never create a directory, probe a remote machine or accept a credential. */
final class SetupCheck {
    private SetupCheck() {}

    static boolean peerAvailable() {
        return java.nio.file.FileSystems.getDefault()
                .supportedFileAttributeViews()
                .contains("posix");
    }

    private static Path writableDirectory(Path requested) {
        if (!requested.isAbsolute()) throw new IllegalArgumentException("Enter a full path.");
        Path parent = requested.normalize();
        while (parent != null && Files.notExists(parent, LinkOption.NOFOLLOW_LINKS)) parent = parent.getParent();
        if (parent == null || !Files.isDirectory(parent) || !Files.isReadable(parent) || !Files.isWritable(parent))
            throw new IllegalArgumentException("Choose a directory you can read and write.");
        return parent;
    }

    static String preview(Path config, Path requested, String backend, boolean join, Map<String, String> fields)
            throws IOException {
        Path folder = requested.normalize();
        Path ancestor = writableDirectory(folder);
        boolean peer = backend.equals("peer");
        if (peer && (!peerAvailable() || !Files.getFileStore(ancestor).supportsFileAttributeView("posix")))
            throw new IllegalArgumentException("Direct and hybrid sync need POSIX storage. Choose a storage provider.");
        if (Config.exists(folder))
            throw new IllegalArgumentException(
                    "Already set up. Go back to Add a folder and choose Use a folder already set up.");
        if (Files.isSymbolicLink(folder) || Files.isSymbolicLink(folder.resolve(IgnoreRules.FILE_NAME)))
            throw new IllegalArgumentException("Choose a real folder with a regular rules file.");
        if (join && Files.exists(folder)) {
            // Enrollment is durable before the other device approves. Keep the same actor
            // when retrying a dropped connection, without accepting unrelated local state.
            Path state = Config.stateDirectory(folder);
            boolean resuming = peer
                    && Files.isDirectory(state, LinkOption.NOFOLLOW_LINKS)
                    && Files.isRegularFile(state.resolve("peer-enrollment.json"), LinkOption.NOFOLLOW_LINKS)
                    && PeerEnrollment.matches(folder, PeerInvite.decode(fields.getOrDefault("invite", "")));
            try (var entries = Files.list(folder)) {
                if (entries.anyMatch(
                        p -> !(resuming && p.equals(state)) && !p.equals(folder.resolve(IgnoreRules.FILE_NAME))))
                    throw new IllegalArgumentException("Join or recover into an empty folder.");
            }
        }
        for (var entry : Roots.load(config).entries()) {
            if (PathContainment.relation(folder, entry.root()) != PathContainment.Relation.OUTSIDE)
                throw new IllegalArgumentException("Choose a folder outside other synchronized folders.");
        }
        Map<String, String> settings = Map.of();
        if (backend.equals("filesystem")) {
            String location = fields.getOrDefault("store", "").trim();
            Path drive = Path.of(location).normalize();
            writableDirectory(drive);
            if (join && !Files.isDirectory(drive))
                throw new IllegalArgumentException("Mount the storage before joining.");
            settings = Map.of("root", location);
        } else if (backend.equals("sftp")
                && !fields.getOrDefault("identity", "").isBlank()) {
            settings = Map.of("identity", fields.get("identity"));
        }
        SecretPlacement.requireOutside(config, folder, SecretPlacement.privateKeys(backend, settings));
        StorePlacement.requireApart(
                config,
                folder,
                backend,
                settings,
                join && !peer
                        ? Optional.of(Identifier.parse(fields.getOrDefault("repository", "")))
                        : Optional.empty());
        Path file = folder.resolve(IgnoreRules.FILE_NAME);
        boolean existing = Files.exists(file, LinkOption.NOFOLLOW_LINKS);
        if (existing && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("Use a regular .syncrignore file.");
        boolean defaults = !existing && !peer;
        IgnoreRules rules = defaults ? IgnoreDefaults.rules() : IgnoreRules.load(folder);
        IgnorePreview.Preview preview;
        if (!Files.exists(folder)) {
            preview = new IgnorePreview.Preview(0, 0, 0, List.of(), false);
        } else {
            var summary = IgnorePreview.compare(folder, rules, rules);
            if (summary.unreadable() > 0)
                throw new IllegalArgumentException(
                        "Some entries are inaccessible. Check permissions or exclusions first.");
            preview = summary.preview();
        }
        return "{\"files\":" + preview.files() + ",\"bytes\":" + preview.bytes() + ",\"excluded\":" + preview.excluded()
                + ",\"named\":" + WebUi.Json.array(preview.named()) + ",\"defaults\":" + defaults
                + ",\"existing\":" + existing + "}";
    }
}
