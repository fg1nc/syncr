# Direct peer synchronization contract

Status: implementation contract for SYN-044,
2026-09-15. This specifies the initial SYN-042
delivery. Authenticated transport, local retention and resumable engine replication are
implemented by SYN-045 through SYN-047; CLI/daemon integration remains SYN-048. The
implementation packages and required evidence are listed in section 11.

This document is normative for the new peer transport and retained local repository.
[P2P-LOCAL-STORAGE.md](P2P-LOCAL-STORAGE.md) records the SYN-046 local implementation,
engine APIs, recovery boundaries and filesystem support limits.
[SYN-047 implementation evidence](probes/SYN-047.md) records the replication API and tests.
[FORMAT.md](FORMAT.md) remains normative for persisted encrypted bytes;
[PROTOCOL.md](PROTOCOL.md) sections 2–8 remain authoritative for causality and file
application. In P2P mode, section 5 below replaces the provider-dependent publication
completion boundary, not the object format or causal rules. Existing backend-only
behavior is unchanged.

The direct route is complemented by the live relay contract in [RELAY.md](RELAY.md).
The relay's REGISTER/BIND control exchange ends before this document's pinned peer TLS
handshake begins; READY exposes only a raw byte path. A relayed PeerSession therefore has
the same HELLO, OPEN, AUTH, grant, epoch, object and progress semantics as a direct one.

> The key words **MUST**, **MUST NOT**, **SHOULD**, **SHOULD NOT** and **MAY** in this
> document are to be interpreted as described in BCP 14
> ([RFC 2119](https://datatracker.ietf.org/doc/html/rfc2119),
> [RFC 8174](https://datatracker.ietf.org/doc/html/rfc8174)) when, and only when, they
> appear in all capitals. They bind an implementation; the same words in lowercase are
> ordinary prose and carry no requirement.

## 1. Scope and invariants

Two explicitly enrolled devices synchronize one repository through a direct connection
over LAN or an existing VPN. Each root has one local coordinator and a retained encrypted
repository on its own disk. Local capture continues with the other device offline;
delivery needs an overlapping online period. Watching is best effort: this preserves
successive **captured** versions, not every intermediate write an application makes.

- One repository identity, wire size B, set of object keys, ciphertext and author history
  spans both devices. Receiving or forwarding an event never creates a new author event.
- Device authentication, root authorization, repository-key possession and actor history
  are separate checks. Passing one never substitutes for another.
- A committed local version survives a normal process restart without a reachable peer.
  Peer receipt and filesystem application are separate durable facts.
- Missing objects, inventory entries or acknowledgments never mean file deletion.
  Only authenticated tombstones with the existing causal checks can remove a path.
- P2P retains history and refuses physical garbage collection. Acknowledgment, age,
  checkpoint adoption or device retirement does not authorize eviction.

Discovery, NAT traversal, arbitrary network proxying and multi-peer routing are outside
this phase. A self-hosted live relay is SYN-043.
The same folder using both peers and persistent SSH/SFTP storage is
SYN-050. That work adds a second
destination for the commits this contract already defines; it changes nothing here, because
a backend copy is delivery and not a peer. A live relay still needs both endpoints online; a persistent backend can
provide asynchronous delivery and recovery of the history actually published to it.

## 2. Identity, grants and enrollment

| Identity/state | Meaning and lifetime |
| --- | --- |
| `deviceId` | SHA-256 of the DER SubjectPublicKeyInfo of an installation's Ed25519 TLS key, displayed as all 64 lowercase hex digits. One per OS-user daemon, stored outside watched roots; independent of names, addresses and repository secrets. |
| `actorId` | Existing 16-byte per-root writer incarnation. One coordinator reserves its sequences. Restore/clone/rollback requires a fresh actor unless continuity is independently proved; a device key never supplies that proof. |
| `repoId` | Existing 16-byte repository ID. One hosted root per repoId in a daemon in this phase; configuring a second is refused. The remote peer cannot choose a local path. |
| Peer grant | Owner-approved local mapping `(peer deviceId, repoId) → local root, expected peer actorId, enabled/disabled`. The local root's actor is also bound. Preserve an append-only history of explicitly approved actor bindings when replacing the active actor; retirement uses those associations, never authors inferred from forwarded history. There is no implicit grant to other roots and no wildcard grant. |
| `storeGeneration` | Random 16-byte incarnation of the retained repository and its durable receipt catalog. Survives ordinary restart; changes on rebuild, detected rollback or storage loss. It is not an actor or a membership epoch. |

### Initial setup

1. The first device initializes a repository in its local retained store, creates the
   ordinary B-byte bootstrap and a fresh actor, and records its exact bootstrap hash and
   epoch anchor. Initialization needs no external storage provider. An existing provider
   root cannot silently become P2P in this phase; conversion/mixed routes belong to SYN-050.
2. Through a trusted out-of-band channel, the users exchange both full device fingerprints,
   repoId, B, format major, root actor IDs and explicit addresses. The joining device
   receives the exact current bootstrap key/hash/epoch and any trusted history/checkpoint
   anchors. This enrollment descriptor is bounded to 64 KiB; a larger history anchor set
   uses one exact checkpoint reference, not an unbounded descriptor.
3. Both users explicitly approve the peer fingerprint and repository, and each selects its
   own local folder. An address or a display label is never identity evidence. The joiner
   durably allocates its fresh actor before approval, but cannot publish yet. An unsolicited
   connection cannot create a grant or trigger automatic first-use trust.
4. The approved device MAY fetch only the exact encrypted bootstrap and bounded membership
   control records before proving epoch-key possession. The passphrase/recovery material
   arrives separately through protected local input; it is never a peer message, URL,
   command argument or log entry. Verify the bootstrap against the trusted descriptor
   before treating it as an enrollment root.
5. After unlock, epoch checks and mutual OPEN proof, transfer and validate the approved
   baseline using existing rebuild/checkpoint rules. Preserve pre-existing local files;
   unknown local content is rescued as a branch, never erased to make a blank replica.
   Complete baseline reconciliation before enabling the joiner's first local publication.

A changed peer key or actor requires explicit grant reapproval. Certificate renewal with
the same key preserves the deviceId, provided the certificate still passes the profile
below. Loss of the device key requires new pairing. On storage rebuild the generation
changes and peer possession assumptions are reset; a fresh actor still needs reapproval.
Neither a copied device key nor a copied database makes two concurrent writers safe.

Removing a pairing disables local network access immediately and closes its sessions.
It does not revoke knowledge of repository keys or downloaded content. Repository-wide
retirement also requires the existing key-rotation and actor-fencing process in section 4.

## 3. Transport and session contract

### Channel and framing

Use TLS 1.3 with mandatory mutual certificate authentication and ALPN `syncr-peer/1`.
Both endpoints pin the preapproved device SPKI. Use a single self-signed Ed25519 leaf with
valid dates, a valid self-signature, digital-signature usage and client/server authentication
extended usages. Public CA trust, hostnames and network addresses cannot replace the pin.
Reject expired, wrong-key, unsupported or malformed credentials; never offer a trust-all
fallback. Use maintained TLS/JCA implementations. Disable TLS session resumption and
0-RTT in this first profile so every connection authenticates both devices afresh.

This is a dedicated, opt-in TCP listener bound only to explicitly configured addresses and
port. It shares neither handlers, tokens nor routing with the web administration API or
local CLI control socket. It serves no HTTP administration, shell commands, arbitrary
filesystem paths or network forwarding. No automatic public-interface binding or public
port opening is part of enrollment.

Each TLS application frame is `u32 payloadLength | u8 kind | u64 requestId | payload`,
with unsigned big-endian integers; the length counts only payload bytes. `kind=1` is a
UTF-8 JSON control object and `kind=2` is a raw object-data fragment. Each payload is at
most 65,536 bytes. There are no other kinds or trailing bytes. JSON rejects duplicate keys,
invalid UTF-8, unknown fields/operations and non-integer numeric fields. Nested depth is
at most 8. IDs/hashes use lowercase hex (16/32 bytes); object namespaces/names retain their
existing FORMAT spellings. Actor sequences, catalog offsets and request counters in JSON
are canonical nonnegative decimal strings bounded by signed 64-bit range; no floating-point
rounding is permitted. Zero is reserved for handshake messages. The initiator uses odd
request IDs and the responder even IDs, never reusing an ID within a connection; responses
echo that ID. A single frame writer prevents interleaving bytes from different requests.
HELLO, OPEN and AUTH each occur at most once per direction, in that order, using ID zero.
All other requests, including pre-proof CONTROL_GET, use ordinary nonzero IDs. There are
no unsolicited application notifications in this profile.

The control `op` selects one of the messages below. Field sets are fixed for peer wire
major 1; additions need a negotiated new profile. B-byte objects are streamed in ordered
fragments and remain B bytes on disk; transport framing does not change FORMAT.md.

### OPEN and proof of membership

After TLS, each side sends one `HELLO` (deviceId, fresh 32-byte nonce, supported peer major
range, receive limits). Only major 1 is supported initially; empty overlap closes with
`UNSUPPORTED_VERSION`, with no downgrade to a backend or administration protocol.
HELLO.deviceId MUST equal the hash of the peer's authenticated TLS SPKI; lookup grants by
that verified TLS identity, never by an unchecked JSON claim. Reject zero, negative,
inconsistent or above-ceiling receive limits before expensive work or proof generation.

Each side then sends `OPEN` (repoId, formatMajor, B, current epoch, exact bootstrap SHA-256,
local actorId, storeGeneration, keyState). First check the selected local grant and expected
actor. A locked joiner supplies repoId/B/epoch/hash from its trusted enrollment descriptor
or saved anchor, with its durably allocated actor/generation and `keyState="LOCKED"`.
It does not claim to have unlocked that bootstrap and emits no AUTH. Once both OPEN grant
checks pass, a connection with either side locked or at a different epoch permits only
CONTROL_GET and PING. Unlock/update uses staged encrypted control bytes and protected local
input; close and reconnect afterward rather than changing OPEN on a live connection.

To attempt AUTH, both OPENs MUST say UNLOCKED and agree on repoId, formatMajor, B, epoch and
bootstrap hash. Unknown formats refuse the session. A newer epoch or same-epoch mismatch
takes section 4's restricted control/error path, never an active data session. Each endpoint
MUST locally verify its OPEN bootstrap/hash before sending AUTH.
The two endpoints MUST have different device IDs and different root actor IDs. A copied
identity that makes either equal is refused and requires recovery/re-enrollment, not a
second coordinator sharing the same writer sequence.

For a matching, locally unlocked epoch, derive a dedicated 32-byte HMAC key using the
existing HKDF-SHA-256 construction with zero salt, the **epoch root** as input, and
`ASCII("syncr/p2p/v1/session-auth") || repoId[16] || epoch[u32]` as info. Define
`T = SHA256(L(HELLO_I) || L(HELLO_R) || L(OPEN_I) || L(OPEN_R))`, where I/R mean TLS
initiator/responder and `L(x)` is the exact transmitted JSON payload prefixed with its
u32 byte length. Each side retains these bytes rather than reserializing JSON. Thus T
binds both identities, fresh nonces, actors, store generations, format and negotiated
limits in an unambiguous order.

Each sends `AUTH` with HMAC-SHA-256 over
`ASCII("syncr/p2p/v1/open-proof") || T[32] || role[u8]`, where I=0 and R=1. Only emit/accept
proof after the pin, grant, actor and local epoch checks. Compare MACs in constant time.
Both proofs MUST pass before either endpoint serves history or ordinary objects.
`sessionId = SHA256(ASCII("syncr/p2p/v1/session") || T)` identifies this connection; it is
not a transferable access token. Requests on another connection require a new handshake.
This proof runs inside fully pinned TLS; it is not a replacement for TLS authentication.
No repository encryption key is sent and no persisted object or signature format changes.

### Active messages

| Request | Response and semantics |
| --- | --- |
| `CONTROL_GET(repoId, namespace, name)` | Available only after both OPEN grant checks, including locked enrollment/epoch-mismatched sessions. Exact allowlist: `meta/bootstrap`, `meta/bootstrap.<e>` and `membership/<e>`, with canonical names and epochs 1–1,024 (membership starts at 2). Returns an encrypted object as below or a bounded error. No listing or arbitrary object access before AUTH. Pre-unlock bytes are staging evidence, not authenticated retained objects. |
| `INVENTORY(after, through)` | `INVENTORY_PAGE(storeGeneration, through, entries, next, done)`. First request uses `after="0", through=null`; the response fixes a catalog high-water offset. Entries contain catalog offset, object namespace/name, B and exact root hash. See section 6 for atomic cursor advancement. |
| `GET_OBJECT(namespace, name, expectedHash)` | `OBJECT_BEGIN(namespace, name, B, hash)`, zero or more raw fragments with the same request ID, then `OBJECT_END`. Exactly B bytes MUST arrive. A mismatch, extra byte or early end fails the object; there is no partial-object success. Requests are limited to objects reachable from authorized retained roots/control records, not arbitrary staging files. |
| `STATUS(commits)` | `STATUS_RESULT(storeGeneration, entries)` with at most 128 exact commit references and their retained/indexed/application states and errors. This solicited response is the durable receipt; it MAY include `UNKNOWN`. No unsolicited receipt or receipt-of-receipt exists. Lost responses are recovered by another STATUS or re-inventory. |
| `PING` | `PONG`; liveness only, with no durability or freshness meaning. |

Both sides MAY request on the same authenticated connection; the first phase is pull in
both directions and does not require a second inbound route. No unsolicited object upload
is accepted. A client requests only bounded pending dependencies and stages received bytes
locally. One authenticated connection per `(repoId, peer deviceId)` is active; if both dial,
keep the connection with the lexicographically smaller `(initiator deviceId, initiator
nonce)` and close the other without changing durable work. This order applies between two
connections of the same kind: a direct connection always replaces a relayed one, and a
relayed one never replaces a live direct one. Neither side is a causal leader.

While delivery is pending, request bounded STATUS batches after transfer/discovery progress
and otherwise no more often than once every 5 seconds per root/peer; a complete batch cycle
visits all pending roots without starving older ones. Reconnect triggers inventory and
STATUS reconciliation immediately, subject to the outstanding-request limits.
When configured roots outnumber connection slots, rotate roots fairly between completed
object/page requests. Release an idle slot for a waiting root rather than holding it with
PING forever; resume its durable queues on the next turn. No configured root waits for another
root's whole history to finish before it receives service.

Errors use `ERROR(code, retryable)` with a bounded local diagnostic, no raw secrets or
payload dump. Codes include `NOT_AUTHORIZED`, `KEY_UPDATE_REQUIRED`, `EPOCH_FORK`,
`ROOT_REVIEW_REQUIRED`, `UNSUPPORTED_VERSION`, `INVALID_OBJECT`, `NOT_FOUND`, `RESOURCE_LIMIT`, `DISK_FULL` and
`RETRY_LATER`. Authentication/framing violations close the connection. A recoverable
missing-object error stays pending; proven corruption is quarantined. A response cannot
advance another request or another session's progress.

### Exact control payloads

The following JSON key names and types are the wire-major-1 schema. All listed keys are
required; no other keys are accepted. `Hex16`/`Hex32` are 32/64 lowercase hex characters.
`Dec` is a canonical decimal string from `"0"` through `"9223372036854775807"` (no leading
zero except zero itself). `Int` is a JSON integer, not a quoted number. `Bool` is JSON true
or false. `null` means JSON null, not an omitted field. Operation names are case-sensitive.

- `Limits = {"maxFrameBytes": Int[1024..65536], "maxEntries": Int[1..128],
  "maxRequests": Int[1..8], "maxObjectStreams": Int[1..2]}`;
  maxObjectStreams MUST NOT exceed maxRequests. Before HELLO negotiation the handshake
  payload ceiling is 65,536; subsequent payloads obey the smaller advertised frame limit.
- `Ref = {"namespace": string, "name": string, "B": Int, "hash": Hex32}` with exact
  FORMAT grammar and section 7 limits. STATUS accepts COMMIT references only; inventory
  MAY also return CHECKPOINT references. Current bootstrap/membership discovery uses OPEN
  and CONTROL_GET, not the root inventory.
- `App = {"projectionToken": Hex32, "state": "APPLICATION_PENDING"|"APPLIED",
  "pendingPaths": Dec}`. The token is opaque to the sender and defined in section 6.
- `Entry = {"root": Ref, "state": "UNKNOWN"|"DISCOVERED"|"PENDING_DEPENDENCIES"|
  "RETAINED"|"INDEXED"|"INVALID", "retained": Bool, "indexed": Bool,
  "application": App|null, "error": errorCode|null}`. UNKNOWN/DISCOVERED/PENDING_DEPENDENCIES
  have no complete receipt; RETAINED means retained=true, indexed=false; INDEXED means
  indexed=true with retained independently true or false. Checkpoint-covered history can
  be INDEXED without its retained object closure, so it MUST report retained=false until
  those bytes are present. INVALID can have retained bytes but indexed=false and a nonnull error;
  it never claims successful application. Application is null until indexing succeeds.

| op | Other required keys |
| --- | --- |
| `HELLO` | `deviceId: Hex32`, `nonce: Hex32`, `minMajor: Int[1..65535]`, `maxMajor: Int[minMajor..65535]`, `limits: Limits` |
| `OPEN` | `repoId: Hex16`, `formatMajor: Int` (MUST equal 2), `B: Int`, `epoch: Int[1..1024]`, `bootstrapHash: Hex32`, `actorId: Hex16`, `storeGeneration: Hex16`, `keyState: "LOCKED"\|"UNLOCKED"` |
| `AUTH` | `mac: Hex32` |
| `CONTROL_GET` | `repoId: Hex16`, `namespace: string`, `name: string` |
| `INVENTORY` | `after: Dec`, `through: Dec or null` (null fixes a new snapshot through the current high-water offset) |
| `INVENTORY_PAGE` | `storeGeneration: Hex16`, `through: Dec`, `entries: [{"offset": Dec, "root": Ref}]`, `next: Dec`, `done: Bool` |
| `GET_OBJECT` | `namespace: string`, `name: string`, `expectedHash: Hex32` |
| `OBJECT_BEGIN` | `namespace: string`, `name: string`, `B: Int`, `hash: Hex32` |
| `OBJECT_END` | none; the receiver already counted exactly B raw-fragment bytes |
| `STATUS` | `commits: [Ref]` (1–128 entries, unique exact references) |
| `STATUS_RESULT` | `storeGeneration: Hex16`, `entries: [Entry]` (exactly one per requested Ref, in request order) |
| `PING`, `PONG` | none |
| `ERROR` | `code: errorCode`, `retryable: Bool` |

`errorCode` is one of the codes listed above; bounded diagnostic prose stays local and is
not a wire field. Every response operation is legal only for its matching outstanding
request ID, except ERROR with ID zero during the handshake. OBJECT_BEGIN/END also answer
CONTROL_GET; raw fragments are legal only between that request's BEGIN and END. Receivers
check the requested name/hash, B and accumulated byte count. Zero-byte fragments are refused.
An ERROR ends that request and invalidates its incomplete stream. Section 7 ceilings apply
to the complete encoded payload, not just the number of entries.

For INVENTORY_PAGE, `after <= next <= through`; nonempty entries are strictly ordered,
greater than the requested after and at most through. `next` is the last returned offset
when done=false, which MUST advance; when done=true, next=through. An empty completed
snapshot with after=through is valid. through is constant for a nonnull request snapshot,
and generation MUST equal the peer's authenticated OPEN generation. Invalid/reordered pages
are rejected without cursor advancement; previously discovered exact roots remain safe
to rediscover. Offset overflow requires a new storeGeneration/full re-inventory, never wrap.

## 4. Epoch freshness, retirement and recovery

Keep the existing durable epoch/bootstrap anchor, observed epoch floor and recreation
fence. Validate the current bootstrap and backward MEMBERSHIP chain, bounded to the current
1,024-epoch implementation limit. Envelopes do not identify their sealing epoch, so retained
historical keys remain necessary. Maintain two distinct durable facts: the **observed
epoch floor**, which can fence publication, and the **accepted epoch/bootstrap hash**,
which changes only through verified unlock/control validation. A higher, bounded OPEN
epoch from a pinned, actor-granted peer raises the observed floor and durably records
KEY_UPDATE_REQUIRED before further publication; this refusal survives offline restart.
It does not establish new keys or replace the accepted bootstrap hash. If the refusal
cannot be persisted, stop the root rather than continue publishing. An unverified hint
can therefore deny availability, but cannot authorize new history or choose a new key.

Same-epoch hash disagreement is a durable ROOT_REVIEW_REQUIRED refusal until trusted
comparison, without overwriting the accepted anchor. If both alternatives authenticate,
it is EPOCH_FORK. Preserve evidence; do not discard the refusal just because the peer
disconnects. Fresh proof of the accepted epoch alone cannot lower a previously observed
floor; repair follows the existing trusted epoch-anchor recovery boundary.

- A known newer epoch fences new publication and active peer data sessions until the
  current key is installed. A valid nonretired grant MAY retrieve the encrypted control
  records needed to unlock the new epoch; it receives no plaintext key. Reconnect with a
  fresh OPEN/AUTH after the user supplies the new passphrase through trusted local input.
- Locally verified epoch/grant changes close active sessions and recheck pending work
  before serving another object or acknowledging another commit. Known retired mapped
  actors receive no root/control access, even with a still-pinned device key. A fresh
  claimed actor does not bypass the grant: explicit re-enrollment is required.
- Retirement fences each approved incarnation associated with the retired device in this
  repository, at the existing sequence/hash boundary. Rotate to an independently random
  epoch root and new passphrase and deliver it only to retained users through the existing
  trusted channel. Removing a device grant without this rotation is local disconnection.
- Cumulative actor fences govern the history being transferred. After authenticating the
  current epoch, old-epoch history from nonretired actors remains eligible under FORMAT.md.
  History forwarded by a peer need not have been authored by that peer's mapped actor.
- Two different authentic bootstrap/control records for one epoch are a fork, including
  concurrent offline retirements. Preserve both pieces of evidence, stop the root and
  require explicit recovery; never choose the newest timestamp or overwrite an object.
- P2P repository re-creation/switch is unsupported in this initial profile and its commands
  MUST refuse before writing a pointer or new namespace. Existing backend recreation
  remains unchanged. If a valid recreation fence is already present in restored local
  state, stop this root for explicit recovery; there is no peer pointer-following or
  automatic destination remapping, and CONTROL_GET does not expose `meta/recreated`.

An offline device cannot know about an unseen retirement and can locally record old-epoch
work until it learns the fence. A newly joined/rebuilt client cannot prove global freshness
from one peer, and replacing all trusted local state defeats local anchors. The existing
shared-key trust model remains: an authorized key holder can impersonate history authors;
TLS device identity adds connection authentication, not per-author signatures. A retired
device keeps old plaintext/keys and can retain unobserved commits beyond its fence that the
surviving membership will reject. None of these limits is solved by a delivery acknowledgment.

## 5. Local publication and retention boundary

The local store supplies `installExact(key, B, hash, bytes)`, bounded history/object reads,
and atomic catalog/progress transactions. Distinguish the **object-presence catalog**
(durable exact bytes) from the **advertisable-root inventory** (committed eligible history).
Installing/cataloguing an orphan root is not publishing it. These are required semantics, not a mandate for
a new Java module name. Unlock and local capture use retained bootstrap/control state
without contacting a peer. The existing remote upload spool is temporary and is not itself
proof of a retained repository or power-loss durability.

```mermaid
stateDiagram-v2
    [*] --> RESERVED: stable snapshot and materialized parents; sequence plus intent durable
    RESERVED --> FROZEN: exact objects and references durably staged
    RESERVED --> [*]: incomplete snapshot cannot be finished; the next publication takes its sequence
    FROZEN --> LOCAL_COMMITTED: exact dependencies installed; local catalog transaction durable
    FROZEN --> QUARANTINED: same key has different bytes or frozen bytes are corrupt
    LOCAL_COMMITTED --> LOCAL_COMMITTED: peer offline or transfer retried; next local commit may proceed
```

`RESERVED` records the captured parents, author sequence and intent atomically. There is
at most one unfinished **local** author-chain publication; no peer receipt is part of that
lock. A failed incomplete reservation is released and the next publication takes its sequence.
An already frozen identity is never re-encrypted from changed files; loss/corruption of its
bytes preserves the intent as an integrity error for repair.

Before `LOCAL_COMMITTED`, all newly created and reused dependency bytes MUST be in the
retained store with the expected size/hash. Install the immutable commit root last. Force
complete file writes, durably install their directory entries and commit the catalog,
commit dependency inventory, author-chain anchor and logical local publication state
through the durable database boundary. A local success/status event is emitted only after
all these steps. Only the advertisable-root inventory is exposed; a root file left by a crash
before catalog commit is not automatically advertised as published.

The next local commit links the last **locally committed** author root, even if no peer
has received it. Version parents still come from materialized state, not remote knowledge.
Update the captured local materialized mapping only for the snapshot represented; if the
file changed since capture, preserve the new observation for the next branch/capture.
This work does not make arbitrary continuously written files application-consistent.

| Crash point | Required restart behavior |
| --- | --- |
| Before reservation commit | No claimed durable version; rescan the stable local state. |
| Reserved, without a complete frozen bundle | Resume only from verified snapshot inputs; otherwise release the reservation and capture again under the same sequence, with fresh object identities. |
| Frozen or installed bytes, before catalog commit | Reconcile exact retained/staged bytes with the saved intent; finish the same publication. No resnapshot under those IDs. |
| Catalog committed, before success notification | Report the same LOCAL_COMMITTED event and queue replication; do not mint another event. |
| Catalog claims an object whose bytes are missing/corrupt | Stop successful accounting for affected history and report an integrity error; recover exact bytes where possible, never silently recapture. |

The durability boundary includes short-write loops, file forcing, durable rename/directory
installation and H2's explicit durable flush (currently commit plus CHECKPOINT SYNC).
Unsupported durability/permission operations fail visibly; do not report durable success
based only on a returned socket write or an unforced temporary file. Supported desktop
filesystem behavior needs the implementation tests in SYN-046, including recorded limits
on power-loss guarantees. Owner-only files/ACLs and symlink-safe paths apply to all state.

## 6. Replication, inventory and acknowledgments

### Catalog discovery

Each retained store has an append-only, locally assigned catalog offset in its
advertisable-root inventory for a newly eligible exact root (LOCAL_COMMITTED or fully
retained, not-known-invalid received commit, plus supported checkpoints). Control records
use OPEN/CONTROL_GET; a pre-unlock control staging file is never an inventory entry.
These offsets are **local discovery positions**, not actor
sequences. A duplicate root does not get another entry. A request fixes `through` to a
snapshot high-water offset and pages actual entries in increasing offset order. Each
page is capped by both entry count and encoded bytes. The server MUST reject a cursor
outside that storeGeneration/query snapshot; a receiver rejects backward/out-of-range
entries or a continuation that makes no progress. `done` means this snapshot is exhausted,
not that all possible authors or future history have been seen.

Persist discovered exact root references and the next cursor in **one durable transaction**
before issuing the next page. Unknown roots enter a durable retry queue independently of
the cursor. After a pass, request another pass starting at the last committed offset to
discover new entries; reconnect always resumes discovery without needing a new local edit.
On invalid cursor or changed generation, restart from zero with idempotent discovery;
never erase pending work or turn inventory absence into deletion. Bound in-memory pages
and keep the growing pending set in durable storage with disk backpressure.

Author sequence maxima are only hints: a sequence can be missing. Validate actual
previous-author hashes and exact parent ancestry, not dense sequence arithmetic. A
checkpoint or synthetic covered INDEXED row is never evidence of possession of the
covered object bytes. Checkpoint adoption MAY accelerate logical rebuild only after its
existing validation; replication still enumerates and retains required actual history.

### Receiver transitions

| State | Durable fact and permitted claim |
| --- | --- |
| DISCOVERED | Exact root reference and discovery cursor are saved; bytes can be absent. |
| OBJECT_RETAINED | Exact B-byte object is authenticated, hash-checked, durably installed and catalogued. A root alone does not acknowledge a complete commit. |
| PENDING_DEPENDENCIES | Missing predecessors, metadata or content stay queued. No deletion, pruning or complete-commit receipt. |
| COMMIT_RETAINED | Root and its required transitive metadata/content/ancestry closure and key/control dependencies are durably retrievable. It is safe to acknowledge receipt of the bytes, while causal indexing/application can remain pending. |
| INDEXED | Existing author/fence/path/vector/parent validation succeeded and logical versions/heads are durable. This does not mean the user edited or has applied those bytes. |
| APPLICATION_PENDING / APPLIED | Existing journal applies the selected projection, preserving preimages/conflicts and racing local edits. APPLIED is scoped to the current indexed projection, not a claim that every historical version occupies the normal path. |
| INVALID / QUARANTINED | Proven bad authentication, contradictory bytes/history or invalid metadata is retained as bounded diagnostic evidence and never applied. Missing data alone is not invalidity. |

Indexing/application and complete historical possession are independent dimensions:
checkpoint-covered logical state can already be INDEXED while required historical bytes
are still being fetched. It cannot emit retained=true from that logical coverage alone.

For each ordinary requested object: stream to private staging, enforce B during the stream, verify
exact hash and AEAD/context, force the file, install immutably and durably, then commit
the catalog. Same key/hash/size is idempotent; same key/different bytes is quarantined and
never overwritten. Orphan durable bytes MAY be verified and catalogued on restart;
incomplete fragments are never receipts. Resume at whole-object boundaries in this phase:
an interrupted B-byte object is requested again with the same key and ciphertext.

CONTROL_GET before unlock MAY only stage/hash-check bytes against the trusted enrollment
descriptor or approved peer's exact control reference; do not claim OBJECT_RETAINED or a
validated epoch until bootstrap unlock/control authentication succeeds. Required commit
closure uses the **current verified bootstrap and backward MEMBERSHIP key chain**. Obsolete
bootstraps protected by old passphrases/root secrets are not required for a new-epoch joiner:
the historical epoch keys alone cannot unlock those descriptors. Existing old bootstrap
bytes MAY be kept as exact historical evidence, but they are not a claimed successful
unlock or prerequisite for acknowledging recoverable history under the current key chain.

COMMIT_RETAINED closure includes transitive predecessor/parent evidence and all content
needed for the retained historical versions, not just current heads. Walk with a durable
visited/work queue, validate expected references and reject cycles/repeated invalid trees;
do not load all history into memory. Existing format/parser bounds still apply. A receipt
is a durability statement by a trusted endpoint, not protection against that endpoint
lying, destroying its disk or forging history with a shared key.

### Receipt identity and application reporting

Persist receipt state by `(repoId, peer deviceId, peer storeGeneration, trust epoch,
namespace, name, B, exact ciphertext SHA-256)`. A STATUS_RESULT MUST match the active
session, approved identities, outstanding STATUS request and current trust context.
Its generation MUST equal OPEN's generation; a generation change closes the connection
and requires a fresh OPEN. Persist the response before advancing sender delivery status.
A lost response is recovered with another STATUS or repeated transfer; duplicate responses
cannot advance a different request or create another logical event.

STATUS_RESULT entries name the exact commit root, `retained` and `indexed` booleans, and
application state for the receiver's last reconciled observation. Each root maintains a
durable monotonic projection revision; advance it whenever selected heads/plans change
**or a local filesystem change is detected**, even before capture. The opaque token is
`SHA256(ASCII("syncr/p2p/v1/projection") || storeGeneration[16] || revision[u64])`.
Invalidate APPLIED at that same durable observation boundary. pendingPaths counts paths
still awaiting reconciliation/application in that revision; APPLIED requires zero and
completed journals. A path excluded by the receiver's ignore rules (NS-12) awaits neither
and is not counted, so APPLIED does not state that its bytes are in the folder. Revision
overflow changes storeGeneration, never wraps.

On restart, application status remains pending until journal recovery and the repair scan
reconcile the current observation. This does not promise detection of application writes
that the watcher/scanner has not observed. A new edit/head can make application pending
again; an old APPLIED response is not a permanent claim about the folder. The sender treats
the token as opaque, saves it with the response, and reports this as peer-reported progress.
Individual historical versions can be retained/indexed without ever occupying the normal
path. Conflict preservation is successful reconciliation, not implicit user resolution.

Ordinary restart preserves storeGeneration and allows revalidated STATUS to recover lost
acks. Rebuild, detected rollback or storage loss changes it and invalidates every earlier
possession assumption; inventory and receipt verification start again. Previously saved
receipts from an older epoch are historical evidence until the current authenticated peer
reconfirms possession under the same generation. After loss of all trusted state neither
generation nor past receipts can prove continuity: use fresh identity/re-enrollment rules.

Receipt never releases the only retained copy or allows physical GC. CLI/daemon status MUST
distinguish **locally recorded**, **peer bytes retained**, **peer indexed**, and **application
pending/applied for a projection**. A later SFTP route has its own durable publication state;
P2P success cannot count as an SSH server backup.

## 7. Resource and retry bounds

These are initial protocol ceilings plus an explicit local working-memory budget. Local
configuration MAY lower the protocol ceilings; HELLO negotiates the minimum receive
ceilings. Peers MUST NOT negotiate above them. The daemon memory budget is configured
locally, never by a peer. An unsupported configuration fails clearly rather than truncating
valid history.

| Resource | Limit / behavior |
| --- | --- |
| TLS handshakes / active connections per daemon | 4 / 4; queue other configured roots, reject excess with backoff. One active connection per repo/peer. |
| Outstanding requests per connection | 8 per direction, including at most 2 object streams per direction. |
| Frame payload / control JSON depth | 65,536 bytes / 8; reject before allocating/descending beyond the bound. |
| Object streaming buffers | At most 256 KiB per stream, excluding bounded FORMAT authentication working storage; no entire-history/file buffering. Existing B/crypto working storage MUST be budgeted separately, including B up to 64 MiB. |
| Aggregate working memory | Default admission budget 256 MiB per daemon for peer buffers, full ciphertext/plaintext, crypto/KDF and expanded parser allocations, further capped by the configured available heap budget. Reserve a conservative tested upper bound before accepting work; queue or return RESOURCE_LIMIT before exceeding it. If one valid B-byte object cannot fit, require an explicit local budget/heap adjustment, never change B or silently allocate beyond the budget. |
| Inventory/status page | At most 128 entries and 65,536 encoded bytes; smaller pages when either limit would be exceeded. |
| Object size / key | Exactly repository B (256 KiB–64 MiB in 64 KiB multiples); namespace plus name at most 512 UTF-8 bytes and canonical known FORMAT grammar. |
| Pending disk work | Durable queues; pause new inventory/object requests on quota or write failure. Never discard committed history to stay below a configured queue/disk budget. |
| Metadata/key traversal | FORMAT section 9 limits and current SYN-031 parser protections apply, including 1,024 epochs and the 100,000 expanded-row checkpoint adoption ceiling. Larger valid history uses bounded commit replay; no silent truncation. |
| Handshake / idle / request progress | 10-second TLS/OPEN deadline; ping after 30 seconds idle, close after 90 seconds without traffic; 60-second no-byte-progress deadline per object request. Slow active large transfers MAY continue. |
| Retry | Exponential backoff from 1 to 60 seconds with 0–25% jitter; reset after successful authenticated progress. Authentication/fork errors wait for configuration/key repair, not a tight retry loop. |
| Diagnostics | Error text at most 1,024 UTF-8 bytes; no credentials, epoch keys, plaintext content or full untrusted payloads. |

Per-peer budgets are not a claim to withstand unlimited hostile traffic. Check frame sizes
and pin/grant eligibility before expensive repository work. Reads, hashing and metadata
expansion MUST yield between bounded units so one peer cannot monopolize daemon control.

## 8. Retention, disk failure and recovery

Retain local and received committed objects, author/parent ancestry, all unresolved
versions, overwritten/deleted history, tombstones, and bootstrap/membership/checkpoint
records required to authenticate and reconstruct that history. Keep catalog, immutable
publication intents, durable discovery queues, receipts and application journals separately
from incidental network buffers. Temporary incomplete downloads MAY be cleaned only when
they are not referenced by a durable publication/receipt/apply intent; never call that GC
of committed history.

P2P refuses `gc --delete`, grace-only deletion, automatic cache eviction of required objects
and old-repository removal. The existing SYN-031 refusal remains in force for backend mode
as well. All-peers acknowledgment, retirement, time or an adopted checkpoint is insufficient
to re-enable physical deletion. Distributed retention/fencing needs a separate reviewed
contract; it is not completed by this issue.

Disk-full, quota and permission failures are visible states, including failure to commit
the receipt catalog after writing bytes. Stop claiming durable progress, pause intake,
preserve prior committed data and pending intents, and resume exact work after storage is
repaired. A reserve/free-space check is advisory; every write/flush can still fail. Report
unrecorded local changes distinctly from locally committed history. A low-space policy MUST NOT
delete the last copy, abandon a committed event, or turn a failed scan into a tombstone.

With one retained peer lost, a fresh installation can recover that peer's available history
using exact repository identity plus separately held current recovery material, a fresh
actor, and renewed grants. Unsynced history existing only on the lost disk cannot be
recovered from the survivor. Loss of both copies has no P2P recovery source. The later
SFTP mode MUST test recovery from server-confirmed history; neither device receipts nor
an old recovery kit promise possession of new epoch keys.

## 9. Worked traces

### Initial sync without an external repository

Air initializes repo R locally and commits A1. Mini allocates actor M and both sides approve
the other's device pin, R and actor mapping, selecting their own local folders. Mini unlocks
the pinned bootstrap using separate recovery input. Mutual TLS and current-epoch AUTH pass.
Mini saves A1's inventory entry, pulls its exact root/dependencies, records COMMIT_RETAINED,
indexes it and journals projection P1 to APPLIED. Existing unrelated Mini files are preserved
and rescued through baseline reconciliation before Mini publishes M1. Receipt of A1 alone
does not invent an M-authored copy of A1.

### Successive offline changes and deletion

With Mini offline, Air captures `notes=v1` as A1, `notes=v2` as A2, then deletion as A3,
restarting between captures. A2 hashes A1 and names its path version; A3 hashes A2 and names
its path version. All three complete locally and their exact data/history remains retained.
On reconnect, Mini's catalog discovery runs even if Air makes no new edit. Mini retrieves
all three plus dependencies; it can project the final deletion while v1/v2 remain restorable.
If Mini independently wrote M1 from A1, A3 and M1 conflict under existing edit/delete rules;
content remains at the normal path until an explicit resolution names the chosen parents.

### Crash after receipt, lost acknowledgment and blocked application

Mini durably installs A2's complete closure and commits COMMIT_RETAINED, then crashes before
its STATUS_RESULT receipt reaches Air. Air still shows pending delivery. After reconnect, Mini keeps its
storeGeneration, returns the exact A2 tuple through STATUS, and Air persists that receipt;
no object is re-encrypted and no A3 is minted. If Mini's destination is locked, A2 is retained
and indexed while projection P2 remains APPLICATION_PENDING. Only completed journal state
permits APPLIED(P2). If Mini instead lost/rebuilt the store, a new generation makes the old
receipt unusable and Air re-inventories/retransfers the original bytes.

### Root before dependencies and a full disk

Mini receives A3's root but lacks A2 and its content. It stores the known reference as
PENDING_DEPENDENCIES; neither absence nor the root alone authorizes a deletion or complete
receipt. Its disk fills while installing A2. Earlier retained objects and the retry queue
remain, no successful receipt is emitted, and status reports DISK_FULL. After space is
available, exact-byte transfer resumes. GC is still refused even if Air has acknowledged
every Mini commit and both devices have been online for a long time.

## 10. Compatibility and implementation seams

| Existing component | Required adaptation / invariant |
| --- | --- |
| `Publisher`, `Spool`, `Workspace` | Introduce retained local publication and local unlock. The current single unresolved provider upload and disposable spool cannot block offline capture or define P2P retention. Preserve backend-only semantics. |
| H2 state and private files | Separate local publication, retained-object catalog, discovery and per-peer receipts; migrate local schema explicitly. Use durable DB/file boundaries, fresh generation/actor recovery and owner-only state. No remote format bump. |
| `Indexer`, `Inbox`, `Checkpoints` | Reuse authentication/causal validation and atomic discovery/cursor patterns; replace whole-history accumulation with paged durable queues. Indexed checkpoint coverage and sequence high-water marks are not possession receipts. |
| `Members`, `EpochAnchor`, pending rotation | Reuse current epoch/key-chain/fence rules and frozen control bytes; gate peer sessions/grants as well as local publication. No new roster authority or author-signature claim. |
| Journaled apply and conflict model | Preserve materialized-parent ancestry, local-race/preimage handling and unresolved siblings. Delivery through a different route never creates a logical edit. |
| Daemon / CLI | Dedicated peer transport, protected local setup, restart/reconnect scheduling and distinct receipt/application/disk-error status. Existing local administration boundary stays enforced. |

The laptop ↔ desktop ↔ SSH/SFTP scenario therefore keeps one root/actor per device,
one repository format and one author history in a later phase, with independent delivery
state per destination. P2P envelopes and commit names MUST be reusable byte-for-byte on
SFTP. This is a compatibility constraint, not implementation of routing/fallback, server
retention or backup status in SYN-044.

## 11. Ownership and evidence

| Package | Owns | Required scenario evidence |
| --- | --- | --- |
| SYN-045 | Device key/pins, actor-bound grants, TLS profile, HELLO/OPEN/AUTH, control-only enrollment/epoch path | Wrong pin/repo/actor, role/replay/substitution proofs, key update/retirement, control allowlist, malformed/oversized handshake, admin isolation; fixed handshake/proof fixtures. |
| SYN-046 | Local unlock, retained immutable store, local publication/catalog and storage generation | Offline A1/A2/A3 across restart, crash/short-write/flush failure, same-key collision, reused dependencies, recovery/rollback, disk-full and GC refusal. |
| SYN-047 | Bounded inventory/object exchange, durable receipts, existing validation/application integration | Pagination/gaps/generation change, duplicates/out-of-order/missing data, lost ack, pending projection, checkpoint without bytes, current-epoch reconfirmation, backpressure and wire fixtures. |
| SYN-048 | Supported CLI setup, daemon lifecycle, reconnection/status | Pair/reapprove root, local-vs-peer state, no-new-edit reconnect, startup/shutdown, errors/retired device and credential protection. |
| SYN-049 | Integrated fault evidence, desktop setup/recovery and parent acceptance | Real two-computer initial/offline/conflict/restart smoke; full parent acceptance mapping; backend regression, recorded OS/filesystem limits and recovery drills. |

The inventory, retained store and session interfaces above are the handoff between these
packages. Tests belong to each implementation; integrated evidence does not replace them.
SYN-044 is complete when this contract, corresponding security/decision records and the
[test matrix](TEST-STRATEGY.md) are reviewed for consistency. Shipping P2P still requires
SYN-045–049 and closure of the parent acceptance gate.

### Relay adapter seam

The relay adapter owned by SYN-053 supplies a duplex transport to the same PeerTls and
PeerSession handshake used by PeerEndpoint. It MUST NOT make relayId, pairId, credentialId,
routeGeneration or source addresses part of the peer transcript. PeerEndpoint continues to
enforce the one-active-session rule for a repository and peer device, while PeerReplicator
continues to own inventory, object, status and application progress. A relay route close is
only a retryable transport failure; it cannot advance a receipt or create a commit.
[SYN-053 implementation evidence](probes/SYN-053.md) records the delivered adapter: both
devices dial outbound, the greater deviceId initiates the inner handshake, and everything
after READY is the peer TLS of this document.

## Standards used

The transport uses [TLS 1.3 (RFC 8446)](https://www.rfc-editor.org/rfc/rfc8446.html) and
[ALPN (RFC 7301)](https://www.rfc-editor.org/rfc/rfc7301.html), implemented through maintained
libraries such as [Java JSSE](https://docs.oracle.com/en/java/javase/25/security/java-secure-socket-extension-jsse-reference-guide.html).
The domain-separated epoch proof uses existing [HKDF-SHA-256 (RFC 5869)](https://www.rfc-editor.org/rfc/rfc5869.html)
and [HMAC (RFC 2104)](https://www.rfc-editor.org/rfc/rfc2104.html). These standards specify
primitives; the grant, transcript, state and retention rules above are the syncr contract
and require their own implementation review and fixtures.
