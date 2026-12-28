package io.fginc.syncr.engine;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** Version fence for the local properties formats; unversioned files are legacy version zero. */
final class LocalFormat {
    static final String KEY = "formatVersion";
    static final int LATEST = 1;

    /**
     * A root that keeps retained history beside a backend. It is fenced because a release that
     * does not know about the retained half would publish to the backend and leave that half
     * behind, and a gap in retained history is not something a later release can repair.
     */
    static final int RETAINED_BACKEND = 2;

    private LocalFormat() {}

    static void check(Properties properties, Path file) {
        check(properties, file, LATEST);
    }

    static void check(Properties properties, Path file, int highest) {
        String value = properties.getProperty(KEY, "0");
        int version;
        try {
            version = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new EngineException(
                    "invalid local format version '" + value + "' at " + file + "; refusing to write", e);
        }
        if (version < 0 || version > highest) {
            throw new EngineException("unsupported local format version " + version + " at " + file
                    + "; supported versions are 0 to " + highest
                    + "; refusing to write; use a syncr release supporting this format");
        }
    }

    static void checkExisting(Path file) throws IOException {
        checkExisting(file, LATEST);
    }

    static void checkExisting(Path file, int highest) throws IOException {
        if (Files.exists(file)) {
            Properties properties = new Properties();
            try (InputStream in = Files.newInputStream(file)) {
                properties.load(in);
            }
            check(properties, file, highest);
        }
    }
}
