package io.fginc.syncr.probes;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;

/**
 * Child commits exactly N rows, leaves N+1 uncommitted, then parks until the parent kills it. It says
 * {@code at n} every {@link #PROGRESS} commits, so that the parent can tell a slow disk from a stuck writer.
 */
public final class DatabaseWriter {
    static final int PROGRESS = 50;

    private DatabaseWriter() {}

    public static void main(String[] args) throws Exception {
        DatabaseProfile profile = DatabaseProfile.valueOf(args[0]);
        int count = Integer.parseInt(args[2]);
        try (Connection c = profile.open(Path.of(args[1]));
                PreparedStatement insert = c.prepareStatement("INSERT INTO seq (n, payload) VALUES (?, ?)")) {
            c.setAutoCommit(false);
            for (int n = 1; n <= count + 1; n++) {
                insert.setInt(1, n);
                insert.setString(2, "row-" + n);
                insert.executeUpdate();
                if (n <= count) {
                    profile.acknowledge(c);
                    if (n % PROGRESS == 0) System.out.println("at " + n);
                }
            }
            System.out.println("ready " + count);
            System.out.flush();
            // Do not close the connection or begin another commit after the acknowledgement.
            if (System.in.read() < 0) {
                throw new IllegalStateException("parent closed stdin before killing the writer");
            }
        }
    }
}
