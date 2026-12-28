/**
 * Local filesystem observation (SYN-007): the canonical path policy of
 * STATE-MACHINES.md section 5, gitignore-style ignore rules, a deterministic
 * recursive scanner, and the reconciler that turns two inventories into
 * changes without ever inferring a deletion from a scope it could not read.
 *
 * <p>The scanner is an observer: it reports what it saw and what it could
 * not see, and leaves persistence and decisions to the engine. Symlinks are
 * not followed, the state directory is never inventoried, and every problem
 * names the rule it violates.
 */
package io.fginc.syncr.filesystem;
