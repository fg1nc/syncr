package io.fginc.syncr.state.h2;

import io.fginc.syncr.model.ActorId;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Optional;

/**
 * The independently protected copy of the actor identity and its sequence
 * floor, kept beside the database in {@code incarnation.marker}. It is
 * written after every committed reservation, fsynced and atomically renamed.
 * On open, a database whose counter is below the marker's floor, or a
 * database without a marker at all, cannot prove continuity and is treated as
 * rolled back (PROTOCOL.md section 3).
 *
 * <p>The marker may lag the database (a crash between commit and marker write)
 * and that is safe: it is a floor, not the truth.
 */
final class IncarnationMarker {

    static final String FILE_NAME = "incarnation.marker";

    record State(ActorId actor, String nonce, long floor) {}

    private IncarnationMarker() {}

    static Optional<State> read(Path dir) {
        Path file = dir.resolve(FILE_NAME);
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        try {
            String actor = null;
            String nonce = null;
            long floor = -1;
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                int eq = line.indexOf('=');
                if (eq < 0) {
                    continue;
                }
                String key = line.substring(0, eq);
                String value = line.substring(eq + 1);
                switch (key) {
                    case "formatVersion" -> {
                        int version = Integer.parseInt(value);
                        if (version < 0 || version > 1) {
                            throw new StateException("unsupported incarnation marker format " + version + " at " + file
                                    + "; supported versions are 0 and 1; refusing to write");
                        }
                    }
                    case "actor" -> actor = value;
                    case "nonce" -> nonce = value;
                    case "floor" -> floor = Long.parseLong(value);
                    default -> {
                        // Additive fields within a supported format are allowed.
                    }
                }
            }
            if (actor == null || nonce == null || floor < 0) {
                throw new StateException("corrupt incarnation marker " + file);
            }
            return Optional.of(new State(new ActorId(actor), nonce, floor));
        } catch (IOException | NumberFormatException e) {
            throw new StateException("cannot read incarnation marker " + file, e);
        }
    }

    static void write(Path dir, State state) {
        Path file = dir.resolve(FILE_NAME);
        Path temp = dir.resolve(FILE_NAME + ".tmp");
        String text = "formatVersion=1\nactor=" + state.actor().value() + "\nnonce=" + state.nonce() + "\nfloor="
                + state.floor() + "\n";
        try {
            try (FileChannel channel = FileChannel.open(
                    temp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                channel.write(java.nio.ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
                channel.force(true);
            }
            replace(temp, file);
        } catch (IOException e) {
            throw new StateException("cannot write incarnation marker " + file, e);
        }
    }

    /**
     * Windows refuses ATOMIC_MOVE+REPLACE when the destination is still
     * delete-pending (antivirus, indexer, or a previous rename). Retry; if
     * the filesystem cannot rename atomically, fall back to a replace.
     */
    private static void replace(Path temp, Path file) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 12; attempt++) {
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (java.nio.file.AccessDeniedException e) {
                last = e;
                try {
                    Thread.sleep(Math.min(40L, 1L << attempt));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw last;
    }
}
