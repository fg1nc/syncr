# Local state and filesystem synchronization

Status: proposed design. This document complements [PROTOCOL.md](PROTOCOL.md), [SECURITY.md](SECURITY.md) and the [roadmap](../ROADMAP.md).

> The key words **MUST**, **MUST NOT**, **SHOULD**, **SHOULD NOT** and **MAY** in this
> document are to be interpreted as described in BCP 14
> ([RFC 2119](https://datatracker.ietf.org/doc/html/rfc2119),
> [RFC 8174](https://datatracker.ietf.org/doc/html/rfc8174)) when, and only when, they
> appear in all capitals. They bind an implementation; the same words in lowercase are
> ordinary prose and carry no requirement.

## Ownership and database

[SYN-030's compatibility policy](DISTRIBUTION.md#supported-compatibility) defines supported
local format/schema upgrades, preflight refusal before writes, migration backups and
software rollback limits. Binary replacement retains the external registry and each root's
complete `.syncr` directory. Never restore an old incarnation marker as a software rollback.

One daemon per user session hosts every configured root, with one serialized coordinator and one database per root. The implementation (SYN-018, SYN-019) is `Daemon` in `syncr-engine`: a `RootSession` per registered root (`Roots`, a paths-only registry under the user's configuration directory) composed of `LocalSync` (watcher-driven capture) and `RemoteSync` (a cheap change-token probe of the commit namespace every 5 s and a full enumeration every 60 s with jitter, or a long-poll wait where the provider offers one; exponential backoff to 10 minutes while the provider is unavailable; an immediate poll on demand), serialized by one lock per root; and a control channel on a Unix-domain socket in that directory, restricted to the owner by the directory's permissions, speaking one request line and a reply ending with an empty line (`status`, `status-json`, `pause`, `resume`, `sync`, `stop`, `ping`). The CLI controls that daemon through the owner-restricted Unix-domain socket (ADR-020); named pipes are not implemented. See the [SYN-004 topology record](probes/SYN-004.md) for the Windows inherited-ACL assumption and platform validation limits. Place the H2 database, locks, ciphertext spool and reconstruction area outside the synchronized tree; reject overlapping roots and repository/state directories inside a watched root.

Registering a folder with the daemon creates one registration; removing it, or adding it again, ends that registration. The daemon MUST NOT start a session for a registration that is no longer in force or once it is stopping, and MUST make that check in one step with starting the session's workers. An open that finds itself superseded MUST close its workspace without publishing, so that the folder can be added again.

Once a removal is acknowledged, no work of the removed registration can start: local capture, remote polling, a peer replication turn, backend delivery, a retry or a manual operation, including one that was already queued. Before acknowledging, a removal waits for work that is in progress and publishes the edits the watcher has already signalled, unless the folder is paused. Work that has not finished after ten seconds is cut between two objects; a publication cut this way stays in the outbox and spool and resumes if the folder is hosted again. A single storage request that outlives a further ten seconds is not waited for. If it was already writing the commit root, that one publication can still complete; nothing follows it. A removal does not wait for an open in progress or a passphrase prompt. Stopping the daemon ends each session by the same rule and keeps the registrations.

### Pause

While a folder is paused the daemon MUST NOT start automatic work for it: publication, polling, a download, an application to the folder, or backend delivery. That holds for every trigger: the watcher and its quiet period, the periodic scan, the poll, a peer replication turn and the publication that follows it, a retry, closing the folder on shutdown or removal, a change of repository, and opening it again. Each automatic worker MUST check the pause while it holds the root's lock, before each of these steps.

A step that has started when the pause arrives finishes: a publication is completed, an application pass is completed, and a peer turn ends after its bounded work. `pause` does not wait for it. The steps behind it do not start.

These go on while a folder is paused:

- The watcher collects signals, and status reports them as pending.
- Peers stay connected and can fetch what this device has already published; their status requests are answered.
- Work a person asks for runs: `sync`, `peer sync`, `repair`, `verify`, a restore, a conflict resolution. An explicit sync publishes, receives and delivers once, and the folder stays paused. A sync of all folders includes the paused ones. `syncr sync --watch` is automatic work, and refuses a paused folder.

An indefinite pause lasts until it is lifted. A timed pause stores an absolute UTC deadline and expires even across restarts. A missing or malformed deadline in an existing marker keeps automatic work paused. It is the file `.syncr/paused`, so it survives a daemon restart, a removal followed by adding the folder again, and a switch to a re-created repository, which leaves local edits unpublished until the resume. `resume` scans the folder and polls at once. That scan finds every edit made since the pause, including those made while no daemon was running, and publishes the resulting state once: a file created and deleted meanwhile leaves no trace.

Use embedded H2 2.6.260 with explicit schema migrations, `SET WRITE_DELAY 0`, and `CHECKPOINT SYNC` after JDBC commit before acknowledging durable work or advancing the incarnation marker. In this pinned MVStore implementation, zero write delay writes committed changes but does not itself call `FileChannel.force(true)`; explicit checkpoint sync does. The [SYN-004 database comparison](probes/DATABASE.md) records source evidence, flush tests, both-engine crash results and migration behavior. If sync fails after commit, the outcome is uncertain and the state handle MUST be closed and reopened; rollback cannot undo the already committed transaction. Process termination leaves the OS cache alive, so it does not demonstrate hardware power-loss survival. HSQLDB remains probe-only; no local schema or remote format change accompanies the stronger acknowledgment boundary.

Keep database transactions short and exclude network operations. Do not interrupt a thread while it performs embedded database I/O; H2 warns that interruption can close storage handles. Cancel work cooperatively between transactions instead. [H2 features](https://h2database.com/html/features.html)

## Conceptual schema

Names below describe responsibilities; exact DDL and indexes are an M1 deliverable.

| Table | Essential state |
|---|---|
| `repository` | Repository ID, local root, provider configuration reference, immutable format and block size, schema version. |
| `device` | Device/actor identity, counter allocation state, enrollment information and recovery epoch. |
| `path_entry` | Canonical relative path, original spelling, kind, observed size/mtime, scan generation and observation fingerprint. |
| `version` | Immutable version ID, path, operation/tombstone, content digest, logical length and local publication state. |
| `version_clock` | Version ID, actor ID and counter; unique coordinate per actor/version. |
| `version_parent` | Child and exact parent version IDs; validated ancestry required for supersession. |
| `path_head` | Current version IDs not superseded by vector order plus parent proof; supports multiple concurrent heads. |
| `version_object` | Ordered object references and reconstruction information for a version. |
| `local_materialization` | Path, version last applied locally, expected digest and metadata, plus current dirty observation. |
| `object_cache` | Object ID, expected length/digest, spool location and verification/availability state. |
| `outbox` | Durable publication jobs, frozen object set, dependencies, retry state and confirmed outcomes. |
| `inbox` | Discovered commit/object IDs, validation state, unresolved dependencies and merge progress. |
| `apply_journal` | Destination, expected predecessor, staged replacement, operation and recovery phase. |
| `remote_cursor` | Provider cursor/page progress and completed reconciliation checkpoint. |
| `conflict` | Conflicting heads, user-visible materializations and resolution state. |
| `collision` | Repository path whose own name the volume gives to a sibling, the generated name it has instead, and a rename in progress. |
| `scan_run` | Scan generation, traversed coverage, inaccessible paths and completion status. |

Index paths, unresolved jobs, object references and version/actor coordinates. Enforce unique version IDs and discovered object IDs. Keep credentials in a dedicated store. The database contains sensitive plaintext metadata covered by the security design.

## Observed, applied and published are different

A local file can contain an unpublished edit while an older version is the last materialized repository state. Record these separately. A successful scan does not mean an edit was uploaded; a discovered remote version does not mean it was applied; a successful object upload does not mean its commit was published.

Version-one causality is path based. Each local edit derives its clock from the version context actually observed for that path, following the protocol's increment rules. Merely discovering an unapplied remote edit MUST NOT cause a local edit to claim it has incorporated that edit. Preserve concurrent versions and require an explicit resolution version to name and join conflicting parents. Vector dominance alone cannot remove a head: retain exact ancestry so an actor editing a different conflict copy does not accidentally resolve its earlier sibling. Receiving a remote version does not itself increment the local actor coordinate.

Rename is delete plus create in the MVP. Stable file identity and first-class rename detection are later work. Canonicalization, case collisions and unsupported names follow the protocol's portability policy; never silently collapse distinct remote paths.

## Capture and publish

1. Queue a dirty path from a watcher or scan. Coalesce repeated signals with bounded delay.
2. Read a stable candidate into local staging, hash it, and compare observations before and after reading. Retry files that change during capture. A quiet period is a heuristic, not proof of application-level consistency.
3. In one transaction, allocate the version clock, record the local version and queue publication. Preserve any previous durable pending edit until its replacement is safely represented.
4. Freeze encrypted object bytes in the durable spool before the corresponding network write. Record object dependencies and job progress transactionally; a retried object name always uses the same bytes. Objects are sealed and written to the spool one at a time as the files are read, after step 3 has reserved the sequence, so a publication costs one object of memory whatever its size. The manifests are recorded once every object is on disk, and the spool's index, whose presence is what makes it complete, is written last; a restart before that discards the partial spool and releases the reservation: nothing was sent, so the next publication takes the same sequence. The incarnation marker is lowered before the database is, so an interruption between the two cannot look like a restored copy.
5. Upload referenced objects, then publish the commit according to the protocol. Mark the version published only after the commit outcome is confirmed.

Crashes between preparation stages leave resumable jobs or identifiable unreferenced staging files. Counter allocation and version recording MUST NOT diverge. Serialize operations per path; bounded worker pools allow independent paths to progress.

## Discover, reconcile and apply

Persist discovered work and cursor progress together so a crash cannot advance past forgotten records. Validate format limits, authentication, membership and dependencies before merging version heads. Corrupt records remain quarantined with diagnostics. Do not download and apply partial file contents.

Reconstruct an accepted version into a temporary file on the destination filesystem, verify its digest and record an apply intent. Immediately before replacement, check that the destination still matches the expected local predecessor. If it changed, capture the local edit and route through conflict handling.

Apply with the strongest available filesystem replacement operation; journal the selected strategy. A database transaction cannot make a filesystem rename atomic with its own commit. After replacement, record the materialized version and finish the journal. Startup examines unfinished intents and actual destination digests to finish or retry safely. Deletion also checks its expected predecessor; local modifications cannot be discarded merely because a remote tombstone arrived.

The applier (SYN-015) implements this as PLANNED, STAGED, CHECKED, REPLACING, MATERIALIZED journal rows: bytes are rebuilt and verified under `.syncr/stage`, the destination is hashed and compared with the applied predecessor, and the applied and observed state are recorded together. Once the REPLACING row is durable, the destination is renamed to `.syncr/preimages/<journal id>.displaced`. For a replacement, its file key (where the platform has one), size and full-precision modification time are compared with those read before and after the last hash. If they are equal, the staged file takes the name at once and the displaced file is hashed afterwards, so the path is absent only between two renames. If they differ, and for a deletion, the displaced file is hashed first. Verified predecessor bytes become `.syncr/preimages/<digest>`; when a file of that name holds other bytes, a numbered name is used and both stay. Other bytes are a local edit that landed after the last check: found before the install, it goes back to its path and the row ends LOCAL_CHANGED. Found after the install, which takes an edit that kept the size and modification time, it is filed in `.syncr/preimages` under its own digest with a note that names it and says it is not published; the path holds the remote version and is recorded as such. Installing and putting back never overwrite: when another file has taken the name, that file stays and a displaced edit is filed in `.syncr/preimages` under its own digest, with a note that names it. A restart, and every scan that precedes a publication, settles displaced files first. That includes paths an ignore rule has covered since: their file goes back, and nothing further is applied to them while the rule stands. A destination that no longer matches is LOCAL_CHANGED: it is left alone, and the next publication captures the local edit as a sibling of the remote version. A remote tombstone removes a file only when it still holds the applied bytes, and a directory only when it is empty.

Which local name a path gets is planned for the whole folder before anything is installed (NS-03). Whether two names are one entry is asked of the volume itself, by creating and removing an entry under `.syncr`; a restore asks in the destination, or in the nearest existing directory above it, and its preview does the same and leaves nothing behind. Paths that have to give their name up are renamed first, then versions are installed, then generated names that are no longer needed are given back. The generated names come from the repository paths alone, so replacing the content of a file never renames it or its sibling. Each rename is recorded in `collision` before and after it happens, and the generated name on disk decides which side of it a crash left, so an interrupted rename is never read as a deletion. Displaced files are settled at the name their path has on disk. A scan is translated to repository paths through that table before it is compared with the applied state. A local file that takes the name of a path kept under its collision name is reported and not captured until it is renamed. Exclusion asks about the repository path, so a rule for a path covers its generated name too; an excluded file is not renamed, and a sibling that needs its name waits, reported.

**Stable-file limits.** The path is absent between the two renames of a replacement, and for the length of a hash when the file changed visibly after the last check, so an application can find it missing for that long. An application that keeps the file open and writes through that handle after the displaced file was verified writes into the preimage: the bytes stay in `.syncr/preimages`, but they are not published as a version, and the name of that preimage no longer matches its content. An existing name is refused atomically through a hard link. On a filesystem without hard links the fallback is a rename that refuses an existing name: Windows does so in one step, POSIX systems leave a short gap between the check and the rename in which a file created at that name would be overwritten. Applications that hold files open continuously (databases, mailboxes) are outside the stable-file model; quiesce or export them (PROTOCOL.md section 7).

Suppress watcher feedback by matching expected applied content and metadata. Do not ignore all events for a time window, which could hide a user edit immediately after a download.

## Ignore rules

A `.syncrignore` file at the root, in the gitignore dialect (SYN-007, NS-12): one pattern per line; blank lines and `#` comments are skipped; `*` matches within a segment, `**` across segments, `?` one character, `[abc]` a class; a pattern without `/` matches a name at any depth, a leading `/` anchors it to the root, a `/` elsewhere makes it root-relative; a trailing `/` matches directories only; `!pattern` re-includes and the last matching rule wins. Every top-level entry whose name starts with `.syncr` is always excluded: the state directory, a copy of it moved aside by `repo rebuild --force`, and the ignore file itself. A path is excluded when a rule covers it or a directory above it; an excluded directory is not entered, so a negated rule below it re-includes nothing. The ignore file is not synchronized: a rule governs the device it is written on. Per-directory ignore files are deferred.

Excluded paths are never inventoried and never produce tombstones (NS-12). A path that becomes excluded after it was tracked keeps its applied version in the database and stays published, whether its local copy is kept, edited or deleted while the rule is active; a tracked directory is not published as deleted while an excluded path inside it stays published. Incoming versions and deletions of an excluded path are indexed but not applied: the implementation MUST NOT write, remove or copy anything at that path, and MUST NOT record the incoming version as applied. An apply interrupted before the rule was added does not finish on that path. When no rule covers the path any more, it continues from the version last applied here: an unchanged copy takes the current version, a copy edited meanwhile is published as a sibling of any remote change (a conflict, never an overwrite), and a copy deleted meanwhile is then an observed deletion, itself a sibling of any remote change. For a directory-only rule and a path no longer on disk, the kind it was last known as decides.

A folder and a filesystem repository MUST NOT contain one another (ADR-087). Setup refuses it. For a folder that already contains its own repository, the scanner, the watcher and the applier MUST treat the repository's directory as an excluded path that no rule can re-include.

A new root created by `init` or `connect` starts with a `.syncrignore` holding documented defaults: `.git/`, `.hg/`, `.svn/`; `.DS_Store`, `Thumbs.db`, `desktop.ini`, `.idea/`, `.vscode/`; `node_modules/`, `build/`, `target/`, `dist/`, `.gradle/`, `.venv/`, `venv/`, `__pycache__/`. Each rule carries its reason in a comment, an existing file is never overwritten, and `daemon add` on a folder that is already a root leaves its rules alone and only reports what they come to. The rules are directory-only where the name could also be a file, so `build.gradle.kts` and `.gitignore` are kept.

## Watching and reconciliation

Use recursive `WatchService` registration, including newly created directories, with a scanner as the source of filesystem observations. Java explicitly allows event overflow, platform-specific timing and modification notifications before writers finish. Trigger reconciliation on overflow, invalid keys and startup; run periodic complete scans even when watching appears healthy. [Java WatchService](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/nio/file/WatchService.html)

The watcher (SYN-017) is `Watcher` in `syncr-filesystem`: recursive registration that skips the state directory and ignored directories, a new directory registered and its subtree marked (files created before registration produce no events), an overflow or invalidated key marking the affected subtree, and registration failure dropping the whole root to scan-only mode with the reason in its status. Signals land in `DirtyPaths`, which coalesces them: a path is captured once quiet for 500 ms, or after 5 s of continuous change. `LocalSync` in `syncr-engine` turns a batch into a publication (a stat-only scan of the tree; the scanner stays the source of truth), scans every 5 minutes anyway (every 30 s in scan-only mode) and rehashes everything once a day; a file whose size or mtime moved between the scan and the capture is reported as unstable and retried after the next quiet period. A publication that the storage refused, or that it could not be reached for, is tried again after 5 s, then after twice as long each time, up to the scan interval. It MUST NOT be retried earlier than the delay the provider asked for, up to one day, unless another local edit is captured, a remote poll succeeds again after failing, or a person asks for a sync. `syncr sync --watch` runs it in the foreground.

Recursive registration costs one watch per directory. Linux bounds that per user through `fs.inotify.max_user_watches` and `max_user_instances`, so a large tree can fail to register partway; the daemon MUST detect registration failure, report it in status and fall back to scan-only mode for that root rather than silently watching a subset. The macOS implementation reports directory-level events, which reinforces the scan-based design. [inotify(7)](https://man7.org/linux/man-pages/man7/inotify.7.html)

Only a successfully completed scan of the relevant accessible scope can establish absence. The scanner (SYN-007) reports every subtree it could not enter as an inaccessible scope, and the reconciler classifies a previously tracked path under such a scope, or any path when the root is missing, as undetermined rather than deleted. A root that cannot be listed, that fails while it is being listed, or that is gone or replaced when the walk ends blocks the whole scan: nothing is captured from it. A directory whose listing stops early is an inaccessible scope, whatever it had already returned. A failure under a name that maps to no repository path cannot be attributed to a scope, so it leaves every missing path undetermined for that pass. While any scope is inaccessible, the publisher captures what it could read, publishes no tombstone at all, and names each scope in the outcome of the publication. A tracked path that is now a symlink or a special file, or whose name now collides, is present rather than absent: neither it nor anything below it is published as deleted. Symlinks are reported and never followed; names that fail NS-01, NS-05 or NS-06 are reported with the rule they break; sibling names that collapse to one canonical form are all excluded (NS-02). `syncr inspect <folder>` shows the result. Permission errors, unmounted roots and interrupted enumeration MUST NOT generate deletion storms. Root disappearance pauses deletion inference. Separate metadata comparison from configurable deeper content verification because size and mtime alone cannot prove unchanged bytes. Exclusions require a documented policy and never masquerade as user deletions.

Remote discovery runs independently on a configurable interval with jitter and backoff; provider notifications can wake it earlier. CLI status reports dirty files, pending uploads, pending downloads, conflicts, blocked paths and last successful reconciliation.

## Recovery acceptance

Test process termination at each capture, spool, upload, commit and apply transition, then restart with the same data. Verify no accepted edit disappears and no clock that was sent is reused. A restored or cloned database requires the identity recovery procedure; it cannot silently resume a stale actor counter. The mechanism (SYN-006) is an `incarnation.marker` file written beside the database after every committed reservation, fsynced and renamed atomically: on open, a database whose counter is below the marker's floor, or with no marker at all, is refused until the operator opens it in recovery mode, which retires the old actor and allocates a fresh one. A lost database can rebuild published state from the repository and recovery material, while unpublished local edits require surviving local files or staging. The rebuild (SYN-026) is `syncr repo rebuild <folder> --kit <file>`: the kit, written by `syncr repo kit`, is the folder's configuration (repository id and backend parameters, no secret); with the passphrase and, for remote backends, the credentials file, a fresh actor rejoins, the latest checkpoint is adopted and the tail of commits indexed, local files that already hold the presented version are recorded as applied (nothing re-uploaded), missing ones are installed, and files that differ are left in place and published as siblings on the next sync. Checkpoints themselves are written by `syncr repo checkpoint` and by the daemon once it has indexed 50 commits more than the best checkpoint on the store. A device retired through `syncr repo retire` (SYN-027) is refused when it opens its folder and takes the same path without a kit, `syncr repo rebuild <folder> --force`: the folder's own configuration is the kit, the old state is moved aside, and a fresh actor joins.

Run cross-platform tests for overflow, concurrent writers, case-only changes, inaccessible directories, disk exhaustion, zero-byte files and large files. Recovery MUST preserve uncertain local content and explain pending work before the daemon resumes normal convergence.

## SYN-031 local trust and recovery state

The owner-protected `.syncr/epoch.anchor` records the highest observed membership epoch, the hash of the last accepted bootstrap, and an observed recreation target. Opening a root refuses an older epoch or a different bootstrap within the accepted epoch, including when the passphrase was reused. Epoch probing/key-chain reconstruction are limited to 1,024 epochs. A new or pre-SYN-031 root establishes its first anchor on successful unlock; this does not prove freshness for a newly enrolled client or a lost/rolled-back copy of all local state.

Before a rotation publishes either control object, `.syncr/pending-rotation/` stores both exact encrypted objects and a completion manifest with lengths, hashes, repository and epoch. Reopening the root under its state lock resumes an interrupted pair from those same bytes before unlocking the latest bootstrap. Failed/conflicting readback preserves the bundle and refuses progress; preserve this directory for recovery. The completion manifest is removed only after both objects are read back exactly and the epoch floor is recorded. No passphrase or plaintext epoch key is stored in this bundle.

Private files are created with owner-only protection, file-forced and atomically replaced; parent directory entries are forced on POSIX filesystems. Where replacing a file can be refused because somebody else holds a handle to it — Windows, where a scanner or an indexer opens what it has just seen written — the replace is retried briefly before the refusal is reported, and the original refusal is what a caller finally sees (ADR-068). On POSIX nothing is retried: a rename over an open file is not refused there, so an AccessDeniedException means what it says. Actual power-loss durability still depends on filesystem/device behavior; these tests cover logical failures and process recovery. Automatic physical remote deletion is disabled under the current membership/listing contract (see [SYN-031](security/SYN-031.md)).

The registry, daemon settings and per-root configuration use the same staged replacement as other private files. A stable sibling `.lock` file serializes configuration writers across processes. Writers replay registry additions and removals against the latest registry, and reject stale edits to daemon settings or a peer's backend attachment. An interrupted writer leaves the previous or new complete properties file at its published name. Readers ignore staging files. After an error, reload the published file before retrying, since a directory flush can fail after replacement. A filesystem unable to perform atomic replacement reports an error without a truncate-in-place fallback.

## V0.92 inventory, directory reads and idle replication

The metadata-only scanner inventories names, sizes and attributes without opening user
file streams. It leaves fingerprints absent. Folder setup, rebuild preview and
`inspect --no-hash` use this mode. Publication requires fingerprints.

`ScanResult.Inventory` classifies each tracked path as present, excluded, undetermined
or absent. The reconciler and publisher share the deletion decision. An incomplete
scan defers deletion, a namespace obstruction protects the affected subtree and an
excluded tracked child protects its missing ancestors. Only a confirmed absence can
produce a tombstone. Peer repair checks the observed paths against the same states.
Apply, restore and restore preview use `DestinationPlan` for naming, with the checks
for intervening writes still performed at installation.

Local schema 10 adds a generated directory key to existing versions and indexes that
key and the apply journal state. Opening an older store first creates the migration
backup. Allow space for the backup, table rebuild and indexes. An older client cannot
open the upgraded database. Listing a directory
uses one read snapshot and four set-based queries for clocks, parents, versions and
materializations. Only histories of direct children are assembled. Deep histories
inside the requested directory still cost more.

Local schema 11 stores the key that signs the folder's history (FORMAT.md section 8). An
older store that already holds a device identity is refused without being changed, because
that identity cannot sign. [Supported compatibility](DISTRIBUTION.md#supported-compatibility)
says how to set the folder up again.

Peer links on the same open workspace share a one-minute verification window.
After a completed application, each idle turn checks the current projection in one
read-only query. A changed revision, missing baseline, pending path or unfinished
journal forces another pass. A watcher invalidates applied status before debounce.
A turn after expiry scans content again, even if an event was missed. Reopening the
workspace also discards the window. Only reconciliation can acknowledge application
after verifying that the revision still matches.

### Local measurements

Linux x86-64, JDK 25.0.5.1, H2 2.6.260, file-backed store, 1 GiB Java heap.
List `bench/` with 100 direct children, each with a materialization and one to five
versions in rotation. Add the unrelated paths below `bench/sub/` with one version
and clock per path. Warm up with six listings after each expansion, then time 15
calls to `StateReader.directory`. Allocation is the calling thread's byte delta
reported by ThreadMXBean, divided by 15. Statement counts follow the four SELECTs
in the listing implementation.

| Total paths | Queries per listing | Median ms | Mean allocated bytes |
| ---: | ---: | ---: | ---: |
| 100 | 4 | 24.54 | 1,185,701 |
| 10,000 | 4 | 17.49 | 1,163,762 |
| 100,000 | 4 | 15.81 | 1,092,875 |

The runs used one JVM in increasing size order. Warm-up and host load can affect
latency. These samples do not imply that larger stores are faster.

### Registration lifetime

A registration object identifies one generation of a canonical folder. Startup and retry check it before opening the workspace and again before activating a prepared session. Replacing or removing the registration invalidates any earlier opener. A superseded opener releases its workspace without flushing the watcher. The per-folder gate excludes a second workspace while an old session drains.

Each session owns one admission state shared by local capture, remote discovery and peer replication. An opening session becomes active or paused at activation according to the persisted marker. A paused session allows explicit work and continues serving its retained history. Each automatic step checks admission under its coordinator, so an admitted step can finish while a subsequent step waits for resume. Removing a session or shutting down moves it to stopping before the daemon drains it. New manual calls and waiting workers cannot enter. Only the closing owner can flush already signalled edits while unpaused and within the existing drain policy. Once removed, the session cannot resume or change a later generation's pause marker.

For the idle case, initialize a peer workspace, publish a 32 MiB file and call
`PeerReplicator.apply()` once to warm up. Record JFR `jdk.FileRead` with threshold
zero, filtered to that file. Three further calls returned zero file-read events
and zero bytes. Repeating three turns with two replicators sharing the same workspace
(six calls) also read zero bytes. This measures JVM reads, not physical I/O or network
traffic. Each idle call takes the single projection query described above. The
`PeerProgressTest.idleLinksShareOneRepairUntilInvalidationOrDeadline` regression
checks that the durable scan generation stays unchanged across both links and
advances on invalidation and expiry.
