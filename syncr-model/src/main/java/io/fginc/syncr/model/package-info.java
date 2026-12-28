/**
 * The pure synchronization model of syncr: path-scoped version vectors, exact
 * parent ancestry, head reduction and conflict presentation.
 *
 * <p>This package is the executable form of PROTOCOL.md sections 3 and 4 and
 * of invariants INV-01 to INV-03. It knows nothing about encryption, storage
 * providers, databases or filesystems, and it must stay that way so the
 * engine, the simulator and the tests can all rely on the same semantics.
 *
 * <p>The rules it enforces:
 * <ul>
 *   <li>A version is superseded only by a version whose vector strictly
 *       dominates it <em>and</em> that names it as a parent or as an ancestor
 *       of a parent. Vector dominance alone never discards a head.</li>
 *   <li>A missing parent keeps its dependants pending; it never justifies
 *       pruning.</li>
 *   <li>An author sequence exceeds every self component it descends from, and
 *       an operation identity (path, actor, sequence) is never reused with a
 *       different record.</li>
 *   <li>Wall-clock time plays no part anywhere.</li>
 * </ul>
 */
package io.fginc.syncr.model;
