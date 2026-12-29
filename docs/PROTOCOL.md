# Synchronization and repository protocol

Design for [the roadmap](../ROADMAP.md). The M0 decisions recorded in [DECISIONS.md](DECISIONS.md), [FORMAT.md](FORMAT.md) and the [SYN-004 evidence record](probes/SYN-004.md) are the current implementation contract; format and cryptographic compatibility remain subject to the later freeze and review gates.

> The key words **MUST**, **MUST NOT**, **SHOULD**, **SHOULD NOT** and **MAY** in this
> document are to be interpreted as described in BCP 14
> ([RFC 2119](https://datatracker.ietf.org/doc/html/rfc2119),
> [RFC 8174](https://datatracker.ietf.org/doc/html/rfc8174)) when, and only when, they
> appear in all capitals. They bind an implementation; the same words in lowercase are
> ordinary prose and carry no requirement.

## 1. System and failure model

Every client has a local folder, a durable H2 database, and credentials for a repository. The repository stores objects but executes no application logic. Clients can be offline, crash, observe changes in different orders and race on the same path. The provider can expose partial uploads, stale listings, duplicates, corruption or maliciously selected history.

Convergence requires an eventual period of connectivity, fair retries, retrievable completed objects, and discoverability of all committed records. A provider that permanently hides an update can prevent convergence. Authentication MUST detect invalid bytes; it cannot force the provider to disclose missing bytes.

The core protocol requires paginated enumeration, streaming read, and writes to practically unique opaque keys. Delete is optional and unused for ordinary synchronization. No shared mutable HEAD, compare-and-swap, remote clock, distributed lock or atomic rename is required. Initialization allocates a fresh random repository subnamespace; clients connect to that exact namespace and fingerprint. See [the SPI](STORAGE-PLUGINS.md).

The planned direct-peer mode uses a retained local repository on each enrolled device in
place of a shared provider. [P2P.md](P2P.md), the SYN-044 contract, specifies its device
authorization, separate transport, local publication and asynchronous delivery boundaries.
It preserves the format and causal/application rules below; it is not yet a shipped mode.

## 2. Three kinds of state MUST remain distinct

1. **Observed local state:** what a scanner currently sees, including modifications that are not yet snapshotted or published.
2. **Materialized versions:** the exact logical version represented by bytes at each local path or tracked conflict artifact, and the vector from which a user’s next edit descends.
3. **Repository knowledge:** authenticated commits/versions indexed locally, maximal siblings and discovery/history progress. Knowing a remote version exists does not mean the local application edited its contents.

An incoming update can be indexed while download is pending. A local edit during that interval MUST branch from the old materialized version. Merging repository knowledge into that edit’s vector would incorrectly declare the unseen contents superseded.

## 3. Identity, counters and vectors

Each installation/root writer creates an Ed25519 key pair and takes the hash of its public key as **actor incarnation ID**. It signs every commit and control record with that key, and a reader refuses a record its actor did not sign ([FORMAT.md](FORMAT.md) section 8). A single local coordinator owns that incarnation and reserves monotonically increasing commit sequence numbers in a durable database transaction. A fresh incarnation, with a fresh key, is required after a clone or rollback of local state unless monotonic continuity is proved using independently protected state. Gaps are allowed; sequence values are never reused for different events.

A path version contains at least:

```text
versionId: opaque stable ID
path: canonical repository-relative path, encrypted on remote
kind: FILE | DIRECTORY | TOMBSTONE
dot: (actorIncarnationId, durableCommitSequence)
vector: { actorIncarnationId -> nonnegative counter }
parents: exact version IDs whose state this operation supersedes
contentManifest: authenticated reference, absent for tombstones/directories
attributes: supported file metadata, encrypted on remote
```

There is at most one final operation per canonical path in a commit. A path and its conflict copies edited before the same publication are several operations on that path: they MUST go into successive commits, each with its own sequence, and none of them is a parent of another. Its vector starts from the materialized parent, or the componentwise join of parents explicitly resolved by the user, and sets the author component to the new durable sequence. The author sequence exceeds every prior local reservation and any valid known self component. Repository progress for unrelated paths is not copied into the file vector. Operation identity is `(canonicalPath, actorIncarnationId, commitSequence)`: different paths in one commit legitimately share a dot. Different contents for the same operation identity, malformed vectors, overflow or conflicting author-commit history are rejected/quarantined. Exact parent ancestry is authoritative for supersession, as described below.

For vectors A and B, absent components equal zero:

```text
A <= B  iff for every actor d, A[d] <= B[d]
A < B   iff A <= B and A != B
A || B  iff neither A <= B nor B <= A
join(A, B)[d] = max(A[d], B[d])
```

On each path, retain all heads not superseded by validated transitive parent ancestry. Superseding A with B requires both `A < B` and proof that A is a named parent or ancestor of a named parent of B. Vector incomparability proves concurrency; vector dominance alone is only a filter and never permission to discard a version. Comparable clocks without the parent proof remain separate siblings. Missing parent history stays pending and cannot justify pruning. Duplicate identical records are idempotent. Equal vectors attached to different logical contents on the same path are an inconsistency, not an arbitrary tie to resolve. Version comparison never depends on wall-clock timestamps. Vector-time approaches and explicit causal context are grounded in the original [file synchronization research](https://publications.csail.mit.edu/lcs/pubs/pdf/MIT-LCS-TM-650.pdf); this vector-plus-parent model is a syncr proposal, not a claim to implement that paper's algorithm.

### Worked conflict

Both clients start from an empty path history. A writes `notes.txt` with vector `{A:1}`; B independently writes it with `{B:1}`. Neither dominates the other. Every client MUST retain both content versions.

If A explicitly resolves those two siblings, it names both as parents, joins them and publishes `{A:2,B:1}` (assuming its next reserved sequence is 2). This version supersedes both with a parent proof. If A merely edits its own visible `{A:1}` copy, `{A:2}` still conflicts with `{B:1}`. Seeing B’s commit in an index or selecting A’s copy for display is not a resolution event.

The parent proof also prevents a subtler branch-switch bug. B creates `{B:1}`; A edits it to `{A:1,B:1}` while B edits it to `{B:2}`. Those versions conflict. If A then edits B's artifact only, its new vector `{A:2,B:2}` numerically dominates both siblings, but its only parent is B's `{B:2}` version. A's earlier `{A:1,B:1}` sibling therefore remains unresolved. The M3 model MUST retain it. M0 MAY evaluate dotted contexts as an alternative encoding, but MUST NOT flatten away this distinction. Parent history or validated checkpoint ancestry summaries MUST remain available for every pruning decision.

## 4. Conflict policy and namespace semantics

| Situation | Required result |
| --- | --- |
| Sequential edit after applied version | Replace the dominated head; retain history |
| Concurrent edit/edit or same-path create/create | Retain all heads without a superseding parent proof and their bytes |
| Concurrent edit/delete | Keep the content version at the normal path and keep the tombstone as a conflicting version, both recoverable |
| Delete after observing an edit | Tombstone dominates that edit; content remains available in retained history |
| Delete then recreate after applying tombstone | New version descends from tombstone; an offline unobserved edit can still conflict |
| Different paths changed concurrently | Both changes apply independently |
| Equal bytes and attributes, concurrent vectors | Present as one head with no new publication, whatever the parents; the next edit at that path names every member as a parent, which supersedes them all. Concurrent tombstones present as one absence the same way |
| File/directory or incompatible path collision | Preserve both logical versions; quarantine unrepresentable projection and report it |

Choose the normal-path presentation deterministically: a content head always wins over a tombstone, and among content heads a stable ordering of version IDs decides. Use the same ordering for deterministic names such as `name.syncr-conflict-<version-id>`. Escape/collision-check generated names against user files, path limits and reserved names. Keep a database mapping from every generated artifact to its source version. A generated conflict copy does not become a new canonical repository path merely because a watcher sees it. Editing it creates a successor to its source version, and to the versions that present as that same state, unless another file in the folder (the normal path or another copy) shows that state too: the edit then supersedes its source alone, because the other file was not the one edited. Moving it to an ordinary user path is an explicit normal file operation. Deleting a generated artifact MUST NOT implicitly discard the unresolved logical sibling; resolve/discard commands record that intent.

The first version is **path based**. Rename/move is delete plus create in one logical commit; content references MAY be reused when the same device uploaded them. Do not infer stable identity from filesystem inode alone. Optimized rename tracking, rename/edit and rename/rename semantics require a later design with stable entity IDs and independently versioned path bindings.

Track empty directories. Directory removal expands to tombstones for the descendants actually observed; it is not a wildcard deletion of unknown future children. A concurrent new descendant survives and can keep an effective parent directory present, with a reported directory conflict. Remote commit application can be logically atomic in H2 while a multi-file filesystem update is journaled and resumable, not instantaneously atomic.

Define a canonical Unicode repository path in M0 (proposed UTF-8 with NFC normalization, `/` separators, no absolute paths or `..`). Detect distinct local names that collapse under canonicalization, and reject/quarantine collisions rather than silently merging them. Preserve original display spelling as encrypted metadata where possible. Non-UTF-8 Unix names, reserved Windows names and unsupported metadata need explicit diagnostics and a documented support policy. Symlinks are not followed in the MVP; reject or report them without traversing outside the root. ACLs, extended attributes, hard links and sparse layout are future portability features; ordinary bytes and documented basic attributes are the v1 contract.

## 5. Constant-size encrypted objects

The default is **B = 1,048,576 bytes (1 MiB)**, chosen from the cost model (ADR-007) and fixed for the life of a repository; [FORMAT.md](FORMAT.md) is the normative layout. B denotes the full persisted object size, including envelope, nonce/salt fields, AEAD tag and padding, not merely the plaintext chunk size.

```text
one wire object = fixed public envelope + AEAD ciphertext + authentication tag
decrypted body = fixed private header + logical payload + padding
payload capacity P = B - all fixed envelope/private-header/tag overhead
```

Regular file data is divided at fixed P-byte offsets. The last segment is padded inside authenticated encryption; encrypted length fields allow exact reconstruction. Empty files use a zero-chunk manifest. A manifest includes true file size, an integrity digest inside encryption, ordered object IDs, expected ciphertext hashes, and payload lengths. Large manifests and changesets use authenticated paginated trees with bounded fanout/depth. The final commit is one B-byte root record pointing to that tree.

All persisted syncr files, including manifests, commit roots, checkpoints, membership records and the bootstrap object, occupy B bytes. The bootstrap has a bounded public parameter area and an authenticated wrapped secret/descriptor area; its public fields are a deliberate exception to confidentiality, not to constant size. Provider-managed sidecar metadata and in-flight partial objects are outside the format; incomplete uploads are never valid persisted protocol objects.

Accepted layout (FORMAT.md and ADR-019):

```text
<random-repository-id>/meta/bootstrap                             # B bytes
<random-repository-id>/objects/<random-prefix>/<random-id>         # B bytes each
<random-repository-id>/commits/<actor-incarnation>/<seq div 1000>/<seq>  # B bytes each, seq padded to 20 digits
```

Data object identifiers are unrelated to user path or plaintext hash. They look random to the storage; members can tell which device uploaded an object (FORMAT.md section 4). Commit paths expose actor incarnations, sequence numbers and buckets, so they disclose writer count and per-writer publication progress in addition to traffic timing. The accepted bucket layout permits bounded recent-bucket enumeration per known actor, but does not by itself make discovery independent of history: new actors, sequence gaps and delayed old entries require broader enumeration. The current engine probes change tokens every 5 s and fully enumerates every 60 s by default (with jitter), or uses longpoll when available; a changed token also triggers full enumeration. Tokens are hints, never proof of completeness. Checkpoints reduce commit-root GETs for a fresh client but the current client still lists the commit namespace. [COST-MODEL.md](COST-MODEL.md) separates these implemented costs from a possible recent-bucket optimization and includes each provider family. Padding hides exact lengths within an object, not total repository size or traffic. See [the security model](SECURITY.md).

A data object carries either one P-byte segment of a large file or several small logical segments packed together; each packed member is addressed by object ID, offset and length inside the authenticated manifest. Packing is part of the M0 format decision (SYN-003) and the M2 implementation (SYN-010), because retrofitting it would change what manifests reference. Even so, a small update still needs a data object, one or more manifest/changeset pages and a commit root; measure both storage amplification and API cost. Changed middle segments can reuse unchanged authenticated references from the latest version of the file that the same device published. A writer MUST NOT reference an object that another device uploaded, so that no device depends on what only another one can account for, and a reader refuses a commit that does; inserting a byte near the start shifts fixed boundaries and might reupload most of the file. Content-defined chunking and global plaintext-addressed deduplication are outside the baseline.

## 6. Commit records and immutable publication

An encrypted authenticated commit describes repository ID, format/feature version, author incarnation, sequence, previous-author-commit ID and ciphertext hash, parent/dependency roots, changeset root, and optional display timestamp. All file paths, vectors and user timestamps live inside encryption. Hash-linking author history detects altered or missing predecessors relative to known anchors; it does not impose a total order on all authors.

The sequence below describes provider-backed publication. In planned P2P mode,
[P2P.md section 5](P2P.md#5-local-publication-and-retention-boundary) completes publication
against the retained local store before any peer acknowledgment. Multiple locally committed
versions can await delivery; only an unfinished local publication serializes that actor's
next capture. Each successor links the last locally committed root, with the same frozen
object identities and materialized-parent rules.

1. Scan and take a bounded, stable best-effort snapshot. Record input fingerprints and exact materialized parents.
2. Reserve the author sequence and durable outbox intent transactionally. Serialize a deterministic logical record, then create and persist its complete encrypted objects to durable staging. Mark `READY` only once bytes and references are durable.
3. Upload data objects and metadata pages using unique keys. Store receipts/progress. An ambiguous result triggers readback and exact expected hash/size verification before further action; retries reuse frozen bytes and keys.
4. Verify referenced dependencies are complete according to the adapter’s documented durable-write/readback contract. Baseline conservative behavior uses exact readback when the provider has no meaningful integrity receipt. This does not guarantee future availability against a malicious provider.
5. Upload the immutable commit root last. It is the discoverable publication marker. If its response is lost, verify that exact object; do not allocate a second logical operation.
6. Mark local publication complete transactionally. Allow only one unresolved publishing commit per actor so its author chain stays unambiguous; this serializes commit-root publication only, and data objects and metadata pages of queued commits keep uploading meanwhile. A publication interrupted before its objects were frozen was never sent, so the next one takes its sequence. Readers still accept a missing sequence: the hash link is authoritative for predecessor continuity.

A crashed upload can leave unreferenced ciphertext. Keep it harmless until safe maintenance. A remote key containing different bytes is not overwritten as routine recovery: quarantine the collision/inconsistency and report it. No retry re-encrypts modified plaintext under an already-used object identity.

## 7. Discovery, ingestion and local application

"Ping the repository" means discover and compare committed records, not just test connectivity. The current daemon checks a cheap change hint every 5 seconds and fully enumerates the complete commit namespace every 60 seconds with jitter; a changed hint triggers an immediate full pass. Providers with a long-poll capability can wait for a change signal, but still run reconciliation enumeration. Persist listing/cursor discovery independently from commit validation so an incomplete commit remains in a durable retry queue even after its discovery cursor advances. These are implementation defaults and scheduling targets, not a visibility deadline.

For each unknown commit:

1. Fetch the exact B-byte record; authenticate, check repository/format identity, bounds, and author chain.
2. Queue missing predecessors and metadata pages. Missing data is `PENDING_DEPENDENCIES`, and so is an object whose bytes differ from the hash the commit names, since the commit is sound and a repaired copy completes it; invalid data is a visible integrity error. Neither causes a filesystem deletion.
3. Index authenticated logical versions and compute heads using vector order plus exact parent proofs. A discovery high-water mark MUST NOT skip unresolved author-chain gaps; indexed versions are still separate from applied bytes.
4. Download only required materialization content, stage on the destination filesystem, verify every object and reconstructed file, and record an apply plan.
5. Recheck the destination against the expected local state. If it changed, capture that local edit as another branch. Move the destination aside, install the new file if there is one, and verify the displaced bytes before the change is recorded as final, through a recoverable sequence that never overwrites a file that has appeared at the name. Displaced bytes that differ from the expected state are a local edit and MUST stay recoverable, whatever preimages exist already.
6. Commit the new materialized-version mapping and journal completion. Watcher events caused by the apply are recognized by content/provenance, not discarded using only a timer.

Discovery reports what it could not index: every known commit that is waiting or refused, with its author and reason, and whether the storage answered at all. A commit refused by an earlier pass stays in that report. A commit fenced out by a retirement does not appear, because every member leaves it out. For a peer, a commit is known once the peer has listed it; a peer that is offline is not a gap.

A restore of the whole repository MUST NOT present an older state as the latest one. When that report is not empty it MUST stop before writing, in a preview too, and name what is missing. It MAY restore the indexed state when the user asks for an incomplete restore explicitly, and then its report MUST name the last commit included from each author and everything left out. Restoring a selected version of a path depends only on the commit that carries the version, so later gaps do not affect it.

There is no portable transaction spanning H2 and an application’s open file handles. Before/after attributes and even repeated hashes cannot guarantee an application-consistent snapshot during arbitrary writes. Preserve preimages, detect changed backups during recovery and retry unstable reads; document residual races for continuously written files. A consistent database snapshot requires the application itself to quiesce or export its database, or to use supported snapshot integration. M3 MUST test the actual OS behavior and avoid claiming unconditional no-loss semantics outside the supported stable-file model.

## 8. History, tombstones, checkpoints and reclamation

MVP retains commits, tombstones, data objects and vector components. Ordinary logical deletion never deletes remote object data. Restoring historical content creates a new version against the current observed path heads, with explicit conflict selection, instead of rewriting history.

Every device writes checkpoints of its own history, numbered without gaps: the record of each version it published, up to one of its commits (FORMAT.md section 8). One is due after 50 commits of that device. A checkpoint stands in for the commits it covers, for a device that has indexed nothing yet and for one that comes back when those commits are no longer on the storage. It is signed by the author it describes, so nobody else's word is needed for a history. A reader checks it against everything it already knows of that author and refuses it as a whole when anything differs. A version in a checkpoint can have no content any more; it is then history, never a deletion. Hybrid and direct folders write checkpoints as well, and read the commits themselves.

Repository re-creation is the export and migration path (SYN-035, `syncr repo recreate`): a fresh repository is created beneath the same provider location (a new random namespace, a new identifier, its own bootstrap under a new passphrase, epoch 1) and every retained version of every path is exported into it as commits of an exporter actor, parents, attributes, conflicts and tombstones included (`--heads-only` keeps the presented heads alone), every data object re-read and re-uploaded, which is how the wire size and the keys change. The old repository then carries a RECREATED pointer (FORMAT.md section 8): members read it on their next poll, stop publishing there, and switch (`syncr repo switch`), joining the new repository under a fresh actor, adopting the local files that already hold the presented versions, publishing what they had not, and acknowledging in the old repository. `syncr repo recreate --finish` refuses automatic removal of the old namespace after SYN-031: observed acknowledgments do not prove a complete roster. With a new passphrase a retired device cannot join the new repository, but the old namespace and recovery material MUST remain until a separately justified decommissioning procedure is available.

SYN-031 disables automatic physical deletion under the current SPI. The existing INTENT/ACK format remains readable and planning can identify candidates, but weak listings cannot prove that all actors and all publications have been observed. A client can upload objects before its first visible commit, so even acknowledgments from every known actor do not establish quiescence. `syncr repo gc --delete`, its `--grace-only` variant, and old-namespace removal refuse without deleting objects. Re-enabling deletion requires an authoritative enrollment roster and a fenced publication barrier, with adversarial tests for omitted clients and concurrent publication. A grace period is not that proof. Collector mark reports incomplete checkpoint/commit reachability rather than treating unreadable roots as absent.

A long timeout alone does not prove a writer is gone. Membership epochs (SYN-027) make retirement explicit: `syncr repo retire` moves the repository to the next epoch under an independently random epoch root and a new passphrase, writes a MEMBERSHIP record (FORMAT.md section 8) sealed under the new keys that fixes, per retired actor, the last commit accepted, and replaces the bootstrap. Every member marks a retired actor's later commits invalid and refuses checkpoints that cover them. A disconnected client cannot learn a retirement immediately; it refreshes membership before every publication and on every poll (one listing of the `membership` namespace, included in the change probe) and stops publishing once the store is ahead of its keys, so a client running this protocol never publishes under a superseded epoch knowingly; what it published under the old keys before noticing stays accepted because its actor is not fenced. A retired device is refused when it opens its folder with the new passphrase and joins again under a fresh incarnation with `syncr repo rebuild --force`, which keeps its unsynced files as siblings. Remote credentials and previously learned keys have separate revocation limits described in [SECURITY.md](SECURITY.md). The quiescence barrier for physical deletion builds on these records; online concurrent GC and vector-component pruning remain deferred until their safety can be demonstrated.

## 9. Versioning and initial limits

M0 MUST set bounds for actor count, vector entries, path length, files per commit, dependency depth, object count per manifest, parser memory and retry queues. Use sparse vectors with retained retired entries initially; arbitrary unbounded maps from hostile input are unacceptable. Unknown mandatory features or unsupported major formats stop writes safely. Local schema migrations and remote format evolution are independent; upgrades MUST NOT silently alter B or rewrite a repository in place.

The durable state machines behind sections 6 to 8 and the numbered namespace rules behind section 4 are in [STATE-MACHINES.md](STATE-MACHINES.md); `syncr-model` is the executable form of sections 3 and 4. Acceptance tests and release gates are in [TEST-STRATEGY.md](TEST-STRATEGY.md).

## 10. Direct peer delivery contract (SYN-044)

[P2P.md](P2P.md) closes the initial LAN/VPN design choices for
SYN-042: explicit device pins and actor-bound
repository grants, TLS 1.3 mutual authentication, current-epoch proof, bounded paged
discovery/object transfer, retained local publication and recovery. The administration API
and local control channel remain separate from the network peer listener.

Locally recorded, durably retained by a peer, indexed, and applied for a particular
filesystem projection are distinct facts. A peer's complete-commit receipt covers required
retained bytes; an inventory cursor, highest actor sequence or indexed checkpoint does not.
Epoch/key changes revalidate access, receiver storage loss resets possession assumptions,
and missing dependencies never cause deletion. The key that authenticates a device to its peers
is not the key that signs its history; each folder has its own signing key.

P2P physical GC and automatic old-namespace removal remain refused under the SYN-031
restriction. The worked traces and ownership matrix in P2P.md hand off implementation to
SYN-045–049. The same folder using P2P and persistent SSH/SFTP storage is the separate
SYN-050 follow-up: preserve one repository,
one root actor per device and byte-identical history, with independent destination receipts.

## 11. Self-hosted relay admission and tunnel contract (SYN-051)

[RELAY.md](RELAY.md) defines the live relay boundary for
SYN-043. The relay admits two reciprocal,
operator-authorized device channels for one repository and pair, then copies the existing
peer TLS byte stream between them. It is not a repository, a membership authority, an
administration endpoint or an arbitrary TCP proxy.

Relay credentials are operator-signed routing permits containing relay, issuer, pair,
repository and device identifiers plus short validity and revocation fields. Each client
also proves possession of its existing device key. These permits authorize a request to
reach the rendezvous; only the inner pinned PeerSession OPEN/AUTH proves repository access,
current epoch possession and peer authorization. The relay never receives the epoch root,
repository passphrase, object plaintext, filenames or inner peer proof.

The control exchange is a separate relay-major-1 schema with REGISTER, REGISTERED, BIND,
READY, REJECT and CLOSE. A one-time connection-bound channel token and a fresh route
generation prevent a stale registration from attaching to a newer route. Exactly two
reciprocal BOUND channels can reach READY. Before READY, only bounded control frames are
allowed; after READY, the relay carries opaque bytes with lossless backpressure and no
payload parsing.

Route identifiers are transport metadata only and never enter PeerProof, commit records,
object envelopes or durable progress. Direct and relayed paths therefore share the existing
object IDs, ciphertext, causal history, conflict behavior and receipt boundaries. A relay
restart closes the live path; clients reconnect and reconcile from retained local state.
The relay's observable IP, device, pair, repository, timing and traffic-volume metadata is
documented in [RELAY.md](RELAY.md) and does not become a promise of payload privacy.
