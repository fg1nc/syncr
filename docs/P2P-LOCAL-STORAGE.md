# Retained local P2P history

SYN-046 implements the local publication boundary in [P2P.md §5](P2P.md#5-local-publication-and-retention-boundary).
It supplies engine APIs for local initialization, unlock, capture, retained retrieval and
recovery. [SYN-047](probes/SYN-047.md) adds authenticated, resumable replication between
retained roots. User-facing daemon/CLI configuration remains SYN-048. Mixed P2P/backend
routing remains a separate follow-up.

## Engine entry points

- `Workspace.initPeer(root, passphrase, size)` creates the bootstrap and fresh actor locally.
- `Workspace.openPeer(root, passphrase)` unlocks the retained bootstrap and membership chain.
  Ordinary `Workspace.open` also recognizes the explicit `peer-retained` configuration.
  No backend factory or peer connection is opened. Existing provider roots require explicit
  future conversion; changing an existing root's provider configuration is not supported.
- The existing `Publisher`, `Indexer`, `History`, `Restorer`, conflict model and checkpoints
  use this local repository. `Publisher.Outcome.state()` reports `LOCAL_COMMITTED`; its
  `published()` predicate means the selected mode's publication boundary completed.
  `LOCAL_COMMITTED` says nothing about another device receiving or applying the version.

## Durable publication

One unfinished local intent holds the writer chain. The reservation and exact version
parents are saved in H2. The encrypted snapshot is frozen in private, forced files before
installation. A retry validates the authenticated commit's repository, epoch, author,
sequence and predecessor; walks the changeset and manifests; checks file digests; and
compares the versions with the saved intent. The spool index alone cannot establish
completeness. Frozen identities never read changed user files on retry.

`RetainedStore.installExact` checks B and SHA-256 and installs immutable bytes. Callers must
authenticate AEAD/context before invoking this low-level primitive. Existing engine
publication performs that check. Presence uses a separate SQL table: installed orphan
roots are not eligible history. Only the atomic transaction that records the root's
dependencies, inventory offset, author-chain anchor, logical versions, materialized mapping
and `LOCAL_COMMITTED` outbox state publishes a local commit. Each transaction commits and
runs H2 `CHECKPOINT SYNC`; transactions serialize use of the shared H2 connection.

File writes loop through short writes, force the bytes, install atomically and force the
directory entries. An uncatalogued file found on retry repeats the file and directory
forces before becoming present. A private generation/high-water marker is forced after
the catalog transaction. Peer inventory, exact serving and retention receipts are restricted
to this acknowledged high-water boundary, including during concurrent requests. Success is
then returned. A crash between catalog commit and
notification replays the same sequence's pending `LOCAL_COMMITTED` outcome.

Incomplete reservations without a frozen bundle may be abandoned, leaving a permanent
sequence gap. Missing/corrupt frozen bytes after READY, collisions, or missing/corrupt
committed bytes remain integrity errors for exact-byte repair. Previously committed data
is never evicted to make a retry fit. The next successful commit links the last locally
committed root, skipping abandoned reservations.

## Retention and bounded access

All captured file versions, deleted versions, tombstones, unresolved conflict branches,
their ancestry, and bootstrap/membership records remain on disk indefinitely. Checkpoints
retain their dependencies and frozen ciphertext; repeating a checkpoint at the same
frontier reuses the exact bytes. Checkpoint bundles are scoped by actor and sequence, so a recovered fresh actor
can start at sequence 1 without colliding with preserved old bundles. Current membership
keys can resume authenticated frozen historical-epoch work for an actor that remains
active; rotation never re-encrypts those identities. Checkpoint adoption and peer downtime do not authorize
removal. `Collector.run(true)` and provider deletion explicitly refuse P2P physical GC.
Backend recreation/switch and forced backend rebuild refuse P2P roots before moving state
or writing replacement repositories.

The store exposes exact `Ref(ObjectKey, B, hash)` identities and these bounded APIs:

- `inventory(generation, after, through, maxEntries, maxBytes)` fixes a high-water snapshot,
  returns increasing local catalog offsets, caps entries at 128 and conservatively budgets
  the wire envelope up to 65,536 bytes. Returned root bytes are verified; no full-history
  scan occurs on a page request. Wrong generations, reversed cursors, excessive bounds
  and cursors beyond the local high-water offset are rejected.
- `dependencies(rootOffset, afterKey, maxEntries)` pages the saved direct dependencies.
  Ancestor roots have their own dependency entries and remain retained.
- `openExact(ref)` serves one verified B-byte object reachable from eligible retained
  roots, or an exact retained bootstrap/membership control object. It does not expose
  staging/orphan bytes. The storage-provider adapter is for trusted engine code; peer
  handlers must additionally enforce their session grants and control allowlist.

Received roots rejected by causal validation and their dependent roots are quarantined in
the same transaction as rejection. Their bytes and inventory offsets remain on disk, but
they cannot be advertised or used to authorize object serving. Filtered inventory gaps do
not imply deletion; a completed page still advances to its fixed high-water snapshot.

The initial publication integrity check conservatively rehashes all eligible historical
dependencies before committing a new local version. Notification recovery and explicit
actor recovery also scrub retained history. Memory use is paged for that traversal, but
disk work grows with retained history; incremental authenticated integrity tracking is a
future optimization. Inventory verifies only each returned root and exact object reads
verify their requested bytes. A missing dependency discovered through an exact read or
publication scrub is an integrity error, never an implicit deletion or a successful receipt.

## Capacity and recovery

`usage()` reports retained ciphertext bytes, total private-state bytes (including H2,
spool and checkpoint staging), object/root counts and filesystem usable space.
`setByteLimit` bounds retained ciphertext. Before freezing, publication checks the
additional ciphertext budget and room for both staging and installation. Installation
checks capacity again. Actual write failures can still happen after admission; they
preserve pending exact bytes, retain earlier committed history, and report the action
needed to retry. Operators must free unrelated data, increase the limit, or expand the
filesystem. This phase has no automatic eviction policy.

The 16-byte random store generation survives ordinary restart. Its external marker binds
the actor and catalog high-water offset; an older catalog, mismatched actor or missing
marker stops ordinary open. `RetainedStore.afterActorRecovery(state, size)` is the explicit
rebuild seam after `StateStore.openRecovering` has allocated a fresh actor. It verifies the
remaining retained closure and replaces the generation, invalidating peer possession and
cursor assumptions. A missing catalog requires recovery into a newly initialized retained
store. Recovery must preserve old evidence and explicitly reapprove the fresh actor before
network use; the user-facing workflow belongs to SYN-048. An unfinished intent or pending
local-success notification owned by an earlier actor stops new capture until explicit
recovery resolves it; it is never resumed as a new actor's publication.
Copying all state can defeat local rollback detection; neither generation nor device identity proves global freshness.

## Filesystem and compatibility limits

This retained durability implementation requires POSIX owner-only permissions and working
file/directory forcing (the supported macOS/Linux profile). Unsupported filesystem
operations fail visibly. Windows retained P2P initialization is explicitly refused until a
tested directory-durability implementation exists; existing Windows backend operation is
unchanged. Process-crash and injected I/O tests exercise the software boundary. They do not
prove survival of faulty hardware, lying drive caches, catastrophic disk loss, or every
filesystem's behavior under physical power removal. Keep an independent backup.

H2 schema 5 is additive and preserves backend publication/recovery state; persisted
encrypted FORMAT bytes and provider contracts are unchanged. Existing backend tests run
alongside the retained-history tests. The temporary backend spool's original behavior is
preserved; strict local forcing applies to P2P frozen bundles.

## Verification

`RetainedHistoryTest` covers observed offline versions/deletion across reopen; exact
historical extraction; reserve/freeze/install/catalog/notification crash hooks; sequence
gaps; frozen identity after changing local files; quota and injected write failures;
missing frozen/committed data; omitted dependency lines; bounded snapshot pagination;
checkpoint repeat identity; membership rotation; conflict retention; private state,
symlink rejection and generation recovery; and short-write/no-progress behavior.

`LocalCompatibilityCliTest` confirms forced backend rebuild preserves retained state.
`MigratorTest` verifies schema-4 backend identity/outbox rows survive schema 5. Existing
publisher recovery, membership, history, storage-provider and end-to-end suites remain
regressions for the backend path.
