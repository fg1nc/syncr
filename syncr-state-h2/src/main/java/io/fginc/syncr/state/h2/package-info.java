/**
 * Durable local state over embedded H2 (LOCAL-STATE.md).
 *
 * <p>{@link io.fginc.syncr.state.h2.StateStore} owns one root's
 * database: it applies numbered migrations, uses {@code WRITE_DELAY 0}, and
 * executes {@code CHECKPOINT SYNC} after each commit before acknowledgement.
 * This requests {@code FileChannel.force(true)} in pinned H2 2.6.260; actual
 * power-loss survival still depends on the filesystem and device honoring it.
 * It holds the single writer connection and guards the actor
 * incarnation with an independently written marker file so that a restored or
 * cloned database cannot resume an old sequence.
 *
 * <p>All writes happen inside {@link io.fginc.syncr.state.h2.Tx}: a
 * sequence reservation and the row that needs it commit together or not at
 * all. {@link io.fginc.syncr.state.h2.StateReader} exposes detached
 * query results and ends its read transactions without a commit.
 * Repositories are thin; head computation stays in {@code syncr-model}.
 */
package io.fginc.syncr.state.h2;
