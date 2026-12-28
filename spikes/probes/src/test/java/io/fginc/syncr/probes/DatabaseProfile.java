package io.fginc.syncr.probes;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;

/** Exact configurations compared by SYN-004; only the synchronous profiles are candidates for durable acknowledgements. */
enum DatabaseProfile {
    H2_DEFAULT(false, false),
    H2_WRITE_DELAY_ZERO(false, true),
    H2_CHECKPOINT_SYNC(false, true),
    HSQLDB_DEFAULT(true, false),
    HSQLDB_WRITE_DELAY_ZERO(true, true);

    final boolean hsqldb;
    final boolean zeroDelay;

    DatabaseProfile(boolean hsqldb, boolean zeroDelay) {
        this.hsqldb = hsqldb;
        this.zeroDelay = zeroDelay;
    }

    Connection open(Path path) throws SQLException {
        String url = (hsqldb ? "jdbc:hsqldb:file:" : "jdbc:h2:file:") + path.toAbsolutePath();
        Connection c = DriverManager.getConnection(url, "SA", "");
        try {
            if (zeroDelay) {
                try (Statement s = c.createStatement()) {
                    s.execute(hsqldb ? "SET FILES WRITE DELAY 0 MILLIS" : "SET WRITE_DELAY 0");
                }
            }
            return c;
        } catch (SQLException e) {
            c.close();
            throw e;
        }
    }

    /** HSQLDB keeps a heartbeat lock after SIGKILL; wait only for its documented stale-lock window. */
    Connection openAfterForcedTermination(Path path) throws SQLException, InterruptedException {
        if (!hsqldb) {
            return open(path);
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        SQLException last = null;
        while (System.nanoTime() < deadline) {
            try {
                return open(path);
            } catch (SQLException e) {
                last = e;
                if (!String.valueOf(e.getMessage()).contains("lock acquisition failure")) {
                    throw e;
                }
                Thread.sleep(250);
            }
        }
        throw new SQLException("HSQLDB lock did not become available after forced termination", last);
    }

    void acknowledge(Connection c) throws SQLException {
        c.commit();
        if (this == H2_CHECKPOINT_SYNC) {
            try (Statement s = c.createStatement()) {
                s.execute("CHECKPOINT SYNC");
            }
        }
    }

    void shutdown(Connection c) throws SQLException {
        if (hsqldb) {
            try (Statement s = c.createStatement()) {
                s.execute("SHUTDOWN");
            }
        }
    }
}
