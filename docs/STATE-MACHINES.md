# State machines and namespace rules

Status: M0 design record for SYN-002. It makes the durable state machines that [PROTOCOL.md](PROTOCOL.md) describes in prose explicit enough to implement and to crash-test, and it numbers the namespace rules so tests can cite them. The causal rules of sections 3 and 4 are already executable in `syncr-model`; nothing here changes them.

Every machine below has one property in common: **each state is durable, and every transition has a defined recovery when the process dies between the state change and the side effect it stands for.** A restart reads the state, not the wall clock, and finishes or reverses the pending side effect.

> The key words **MUST**, **MUST NOT**, **SHOULD**, **SHOULD NOT** and **MAY** in this
> document are to be interpreted as described in BCP 14
> ([RFC 2119](https://datatracker.ietf.org/doc/html/rfc2119),
> [RFC 8174](https://datatracker.ietf.org/doc/html/rfc8174)) when, and only when, they
> appear in all capitals. They bind an implementation; the same words in lowercase are
> ordinary prose and carry no requirement.

## 1. Publication

One instance per outbox job. A job carries one logical commit for one actor incarnation.

One capture can need several jobs, because a commit holds one operation per path and an edited
conflict copy is an operation on the path it stands for. The first job carries every other
change, with the path's own edit or deletion; the further edits follow, one job after the other,
once the previous one is PUBLISHED. Only the job in progress is recorded. After a restart the
edits that had not been reserved are still on disk: the run that finishes the interrupted job
looks for edited copies of the paths in it and, when there are some, captures again and finds
them with the same parents.

This is the provider-backed publication machine. Planned P2P uses the separate
[local publication machine in P2P.md](P2P.md#5-local-publication-and-retention-boundary):
LOCAL_COMMITTED is durable before peer delivery, and frozen committed ciphertext stays in
the retained store. An offline peer cannot keep the actor's next capture behind UPLOADING.

```mermaid
stateDiagram-v2
    [*] --> CAPTURED: scan snapshot with input fingerprints and materialized parents
    CAPTURED --> RESERVED: reserve author sequence + intent in one DB transaction
    CAPTURED --> ABANDONED: snapshot unstable or superseded by a newer capture
    RESERVED --> READY: complete ciphertext objects frozen in the durable spool
    RESERVED --> [*]: encoding failed (nothing was sent, the sequence is reserved again)
    READY --> UPLOADING: first object PUT issued
    UPLOADING --> UPLOADING: object confirmed, receipt stored
    UPLOADING --> VERIFIED: every dependency confirmed or read back byte-exact
    UPLOADING --> UPLOADING: ambiguous PUT → readback, identical bytes retried
    VERIFIED --> PUBLISHING: commit root PUT issued
    PUBLISHING --> PUBLISHED: root confirmed or read back; local transaction marks completion
    PUBLISHING --> QUARANTINED: root key holds different bytes
    UPLOADING --> QUARANTINED: object key holds different bytes
    PUBLISHED --> [*]
    ABANDONED --> [*]
```

| State | Durable evidence | Recovery on restart |
| --- | --- | --- |
| CAPTURED | Snapshot rows with fingerprints | Re-verify fingerprints; if the files changed, abandon and recapture |
| RESERVED | Sequence and intent row committed together | Rebuild ciphertext from the snapshot; if the snapshot inputs are gone, drop the row and hand the sequence back. An edited conflict copy then stands for its source version again, so the next capture finds the edit |
| READY | Spool files with recorded digests | Verify spool digests; corrupt spool means back to RESERVED |
| UPLOADING | Receipts per object | Objects without a receipt are re-PUT with identical bytes; an ambiguous receipt is resolved by readback |
| VERIFIED | Dependency verification row | Proceed to PUBLISHING |
| PUBLISHING | Root PUT intent row | Read the root key back; identical bytes means PUBLISHED, absence means re-PUT, different bytes means QUARANTINED |
| PUBLISHED | Completion row; spool released | Nothing |
| QUARANTINED | Diagnostic row with the conflicting key | Operator action; never overwrite |

Invariants: at most one job per actor is between RESERVED and PUBLISHED, so the author chain has one open link. Data objects of later jobs MAY reach READY and UPLOADING while an earlier job is PUBLISHING; only the root PUT is serial. No state ever re-encrypts changed plaintext under an object identity already used.

## 2. Local application

Two nested machines: one per discovered commit, one per path the commit touches.

```mermaid
stateDiagram-v2
    state "Commit" as C {
        [*] --> DISCOVERED: id persisted together with the cursor advance
        DISCOVERED --> FETCHED: root object read and authenticated
        DISCOVERED --> INVALID: authentication, bounds or chain check failed
        FETCHED --> PENDING_DEPENDENCIES: predecessors or pages missing, or bytes damaged
        PENDING_DEPENDENCIES --> FETCHED: dependency arrived
        FETCHED --> INDEXED: versions recorded, heads recomputed (syncr-model)
        INDEXED --> [*]
        INVALID --> [*]
    }
    state "Path apply" as P {
        [*] --> PLANNED: target version chosen from projection, plan row written
        PLANNED --> STAGED: bytes reconstructed and digest-verified in the staging area
        STAGED --> CHECKED: destination still matches the expected predecessor
        STAGED --> LOCAL_CHANGED: destination differs from the expected predecessor
        LOCAL_CHANGED --> PLANNED: local edit captured as a branch, projection recomputed
        CHECKED --> REPLACING: journal row written, nothing moved yet
        REPLACING --> MATERIALIZED: replacement done, displaced bytes verified and retained, mapping and journal committed
        REPLACING --> LOCAL_CHANGED: displaced bytes differ, or another file took the name
        MATERIALIZED --> [*]
    }
```

| State | Recovery on restart |
| --- | --- |
| DISCOVERED | Fetch again; a cursor that advanced past it does not matter because the id is persisted |
| PENDING_DEPENDENCIES | Stay queued with a visible reason; never infer deletion; re-enumerate periodically |
| INDEXED | Recompute heads as needed. On a hybrid root, retry any indexed commit absent from the retained catalog before offering it to peers. |
| PLANNED, STAGED | Re-verify staging digest; missing or corrupt staging means back to PLANNED |
| CHECKED | Recheck the destination; it might have changed while the process was down |
| REPLACING | First settle displaced content (`.syncr/preimages/<journal id>.displaced`): put it back when the path is free, otherwise file it as a preimage. This MUST happen before a scan reads the absent path as a deletion. Then inspect the destination: expected new digest means finish the journal, old digest means retry the replacement, anything else means LOCAL_CHANGED with the destination left alone |
| MATERIALIZED | Nothing |

A failed download leaves a single PLANNED installation for the target. Recovery retries
it once per pass. The ordinary pass can still materialize conflict copies, but cannot
open a second installation on that path. Recovery discards duplicate PLANNED rows
from older clients and superseded PLANNED targets before fetching bytes. Later phases
MUST still settle any displacement and inspect the destination.

Invariants: no partial or unauthenticated bytes are ever exposed on the user path. A tombstone applies through the same PLANNED to MATERIALIZED path, with "replacement" meaning removal only after CHECKED passes. From REPLACING on, whatever stands at the destination MUST be renamed aside and verified there before the row leaves REPLACING, and a file MUST NOT be installed or put back over a name that has been taken in the meantime. Displaced bytes that are not the expected predecessor stay recoverable, and the row ends LOCAL_CHANGED. A replacement takes the name before that verification when the displaced file has the identity, size and modification time last verified. If the bytes differ nevertheless, the edit is kept as a preimage and reported in a note, and the row ends MATERIALIZED, since the path holds the remote version. Watcher events caused by REPLACING are matched by expected content and metadata, not suppressed by a timer.

## 3. Device restoration and identity

One instance per root on a device.

```mermaid
stateDiagram-v2
    [*] --> FRESH: no local state
    FRESH --> ENROLLED: descriptor and fingerprint verified from a trusted channel
    ENROLLED --> BOOTSTRAPPED: anchor or checkpoint validated, remaining log replayed
    BOOTSTRAPPED --> RESCUE: local files that match no known version captured as branches
    RESCUE --> ACTIVE: new incarnation allocated, first publication allowed
    ACTIVE --> ACTIVE: normal operation
    ACTIVE --> SUSPECT: database rolled back, cloned or restored (independent marker disagrees)
    SUSPECT --> RESCUE: old incarnation retired locally; unpublished outbox kept as evidence
    ACTIVE --> RETIRED: membership epoch excludes this device
    RETIRED --> FRESH: rebootstrap required; local files preserved for RESCUE
```

| State | Recovery on restart |
| --- | --- |
| ENROLLED, BOOTSTRAPPED | Resume replay from the last validated anchor; replay is idempotent |
| RESCUE | Re-scan; captured branches are ordinary local versions awaiting publication |
| ACTIVE | Compare the durable incarnation marker with the independently protected copy; mismatch means SUSPECT |
| SUSPECT | Never publish under the old incarnation; a fresh one is mandatory |
| RETIRED | Refuse publication under the old epoch; old-epoch records from this device are quarantined by peers |

Invariants: an actor incarnation is never reused after a rollback, and `LocalAuthor` sequences only grow. Restoring an old database never republishes its outbox blindly; the outbox becomes evidence to reconcile in RESCUE.

## 4. Deletion

Deletion has a logical half, which the MVP ships, and a physical half. SYN-031 disables physical reclamation: the current SPI cannot prove a complete writer roster or quiescence. The physical transitions below describe the intended future protocol and are not executable release behavior.

```mermaid
stateDiagram-v2
    [*] --> OBSERVED_ABSENT: complete scan of an accessible scope finds a materialized path missing
    OBSERVED_ABSENT --> TOMBSTONE_PUBLISHED: local delete captured and published as a version
    TOMBSTONE_PUBLISHED --> RETAINED: content objects stay; history and conflicts keep referencing them
    RETAINED --> RETAINED: MVP end state
    RETAINED --> RECLAIM_CANDIDATE: M7 quiescence barrier acknowledged by every active writer, retired writers fenced by epoch
    RECLAIM_CANDIDATE --> RECLAIMED: mark-and-sweep audit proves nothing reachable references the object
    RETAINED --> RECREATED: repository re-created from current heads (SYN-035), old namespace retired after all clients switched
```

Rules: an absence seen by an incomplete scan, an inaccessible root, a failed listing or a missing remote object is never an entry to this machine, and neither is a path held on disk by something the scanner reports but does not inventory (NS-02, NS-07). Only OBSERVED_ABSENT from a complete scan starts it, and only a published tombstone version carries deletion to other clients. RECLAIM_CANDIDATE is reached through the intent and acknowledgment records of SYN-028 (every member acknowledged, retired writers fenced by the epoch of SYN-027); RECREATED needs no online collection.

A directory created again after a materialized deletion descends from the tombstone group, even when it contains no files. The successor is a directory version. A directory replacing a live file is a different case under NS-04.

## 5. Namespace rules

Numbered so that tests and issues can cite them. They refine PROTOCOL.md section 4.

| Rule | Statement | Test shape |
| --- | --- | --- |
| NS-01 | A canonical path is UTF-8 in NFC, `/`-separated, relative, without empty, `.` or `..` segments, without a trailing separator, backslash or NUL. `RepositoryPath` refuses the shapes that could never be canonical; the scanner performs the normalization. | Reject table, normalize table |
| NS-02 | Two local names that collapse to one canonical form are quarantined together and reported; neither is published until the user resolves it. | Two files, NFC and NFD spelling, on a case-sensitive filesystem |
| NS-03 | Two remote paths that collide on a case-insensitive filesystem are both preserved: the first repository path in byte order keeps its name, every other materializes as `name.syncr-collision-<suffix>`, with a suffix derived from its repository path, and is reported. Neither depends on the versions, so an edit renames nothing. | Two remote creates differing only in case, applied on such a filesystem; the same two as directories, and names that only meet after case folding and normalization |
| NS-04 | A file and a directory version at the same path are both preserved; the stable-ordered one occupies the path, the other is quarantined and reported as a directory conflict. | Concurrent file create and directory create |
| NS-05 | Names a platform cannot represent (Windows reserved names, trailing dot or space, `:` and friends) are never renamed silently; they are quarantined with a diagnostic naming the rule. | Remote `CON` and `a.` applied on Windows |
| NS-06 | A path longer than the platform limit is quarantined, not truncated. | Path over 260 code units on Windows |
| NS-07 | Symlinks are neither followed nor synchronized in v1; they are reported, and the scanner never leaves the root through one. | Link to `/etc` inside the root |
| NS-08 | Removing a directory publishes tombstones for the descendants actually observed; a concurrent new descendant survives and keeps its parent effectively present, with a reported directory conflict. | Delete `dir/` while a peer adds `dir/new.txt` |
| NS-09 | Rename is delete plus create in one commit; content references MAY be reused by the device that uploaded them. Inode identity is never used as file identity. | Rename with an unchanged digest reuses objects |
| NS-10 | Generated artifact names (`.syncr-conflict-<version-id>`, `.syncr-collision-<suffix>`) are never canonical repository paths. The database maps each conflict copy to its source version and each collision name to its path; editing one creates a successor of that source, in a commit of its own when the path has another operation in the same publication, and moving it to an ordinary path is an explicit user operation. | Watcher sees an artifact; no new canonical path appears |
| NS-11 | Original display spelling is kept as encrypted metadata where the canonical form differs from it. | NFD name round-trips its spelling |
| NS-12 | Excluded paths (ignore rules, state directories) never produce tombstones, and incoming versions of them are neither applied nor recorded as applied. | Add an ignore rule, with or without deleting the file; no deletion is published. Remove it; the devices converge |

The NS-03 mapping is a function of the presented repository paths and of what the target volume does with names. It depends neither on the versions at those paths nor on what is already on disk, so a restore preview, the restore and every applying device give the same names, and an edit never renames a file. Siblings that the volume joins MUST be ordered by the UTF-8 bytes of their canonical repository path, compared as unsigned values, which is the same order in every locale: `Note.txt` comes before `note.txt`. The first keeps its name. The suffix of every other is the first 16 lowercase hexadecimal digits of the SHA-256 of its whole repository path in UTF-8. The rule covers every component of a path: a directory that loses its name is renamed as a whole and what is below it follows, so directories are never merged. Adding or deleting a sibling can change who holds the short name: a new `NOTE.txt` takes it from `Note.txt`, which gets it back when `NOTE.txt` is deleted; the generated name of a path is always the same one. When a generated name cannot be created, because it is too long or taken by another path, a restore MUST fail before it writes anything, and an apply MUST leave that path out, keep it reported and publish no deletion for it. A path MUST NOT be installed, replaced or removed through a local entry of another spelling.

A name is generated only when its suffix is the one derived from the path it stands for, in the same directory. A user's own name that merely contains `.syncr-collision-` is an ordinary path and MUST be synchronized. A name with a matching suffix that is not in use, such as one left over from a copy of the folder, is reported and not captured.

For NS-10 a conflict name ends with `.syncr-conflict-` followed by a canonical 26-character lowercase base32 version identifier after a nonempty filename. A marker alone reserves nothing. The open mapping at that exact path identifies the source, including while a newly edited copy awaits its next rename. Without a matching mapping the client reports the reserved name and leaves it out of publication.

A file under its collision name is its repository path, not a copy of it: an edit is an ordinary successor at that path. As for every generated artifact, removing it is not a deletion of the path, and the next apply installs it again. To delete such a path, delete or rename the sibling that holds the name first; the path then gets its own name back. Entries below a renamed directory are ordinary files, and deleting one is an ordinary deletion.

Rules NS-02 to NS-07 belong to SYN-007 and SYN-015; NS-08 to NS-10 to SYN-014; NS-11 and NS-12 to SYN-007.

## 6. P2P publication, receipt and identity (SYN-044)

The [P2P contract](P2P.md) defines additional state, not aliases for the provider machine:

- **Local publication:** RESERVED → FROZEN → LOCAL_COMMITTED, or release of an incomplete
  reservation, whose sequence the next publication takes. Immutable committed bytes remain retained;
  no remote acknowledgment holds open this local author-chain transition.
- **Inbound receipt:** DISCOVERED → OBJECT_RETAINED/PENDING_DEPENDENCIES → COMMIT_RETAINED.
  The complete receipt requires the retained transitive closure, followed independently
  by existing causal indexing and journaled application. Proven invalidity is quarantined;
  missing data remains pending. Already indexed checkpoint coverage can exist without the
  retained history bytes and MUST report that distinction. Receipt never authorizes physical deletion.
- **Hybrid forwarding:** the difference between indexed commit hashes and advertised
  retained roots is durable retry work. It counts as pending peer delivery even after
  local application succeeds. Each full poll retries in author order, requiring the
  indexed root hash, verified objects and retained ancestors. A missing cross-actor
  parent delays the child until a later poll. Hybrid folders index the commits themselves
  and not the checkpoints that cover them, which hold no hash for each commit.
- **Peer session:** pinned mutual TLS → grant/actor checks → matching OPEN plus current-epoch
  AUTH → active exchange. Failed identity/proof is denial. A valid but outdated grant is
  restricted to encrypted epoch-control retrieval and MUST reconnect after trusted unlock.
- **Continuity:** ordinary restart retains device key, actor, storage generation and
  progress. A storage rebuild/rollback invalidates receipt assumptions and changes storage
  generation; actor continuity still follows section 3, with explicit peer grant approval
  for a new actor. A TLS key is not evidence that an old writer can safely resume.

[P2P.md sections 5–6](P2P.md#5-local-publication-and-retention-boundary) specify the durable
evidence and restart action for each boundary. Its section 9 traces initial sync, successive
offline edits, lost receipts, blocked application and disk failure. Application completion
is scoped to a selected projection and can become pending after a new edit; it is not a
permanent monotonic claim about the contents of a changing folder. These machines preserve
the causal rules in sections 2–5 and require the SYN-045–049 implementation evidence.

## 7. Relay admission and tunnel machine (SYN-051)

The relay machine is transport state, not repository state. It never aliases a peer's
durable publication, receipt or application states.

| State | Entry condition | Allowed transition |
| --- | --- | --- |
| NEW | New outer TLS channel with the pinned relay | Valid REGISTER → REGISTERED; invalid input → REJECTED |
| REGISTERED | Credential, issuer signature, device certificate/proof and limits pass | One matching BIND → BOUND; expiry/disconnect/CLOSE → CLOSED |
| BOUND | One-use channel token consumed on the same connection | Reciprocal BOUND channel → READY_SENT; mismatch/duplicate/expiry → CLOSED |
| READY_SENT | Exactly two reciprocal channels matched; routeGeneration allocated | Both READY writes complete → STREAMING; write/disconnect failure → CLOSED |
| STREAMING | Raw bytes are copied in both directions with bounded buffers | EOF, idle/lifetime/resource/error → CLOSED |
| CLOSED | No route or token remains usable | Terminal; a client MUST register again |
| REJECTED | Admission or state validation failed | Terminal; no token or route is retained |

REGISTERED and BOUND metadata is ephemeral and connection-bound. A relay restart moves
every pending or streaming route to CLOSED and cannot recover payloads. A READY route is
not a durable acknowledgment: PeerSession and PeerReplicator still decide authorization,
retention, receipt and application. The state-machine vectors and exact fields are in
[RELAY.md](RELAY.md).
