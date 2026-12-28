package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.format.Sha256;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Properties;

/** Local monotonic observations; a provider cannot erase them by replaying an older bootstrap. */
final class EpochAnchor {
    static final String FILE_NAME = "epoch.anchor";

    record State(int accepted, int floor, String bootstrapHash, String recreated) {}

    private EpochAnchor() {}

    static synchronized State read(Path root, Identifier repository) {
        Path file = Config.stateDirectory(root).resolve(FILE_NAME);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return new State(0, 1, "", ""); // adoption of pre-SYN-031 state establishes its first anchor
        }
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            properties.load(input);
            if (!repository.encoded().equals(properties.getProperty("repository"))) {
                throw new EngineException("local epoch anchor belongs to another repository");
            }
            State state = new State(
                    Integer.parseInt(properties.getProperty("accepted")),
                    Integer.parseInt(properties.getProperty("floor")),
                    properties.getProperty("hash", ""),
                    properties.getProperty("recreated", ""));
            if (state.accepted() < 0
                    || state.floor() < 1
                    || state.accepted() > state.floor()
                    || (state.accepted() > 0 && !state.bootstrapHash().matches("[0-9a-f]{64}"))) {
                throw new EngineException("invalid local epoch anchor");
            }
            if (!state.recreated().isEmpty()) {
                Identifier.parse(state.recreated());
            }
            return state;
        } catch (IOException | IllegalArgumentException e) {
            throw new EngineException(
                    "cannot read local epoch anchor; preserve state and recover from a trusted copy", e);
        }
    }

    static synchronized void accept(Path root, Identifier repository, int epoch, byte[] bootstrap) {
        State previous = read(root, repository);
        String hash = Sha256.hex(Sha256.of(bootstrap));
        if (epoch < previous.floor()) {
            throw new EngineException("provider replayed epoch " + epoch + " below locally observed epoch "
                    + previous.floor() + "; restore current provider state or use trusted recovery material");
        }
        if (epoch == previous.accepted() && !hash.equals(previous.bootstrapHash())) {
            throw new EngineException("bootstrap changed within an already accepted epoch; refusing a repository fork");
        }
        write(root, repository, new State(epoch, epoch, hash, previous.recreated()));
    }

    static synchronized void observe(Path root, Identifier repository, int epoch) {
        State previous = read(root, repository);
        if (epoch > previous.floor()) {
            write(
                    root,
                    repository,
                    new State(previous.accepted(), epoch, previous.bootstrapHash(), previous.recreated()));
        }
    }

    static synchronized void recreated(Path root, Identifier repository, Identifier destination) {
        State previous = read(root, repository);
        if (!previous.recreated().isEmpty() && !previous.recreated().equals(destination.encoded())) {
            throw new EngineException("repository recreation target changed after it was observed");
        }
        if (previous.recreated().isEmpty()) {
            write(
                    root,
                    repository,
                    new State(previous.accepted(), previous.floor(), previous.bootstrapHash(), destination.encoded()));
        }
    }

    private static void write(Path root, Identifier repository, State state) {
        String text = "repository=" + repository.encoded() + "\naccepted=" + state.accepted()
                + "\nfloor=" + state.floor() + "\nhash=" + state.bootstrapHash()
                + "\nrecreated=" + state.recreated() + "\n";
        try {
            PrivateFiles.write(Config.stateDirectory(root).resolve(FILE_NAME), text);
            PeerEpochAccess.changed(root);
        } catch (IOException e) {
            throw new EngineException("cannot preserve local epoch anchor; refusing to continue", e);
        }
    }
}
