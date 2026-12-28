package io.fginc.syncr.engine;

import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.Projection;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.state.h2.ConflictRepository;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** A conflict choice bound to every head, including equal-content siblings hidden by projection. */
public record ConflictReview(String revision, VersionId keep, List<Side> sides, Optional<RepositoryPath> copy) {
    private static final int TEXT_LIMIT = 16384;

    public record Side(Version version, Optional<String> text) {}

    static ConflictReview inspect(
            Workspace ws, RepositoryPath path, String choice, boolean showText, Set<Version> heads) throws IOException {
        var projection = Projection.of(heads);
        var presented = projection.presented();
        if (presented.size() < 2) throw changed();
        var primary = presented.getFirst().representative();
        boolean both = choice.equals("both");
        VersionId keep = both || choice.equals("current") ? primary.id() : new VersionId(choice);
        if (presented.stream().noneMatch(p -> p.representative().id().equals(keep))) throw changed();
        if (presented.stream().anyMatch(p -> p.representative().kind() == Kind.DIRECTORY)) {
            throw new EngineException("Folder conflicts need manual review.");
        }
        LocalNames names = LocalNames.load(ws);
        if (names.foreign(path.value()) || ws.ignoreRules().excludes(path.value(), false)) throw changed();
        List<Side> sides = new ArrayList<>();
        var rows = ws.state().reader().conflicts(path);
        for (var head : presented) {
            Version version = head.representative();
            Optional<String> text = Optional.empty();
            if (version.kind() == Kind.FILE) {
                String relative = head == presented.getFirst()
                        ? path.value()
                        : rows.stream()
                                .filter(r -> r.state() == ConflictRepository.State.OPEN
                                        && r.artifactPath() != null
                                        && head.members().stream().anyMatch(m -> m.id().equals(r.version())))
                                .map(ConflictRepository.Row::artifactPath)
                                .findFirst()
                                .orElseThrow(ConflictReview::changed);
                Path file = names.resolve(relative);
                if (head == presented.getFirst()) check(file, version);
                if (showText && presented.size() == 2 && version.content().length() <= TEXT_LIMIT) {
                    text = readText(file, version);
                }
            }
            sides.add(new Side(version, text));
        }
        // Every mapped copy that settlement could remove must still belong to the reviewed heads.
        for (var row : rows) {
            if (row.state() != ConflictRepository.State.OPEN || row.artifactPath() == null) continue;
            var expected = heads.stream()
                    .filter(v -> v.id().equals(row.version()) && v.kind() == Kind.FILE)
                    .findFirst()
                    .orElseThrow(ConflictReview::changed);
            check(names.resolve(row.artifactPath()), expected);
        }
        if (sides.stream().anyMatch(side -> side.text().isEmpty())) {
            sides.replaceAll(side -> new Side(side.version(), Optional.empty()));
        }
        Optional<RepositoryPath> copy = Optional.empty();
        if (both) {
            if (sides.size() != 2 || sides.getLast().version().kind() != Kind.FILE) {
                throw new EngineException("Keeping both requires two file versions.");
            }
            String name = path.value();
            int slash = name.lastIndexOf('/');
            String extension = name.substring(name.lastIndexOf('.') + 1);
            String candidate = name.substring(0, slash + 1) + "syncr-copy-"
                    + sides.getLast().version().id().value()
                    + (name.lastIndexOf('.') > slash && extension.matches("[A-Za-z0-9]{1,16}") ? "." + extension : "");
            var target = new RepositoryPath(candidate);
            if (!Files.notExists(names.resolve(candidate), LinkOption.NOFOLLOW_LINKS)
                    || !ws.state().reader().history(target).versions().isEmpty()
                    || ws.ignoreRules().excludes(candidate, false)) {
                throw new EngineException(
                        "The extra file name is occupied or excluded. Save a separate copy before choosing one version.");
            }
            copy = Optional.of(target);
        }
        String id = ws.config().repoId().hex() + "\n" + path.value() + "\n" + choice + "\n"
                + heads.stream().map(v -> v.id().value()).sorted().toList();
        return new ConflictReview(
                Sha256.hex(Sha256.of(id.getBytes(StandardCharsets.UTF_8))), keep, List.copyOf(sides), copy);
    }

    static EngineException changed() {
        return new EngineException(
                "The conflict changed or a copy is missing. Sync and review the current versions again.");
    }

    private static void check(Path file, Version version) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || Files.size(file) != version.content().length()
                || !Scanner.fingerprint(file).equals(version.content().digest())) throw changed();
    }

    private static Optional<String> readText(Path file, Version version) throws IOException {
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(TEXT_LIMIT + 1);
            if (!Sha256.hex(Sha256.of(bytes)).equals(version.content().digest())) throw changed();
            String text = StandardCharsets.UTF_8
                    .newDecoder()
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            if (text.codePoints()
                    .anyMatch(c -> Character.getType(c) == Character.FORMAT
                            || Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t'))
                return Optional.empty();
            if (text.lines().limit(257).count() > 256) return Optional.empty();
            return Optional.of(text);
        } catch (CharacterCodingException e) {
            return Optional.empty();
        }
    }

    /** Stage a verified ordinary sibling without overwriting a file that arrived after preview. */
    static void copyFile(Workspace ws, Path source, Path target, Version version) throws IOException {
        Path tmp = Files.createTempFile(Config.stateDirectory(ws.root()), "keep-both-", ".tmp");
        try {
            Files.copy(
                    source,
                    tmp,
                    StandardCopyOption.COPY_ATTRIBUTES,
                    StandardCopyOption.REPLACE_EXISTING,
                    LinkOption.NOFOLLOW_LINKS);
            check(tmp, version);
            LocalPaths.check(ws.root(), target);
            Displacement.moveNew(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
