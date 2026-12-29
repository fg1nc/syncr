# Decision register

Decision register for [the roadmap](../ROADMAP.md), updated 2026-09-15. “Proposed” means an implementation default to validate at its stated gate, not a completed technical decision or an owner approval.

| ID | Topic | Proposed direction | Reason / tradeoff | Decision gate |
| --- | --- | --- | --- | --- |
| ADR-001 | Product scope and trust | **Accepted with SYN-001:** untrusted storage and network; trusted enrolled clients and installed plugins; providers filesystem, WebDAV, FTP/FTPS, Dropbox; Linux, macOS, Windows; ordinary bytes plus mtime and executable bit; one repository per root | Fits encrypted sync over existing storage; hostile enrolled-client authorization, other providers and richer metadata are later scope | closed |
| ADR-002 | Java/runtime | **Validated by SYN-004:** Java 25, Gradle multi-module build, packaged runtime | Pinned dependencies and locks; executable load/behavior probes plus module integration tests. [Database/runtime evidence](probes/DATABASE.md) records exact versions and the tested runtime; a smoke test alone is not full provider support | M0 decided; CI validates platform builds |
| ADR-003 | Embedded database | **Accepted, SYN-004:** H2 2.6.260 (2.5.250 until 2026-12-25; [what was checked again](probes/DATABASE.md#moving-from-h2-25250-to-26260)), explicit JDBC repositories, `SET WRITE_DELAY 0` and `CHECKPOINT SYNC` after commit before acknowledgment | [Both-engine crash/migration probes and pinned-source flush review](probes/DATABASE.md): zero write delay alone does not force the MVStore file; explicit sync reaches `FileChannel.force(true)`. HSQLDB remains a viable probe-only alternative with no demonstrated reason to replace H2. DDL is not transactionally rolled back; migrations must be restartable | decided; hardware power-loss validation remains separate |
| ADR-004 | Sync causality | Per-path vectors plus exact parent ancestry; vectors alone never discard a version | Ordinary vector dominance can overstate selected-branch ancestry when a device edits different siblings; parent proof preserves intent | M0/M3 |
| ADR-005 | Conflict handling | Preserve siblings; content beats tombstone at the normal path; equal-content siblings present as one head whatever their parents; explicit parent-selecting resolution. **Clarified 2026-09-19:** "equal content" is the bytes and the executable bit, *not* mtime; the group's lowest version id supplies the presented timestamp and the CLI names it | Wall times do not determine causality; presenting a normal-path copy must not erase siblings; identical-content conflicts would otherwise dominate the conflict list. Keeping mtime in the comparison meant nothing ever collapsed, since two devices writing the same bytes always differ in it; the lowest id decides instead of the newer time so no clock is consulted, and the executable bit stays in because whether a file runs is actionable | M0/M3 |
| ADR-006 | Remote concurrency | Immutable unique-key objects and commit-last publication | Works on weak stores without CAS/locks; costs history growth and dependency retry state | M0/M2 |
| ADR-007 | Constant size | **Accepted 2026-09-14:** one B-byte size for all persisted syncr objects, default 1 MiB, any multiple of 64 KiB from 256 KiB to 64 MiB, fixed per repository at init ([FORMAT.md](FORMAT.md)) | Includes metadata/commits/bootstrap and padding. [COST-MODEL.md](COST-MODEL.md) accounts for the exact 48-byte regular-object overhead, record framing, packing waste and commit-root capacity. Packing greatly reduces tiny-file amplification; smaller B lowers the small-edit floor, while larger B reduces large-file request counts | decided; M8 measures |
| ADR-008 | Chunking and packing | **Accepted 2026-09-14:** fixed P-byte boundaries; full segments alone, tails and small files packed as members addressed by (object, offset, length); reuse known authenticated unchanged segments of the same device's own uploads; no global plaintext-addressed dedup | Retrofitting packing would change manifest references; insertions can shift subsequent chunks | M0 decision, M2 implementation, M8 measurement |
| ADR-009 | Encryption | **Accepted 2026-09-14:** AES-256-GCM, HKDF-SHA-256, random root and epoch secrets, per-object keys, Argon2id (RFC 9106 second recommended parameters) via Bouncy Castle, 16-byte random ids; layout in [FORMAT.md](FORMAT.md) | Established primitives; composition, bounded parameters and retry state still require review | M0/M2/M8 |
| ADR-010 | Plugin system | **Accepted with SYN-021:** versioned ServiceLoader SPI; explicit trusted installation; author contract in [STORAGE-PLUGINS.md](STORAGE-PLUGINS.md) | Straightforward Java integration; same-JVM code is not isolated from secrets | closed |
| ADR-011 | Local triggers | WatchService plus reconciliation scans and full-content scrubs | Watchers can miss/coalesce events; scanning repairs lost observations | M1/M4 |
| ADR-012 | Remote triggers | Commit polling with jitter; optional cursors and longpoll | Every supported provider works without push; request cost scales with history | M4/M6 |
| ADR-013 | Rename and metadata | **Accepted 2026-09-14:** path-based delete/create for rename; NFC canonical paths; attributes are mtime and the executable bit only; no symlink following | Avoids unstable cross-platform identity assumptions; first-class rename and rich metadata deferred | M0/M3 |
| ADR-014 | History, GC and re-creation | Retain history/tombstones; repository re-creation supports export and migration; physical reclamation remains disabled pending authoritative enrollment and fenced publication (SYN-031 supersedes the earlier barrier design) | Age alone cannot prove a long-offline client has observed deletion; a v1 with no reclamation at all is unusable on quota-limited providers | M7 |
| ADR-015 | Presentation | CLI and daemon first; GUI later. **Extended 2026-09-19:** the first desktop surface is a macOS menu bar app ([macos/SyncrMenuBar](../macos/SyncrMenuBar/README.md)). It carries the GraalVM native `syncr`, starts the daemon when opened and links `~/.local/bin/syncr` when the machine has none; beyond that lifecycle it is a client of the loopback API — no passphrase, no repository, no sync state of its own | Exposes testable sync/recovery workflows before adding desktop surface area. Bundling the binary makes installing the app the whole installation, with no JVM to find and no second download. Keeping everything else a client means every folder action already exists as a route the CLI and web interface use, so a third surface cannot drift into its own semantics or become a second place where sync logic lives. The Windows app ([windows/SyncrTray](DISTRIBUTION.md#windows-app-native), 2026-12-26) follows the same rules over the control socket. An existing syncr install is never replaced: a menu bar icon overwriting a Homebrew or Gradle install would be a surprise, so it is reported and left alone. Signing the bundled binary and cross-platform front ends stay with SYN-030 | M0/M4 |
| ADR-016 | Provider sequence | Filesystem → WebDAV → FTP/FTPS and Dropbox | Reference conformance first, then requested integrations | M2/M5/M6 |
| ADR-017 | Repository compatibility | New syncr format; independent local-schema and remote-format versions | No compatibility promise with Syncany or unsupported future formats | M0/M9 |
| ADR-018 | License and code reuse | **See ADR-093 for the separate relay. Apache-2.0** (SPDX `Apache-2.0`), accepted by merging SYN-001; new code; Syncany inspiration documented, no Syncany source | Permissive with an explicit patent grant, the usual choice for a plugin ecosystem; compatible with every dependency (Bouncy Castle MIT, picocli and Commons Net Apache-2.0, H2 MPL-2.0/EPL-1.0 as a dependency, Dropbox SDK MIT); GPL-3.0-or-later was the alternative if copyleft had been wanted | closed |
| ADR-019 | Commit namespace layout | **Accepted 2026-09-14, clarified by SYN-004:** `commits/<actor>/<seq div 1000>/<seq>`; complete pagination and periodic full discovery | [COST-MODEL.md](COST-MODEL.md): buckets bound a recent-directory listing per actor, but new actors, abandoned sequence gaps and delayed entries require full repair. Current full polls still enumerate history; a future fast pass cannot replace them. Paths disclose writer count and sequence progress. The byte layout is unchanged | decided; bounded fast pass is an optimization, not a correctness assumption |
| ADR-021 | CLI framework | picocli 4.7 for command parsing, help and completion; secrets only through interactive options, never as arguments | Owner decision 2026-09-14. Annotation-driven subcommands match the planned command tree; interactive options enforce the protected-input commitment; the library has no transitive dependencies | M1 done |
| ADR-020 | Daemon topology and control channel | **Accepted 2026-09-14, clarified by SYN-004:** one daemon per user configuration, one coordinator/database per root; CLI over an owner-restricted Unix-domain socket | [Topology alternatives, protocol, implementation and test evidence](probes/SYN-004.md): shares JVM/lifecycle across roots, excludes competing writers and avoids a CLI TCP endpoint. Named pipes are not implemented. Separate authenticated loopback web UI is SYN-037; Windows inherited-ACL assumptions still need platform validation | decided; platform security delivery gates remain |
| ADR-022 | WebDAV interoperability servers | **Accepted 2026-09-14:** Nextcloud (SabreDAV/PHP) and Apache httpd `mod_dav` (C); live tests opt-in via `SYNCR_LIVE_WEBDAV=1` | Two independent RFC 4918 stacks; a second PHP server would not catch Sabre-specific behaviour. Faults a real server cannot inject stay on the in-process fixture. nginx DAV is untested | closed |
| ADR-023 | P2P device identity and transport | Explicitly approved Ed25519 device SPKI SHA-256 pins, full TLS 1.3 mutual authentication, separate LAN/VPN endpoint; no first-use autoaccept, early data or resumption | Separates stable installation credentials from per-root actor incarnations and preserves local administration isolation; manual address/fingerprint exchange avoids public-CA dependencies; **amended by ADR-051..055 (SYN-058)**, where discovery carries an invite but grants nothing | SYN-044 contract; implementation/evidence SYN-045..049 |
| ADR-024 | P2P enrollment and epoch authorization | Local device/repository/root/actor grants; trusted bootstrap descriptor; separate passphrase input; mutual current-epoch HMAC proof inside pinned TLS; known retirement closes access | Device authentication alone does not prove repository membership. Preserve shared-key membership and actor fences; retain offline freshness limits and explicit re-enrollment | SYN-044 contract; implementation/evidence SYN-045..049 |
| ADR-025 | P2P publication and progress | Durably publish to a retained local store, replicate asynchronously with exact ciphertext, and track receipt separately from indexing/application per receiver-store generation | Captures successive observed offline edits without waiting for remote acknowledgment; additional durable state and disk growth replace the single unfinished remote-publication bottleneck | SYN-044 contract; implementation/evidence SYN-045..049 |
| ADR-026 | P2P retention and recovery | Retain committed history and all required dependencies/control records; persist epoch anchors; refuse physical GC and automatic old-namespace deletion | Long-offline catch-up and recovery cannot be inferred from the working tree or latest checkpoint; quota failure is explicit rather than authorizing deletion of required history | SYN-044 contract; implementation/evidence SYN-045..049 |
| ADR-027 | P2P format and route compatibility | Preserve repository identity, B-byte objects, original ciphertext/object keys and causal authorship independently of delivery route | Enables later same-folder P2P/SFTP delivery without duplicate roots, actors or delivery commits; initial scope remains two devices over explicit LAN/VPN addresses, found by hand or, since ADR-051..055, by discovery | SYN-044 contract; implementation/evidence SYN-045..049; hybrid SYN-050 |

## Decisions that must be closed before format freeze

- ~~Exact wire framing and B/payload capacity; bootstrap parameter authentication and simultaneous-init behavior~~ closed in [FORMAT.md](FORMAT.md).
- ~~Vector/parent validation rules, branch-switch example~~ executable in `syncr-model`; parent-history retention and checkpoint summaries stay open for M7.
- ~~KDF parameters and resource bounds, domain separation, nonce/ID encoding, recovery-kit format, supported crypto provider~~ closed in FORMAT.md; key storage UX (native keychain or encrypted store) stays open for SYN-009.
- ~~Canonical paths, supported attributes~~ closed (ADR-013); supported filesystems matrix stays open for SYN-007.
- ~~Limits on actors, dependency chains and parser allocation~~ closed in FORMAT.md section 9; retained-history limits stay open for M7.
- Membership authority, epoch freshness, writer fencing and key/credential rotation before physical reclamation (M7).
- ~~Commit namespace layout; packed-member addressing~~ closed (ADR-019, ADR-008).
- ~~Daemon topology and control channel~~ closed (ADR-020); the socket implementation and functional tests are SYN-019, with assumptions recorded in [SYN-004](probes/SYN-004.md).
- ~~License (ADR-018, ADR-091, ADR-093)~~ closed: Apache-2.0. The relay is a separate, closed program.

## Policy for implementation changes

Record accepted decisions with date, rationale, alternatives, compatibility effect and linked issue/PR. Update affected protocol/security/tests in the same change. Decisions that affect cryptographic framing or causal semantics require reviewed fixtures and fault/property tests before claiming the relevant milestone complete. This roadmap can evolve; no implementation should depend on an unstated assumption.

## SYN-031 security decisions (2026-09-15)

- **Physical deletion fails closed.** Candidate planning, export, switching and acknowledgments remain available, but automatic GC (including grace-only mode) and old-repository removal cannot establish all-client quiescence from an observational listing. They refuse deletion until authoritative enrollment and fenced publication can be demonstrated. This supersedes earlier claims that the current barrier or a grace period proves safe reclamation.
- **Local paths and private state are enforced at I/O boundaries.** Canonical portable repository paths cannot address top-level `.syncr*` state or existing symlink components. Configuration/secret directories and files use explicit owner-only POSIX modes or Windows ACLs; unsupported permission enforcement is an error.
- **Malformed metadata fails through the format error boundary.** Valid wire encodings stay unchanged; ambiguous/unsupported encodings, repeated changeset pages and oversized checkpoint-adoption work are refused.

[Review scope, findings, tests and release limits](security/SYN-031.md).

## SYN-030 distribution and compatibility decisions (2026-09-15)

- **Ship a pinned runtime with per-user ZIP packages.** Temurin 25.0.5.1+2 is bundled and
  inventoried with the actual runtime libraries in CycloneDX. Versioned installations keep
  application replacement separate from persistent data; systemd user units, LaunchAgents
  and interactive scheduled tasks provide optional login startup. Native MSI/PKG/DEB packages
  and machine-wide services are deferred.
- **Authenticate a complete artifact manifest.** Tag CI signs the archive/SBOM checksum
  manifest through Sigstore's GitHub identity, verifies it, and stages a draft prerelease.
  This avoids persistent signing keys; it does not provide notarization/Authenticode or
  replace the provider/security milestone gates.
- **Compatibility checks precede writes.** Local formats 0–1 and H2 2.5.250 and 2.6.260 schemas 1–4 are
  the supported beta lineage. Read-only preflight rejects newer formats, before even
  directory permission repair. H2 schema-changing upgrades keep a backup because DDL commits
  implicitly. Software rollback never rewinds state or incarnation counters. Remote wire
  encoding is unchanged; unsupported historical development builds are not rollback targets.

[Installation, verification, data migration, reproducible checks and limits](DISTRIBUTION.md).

## SYN-044 P2P contract decisions (2026-09-15)

SYN-044 records ADR-023–027 as implementation contracts. [P2P.md](P2P.md) is their normative specification, including exact handshake fields, resource bounds, crash transitions and examples; [SECURITY.md](SECURITY.md#syn-044-planned-p2p-boundary) states their trust limits. These decisions do not claim a working P2P implementation or completed security validation.

- **Identity and access (ADR-023–024).** Reusing an actor as a network credential would make recovery and multi-root operation change device identity. Trust-on-first-use would leave initial identity verification to the untrusted network. Approve device pins and repository/root/actor grants explicitly instead, then require current-epoch possession before history access. Retiring an actor also invalidates its mapped grant; actor replacement requires approval. Mutual epoch proofs use a separate domain from object encryption and do not introduce per-author signatures or owner-signed membership. SYN-045 owns pairing, endpoint authentication and grant enforcement.
- **Durability (ADR-025).** Waiting for the remote commit before capturing the next edit would omit intermediate observed offline versions. A retained local publication boundary makes those versions independently recoverable; replication retries reuse their original bytes. Socket success cannot stand in for durable receipt, nor can receipt stand in for indexed or applied content. SYN-046 owns local publication/retention, and SYN-047 owns transfer and per-peer progress.
- **Retention (ADR-026).** A latest-tree mirror cannot recover overwritten/deleted history, and acknowledgments from observed peers do not prove a safe deletion barrier. Preserve required history and fail visibly on exhaustion. This extends the SYN-031 GC refusal; it does not enable the former INTENT/ACK sweep. Acknowledgments are storage evidence tied to one receiver-store generation, not a global retention lease or protection against lost hardware.
- **Compatibility and scope (ADR-027).** P2P carries the existing format and causal history unchanged. Local configuration/state and the network protocol have independent versions; delivery never mints a new actor, commit or object identity. SYN-048 owns CLI/daemon integration and SYN-049 owns consolidated fault, security and real-computer evidence. Discovery, NAT traversal and multi-peer routing are deferred. The separate SYN-043 relay is not a prerequisite. SYN-050 hybrid P2P/SFTP can add independently acknowledged destinations to the same root/history; it must preserve current epoch checks and immutable bytes across routes.

## SYN-051 relay contract decisions (2026-09-15)

SYN-051 records ADR-028–031 as
implementation contracts. [RELAY.md](RELAY.md) is the normative specification; the relay
does not change the direct peer format or the end-to-end session. These decisions define
the seam used by SYN-052–056 and do not claim a deployed relay or completed adversarial
validation.

- **Layering (ADR-028).** A client authenticates the configured relay with outer TLS and
  completes a bounded relay control exchange. After READY, the relay copies an opaque raw
  stream carrying the existing peer TLS ALPN and PeerSession handshake. Terminating peer
  TLS at the relay would make the relay a repository trust authority and would expose
  plaintext, so it is forbidden.
- **Admission (ADR-029).** Operator-signed reciprocal credentials bind relay, issuer, pair,
  repository and both device identities for a short validity window. A client signs the
  registration transcript with its device key. Relay admission only authorizes a route
  request; repository grants, epoch freshness and object authorization remain in PeerSession.
- **Rendezvous (ADR-030).** REGISTER → REGISTERED → BIND is connection-bound and one-use.
  Exactly two reciprocal BOUND channels receive READY with a fresh routeGeneration. A
  duplicate channel is rejected rather than replacing a live route, and a relay restart
  drops all sessions. This prevents stale callbacks, token replay and third-party proxying.
- **Failure and privacy (ADR-031).** The relay is live-only, bounded and lossless under
  backpressure. It stores no payloads and discloses source/destination, pair/repository,
  timing and volume metadata. It may deny service; it cannot be treated as a durable
  receipt, repository member or content-confidentiality boundary.

## SYN-053 client adapter decisions (2026-09-16)

SYN-053 implements the client seam of
ADR-028–031 without changing them. Two choices the relay contract left to the client are
recorded here.

- **Inner roles on a relayed route (ADR-032).** Both clients dial outbound, so no side is
  the listener that fixes the inner roles on a direct socket. The lexicographically greater
  deviceId initiates the inner peer TLS and OPEN exchange. Alternatives were an extra relay
  field, which would let the relay influence the peer session, and a negotiation round trip,
  which would add a state the peer contract does not have. The rule derives from identities
  both sides already hold, stays out of every signed transcript, and does not change the
  direct route.
- **Credential boundary (ADR-033).** Relay configuration and admission credentials are
  owner-only files under the device's relay directory, separate from peers.properties, the
  trust store and repository metadata. The client also pins the admission issuer key, so a
  foreign, corrupted or expired credential is a local configuration error rather than an
  admission refusal. Revoking a credential stops new routes; it does not retire a
  repository, a grant or an approved device, which remain PROTOCOL.md and SECURITY.md.

## SYN-048 CLI and daemon integration decisions (2026-09-16)

SYN-048 integrates the existing P2P
packages into the supported CLI and daemon. It adds no identity model, transport or
discovery mechanism, and it does not change the wire protocol. ADR-032 and ADR-033 belong
to the relay adapter package (SYN-053).

- **The enrolled actor is the published actor (ADR-034).** `peer enroll` allocates the
  joining root's durable actor and prints it for approval; `peer join` unlocks under that
  same actor. The alternative — a descriptor identifier now and a fresh actor at unlock —
  silently invalidates the grant the other device already approved, and no reconnection or
  retry can repair it. Replacing a device's actor therefore stays an explicit reapproval,
  as [P2P.md](P2P.md) requires.
- **A locked session is not a replication link (ADR-035).** A joining or locked peer may use
  only the restricted control path. The hosting daemon holds such a session open and reports
  `peer-enrolling` instead of replicating over it; replicating would close the session the
  joiner depends on. A dialing daemon closes it and retries instead, because the initiator of
  an enrollment is the joiner, not the runtime.
- **A refusal is not an outage (ADR-036).** A peer that answers but refuses the authenticated
  session is reported differently from an unreachable one. The refusing side deliberately
  sends no reason, so the local status names what the user can check. Retry continues with
  backoff so that restoring the approval recovers without another command.
- **An unsupported platform is refused, not blamed on the disk (ADR-037).** Retained P2P
  storage without POSIX durability fails as an unsupported operation naming the missing
  capability, and an over-long control socket path is a configuration error naming the
  remedy. Neither is reported as a quota, permission or integrity failure.
## SYN-054 routing decisions (2026-09-17)

SYN-054 selects between the direct
route and a configured relay. It changes no wire format, no identity and no relay
contract: both routes carry the same PeerSession, so a route is transport and nothing
else.

- **Direct is preferred and the relay is left again (ADR-038).** A relay costs an
  operator's bandwidth, adds a party who can deny service, and stops working when they
  stop running it, so it is a fallback rather than a mode. A peer on the relay keeps
  probing its direct address and swaps back on the first success. The probe runs while
  the relayed link is up and the link is replaced only after the direct session
  authenticates, because a peer reachable only through the relay must not be knocked off
  it by the attempt to leave. Switching costs one reconnection and nothing else: the same
  retained history, objects and durable progress carry over.
- **A refusal at a stored address is still a reason to try the relay (ADR-039).** An
  address is a hint that goes stale. When one is reassigned, the device answering it is a
  stranger and the handshake fails on the certificate pin, which reads like a refusal and
  is exactly the case a relay routes around. The relay is therefore tried after any direct
  failure, and the direct wording is kept when the relay fails too, because "this device is
  no longer approved there" is the sentence worth acting on. The route in use is reported
  as its own field rather than folded into the connection state, so a caller that matches
  on `connected` keeps working.

## SYN-050 hybrid destination decisions (2026-09-17)

SYN-050 lets one folder reach a peer
directly and a backend that is always up. It adds no format, no identity and no protocol:
both destinations carry the commits the root already makes.

- **Two destinations, one history (ADR-040).** A backend added to a P2P folder is a second
  place for the same commits, not a second repository. The root keeps its repository id, its
  actor and its causal history, so nothing is re-encrypted, re-identified or re-committed on
  the way to the second destination, and a device that reads either one sees the same
  versions. The alternative, a second root with its own actor, would double every commit
  identity and make convergence a merge problem rather than a delivery one.
- **Retention first, delivery after (ADR-041).** Publication retains and advertises locally,
  exactly as a P2P root does, and the backend receives what was retained afterwards. The two
  are therefore independent by construction: a backend outage leaves work owed and stops
  neither capture nor peer delivery, and a peer that is asleep does not hold up the server
  copy. Progress towards the backend is one durable watermark over the retained catalog,
  which is already append-only and ordered, so a restart finishes exactly what is above the
  watermark. Re-delivering an object is harmless because the bytes under a name never change;
  different bytes under a used name are refused rather than overwritten.
- **A hybrid root reads its own history locally (ADR-042).** What this device holds, serves to
  a peer and unlocks from comes from the retained store, never from the backend. Serving a
  peer or opening a folder would otherwise need a server to be reachable, and would fail in
  the window between capturing a commit and delivering it. The backend stays the discovery
  and publication provider, which is what makes a third device able to join from it. Object
  reads ask retained history first and the backend second, because a commit discovered on the
  backend is not retained yet while everything this device captured is; an object name means
  one object, so which destination answers cannot change what is read.
- **Applied is not forwarded (ADR-043).** Retained history is what a peer reads, so a hybrid
  root retains the closure of every commit it indexes from the backend as well as those it
  captures. Otherwise a third device could publish to the server, this device would apply the
  change to its folder, and the peer on the other side of its direct link would never see it.
  The closure is derived by walking the authenticated commit root, because the database records
  no rows for changeset or manifest pages and a closure missing them would leave the root
  unreadable. Mirroring reads the backend alone, so a gap there cannot be mirrored as a success
  against bytes that happened to be local, and a commit whose ancestors this device never
  retained is indexed and applied but not advertised: a root must not claim a closure it cannot
  supply.

## SYN-055 relay hardening decisions (2026-09-18)

SYN-055 is the adversarial, resource and
recovery gate for the relay. It changes no wire format and no identity; it makes the daemon
enforce two bounds RELAY.md already stated, and decides what a client is told when a bound is
reached. The [evidence](security/SYN-055.md) records every vector.

- **A pending TTL bounds a wait, not a route (ADR-044).** The registration TTL exists so that
  a channel waiting for a peer who never arrives gives the slot back. A route that reached
  READY is bounded instead by its idle bound, its lifetime and the two credentials' expiry.
  The daemon previously expired paired channels at the registration deadline, which cut every
  transfer longer than it; because clients reconnect and resume from retained history, the
  effect was slowness rather than lost work, which is exactly why it needed a test rather than
  a report.
- **A refusal is worth sending until the route is opaque (ADR-045).** A pending or bound
  channel the relay expires is told `SESSION_EXPIRED` and that it may retry, because "nobody
  arrived" and "the relay went away" lead to different client behavior. A streaming channel is
  closed in silence, since after READY a control frame cannot be distinguished from the peers'
  own bytes; the operator learns the reason from a counter instead. For the same reason
  `DUPLICATE_CHANNEL` is retryable: the pair slot, now held for the life of the route, frees
  itself when that route closes, so a device that finds its own slot taken should come back
  rather than treat the relay as misconfigured.

## Storage server trust (2026-09-18)

A first connection to an SSH server is now
answerable instead of merely refused. It changes no format, no identity and no protocol: the
strict verifier stays exactly as strict, and what is new is a separate path by which a person
can look at the key before it is recorded.

- **An unknown server is a question, not a wall (ADR-046).** A provider that pins its server's
  identity refuses an unknown one, because the credentials go to whoever answers on that
  address. That refusal was also a dead end: the only way past it was to leave the tool,
  reconstruct the right `ssh-keyscan` invocation — port and address family included — and paste
  the result unread, which taught nothing and trusted more than a dialog would have. The
  optional `ServerTrust` probe asks the server what it presents, offering no credential and
  writing nothing; a front end shows the fingerprint, and a person's yes is what records it.
  The fingerprint travels back into `trust`, and the server must still be presenting that exact
  key, so what is written is what was read. `--trust-host-key` answers for an unattended run,
  which is the one case with nobody to ask; without it and without a terminal, nothing changes
  from the behaviour that was there before.
- **A key already recorded is never replaced from here (ADR-047).** A server whose recorded key
  differs from the one it now offers is reported as a conflict and refused, in the UI and the
  CLI alike, with no override and no stronger prompt. From inside the client a rotated key and a
  substituted key are the same observation; only the server's operator can tell them apart, so
  the resolution is a hand edit after asking them, not a button that is always there for the
  one time it should not be pressed.

## Ignore defaults for a new root (2026-09-19)

- **A new root starts with rules in a file, not with none (ADR-048).** `init` and `connect` write
  `.syncrignore` with documented defaults; an existing file is never touched, and `daemon add` on
  a folder that is already a root reports its rules without changing them. The defaults live in
  the folder rather than in the scanner so that they are visible where they apply and a line can
  simply be deleted; the alternative, compiled-in exclusions, hides from the owner exactly the
  decision they most need to see. Both `init` and `daemon add` print what the folder will sync and
  how many paths the rules leave out, because registering is the last moment the size of a folder
  is still a cheap choice: a development folder reached 18 GB and 421k files with nothing in the
  flow suggesting any of it could be left out.
- **Version-control state is excluded (ADR-049).** A live repository's index and pack files do not
  survive two devices writing them at once, and a `.syncr-conflict` copy inside `.git` breaks the
  repository rather than preserving anything; the history is already on its remote. Syncing a
  working tree without its `.git` is the useful half. The line is in the file for anyone who wants
  the other behaviour.
- **Build and dependency output is excluded (ADR-050).** `node_modules/`, `build/`, `target/`,
  `dist/`, `.gradle/`, `.venv/`, `venv/`, `__pycache__/`: rebuilt from the sources beside them and
  usually the bulk of a project folder. The cost is a user who keeps real content under one of
  those names and does not read the file; it is bounded by the rules being directory-only, by the
  count printed at setup, and by the file sitting in the folder they just registered.


## SYN-058 peer discovery decisions (2026-09-19)

ADR-023 and ADR-027 excluded discovery: addresses and fingerprints were exchanged by hand, which
kept the trust model small and left the invite string with no carriage of its own. These decisions
amend that exclusion in one direction only — how a `syncrp1:` invite reaches the other device —
and change nothing about who may read a repository. The design is in
[P2P-DISCOVERY.md](P2P-DISCOVERY.md).

- **An announcement is a route, never a grant (ADR-051).** Discovery datagrams are unauthenticated
  by construction, so they are treated as hints and validated by the checks that already exist: a
  learned address either presents the pinned fingerprint or is refused, the owner still approves
  the joining device, and the passphrase still unlocks locally. Signing announcements was the
  alternative; it would add a key distribution problem to buy a property the pinned session
  already proves a moment later. A forged announcement therefore costs a failed connection.
- **Presence is continuous, an offer is armed (ADR-052).** A responder publishes its label,
  device fingerprint and peer port while discovery is enabled — roughly what a port scan already
  yields — and publishes a folder only while its owner has armed an offer with a stated lifetime.
  A standing directory of every folder a device syncs would be the obvious design and the wrong
  one: it makes the set of things you sync readable by anyone on the link, permanently, in
  exchange for saving a click. Local paths are never published; the label defaults to the folder
  name and is editable.
- **Two networks, two send paths, one datagram (ADR-053).** A tailnet has no broadcast domain, so
  multicast cannot serve it. On a local network a probe is multicast with TTL 1 and every reply is
  unicast to the asker, which keeps an offer's label off the group. On a tailnet the browsing
  device enumerates nodes from local Tailscale state and unicasts the same probe to each, with a
  configured host list as the fallback for any other VPN. The responder is identical in both
  cases. Accepting two transports is cheaper than pretending one covers both and shipping a
  tailnet that silently never discovers anything.
- **An armed window survives a stranger (ADR-054).** `PeerPairing` accepts one introduction and
  stops, which was safe while only the intended device knew where to introduce itself. An
  advertised offer removes that assumption, so a window now records several introductions, bounded
  in number and lifetime, and closes on approval or expiry rather than on arrival. The owner's
  confirmation stays: it is where the fingerprint on two screens is compared, and dropping it
  would make "offered on this network" mean "readable by whoever answered first". An unattended
  short code, proved in the introduction, is the later option rather than the default.
- **No discovery dependency, and the relay is not a directory (ADR-055).** Only syncr speaks this
  protocol, so browser-visible service records buy nothing and an mDNS library would cost a
  dependency plus native-image reflection configuration for interoperability nobody uses. Routing
  offers through a relay was the other tempting shortcut: it would put labels and repository ids
  in front of an operator that [RELAY.md](RELAY.md) promises sees neither.


## Reaching the web interface from another device (2026-09-19)

- **A named proxy origin, never a second bind (ADR-056).** The web interface was reachable from a
  phone on a private network only as a page that could be read and not pressed: behind a local
  reverse proxy every GET worked and every POST was refused, because the origin comparison in
  `WebUi.sameOrigin` knew only loopback. `--ui-origin` names the origin that proxy answers on and
  allows it to change state with a custom header. ADR-061 supersedes the original shared
  cookie design. The bind stays 127.0.0.1 and ADR-020 stands. A `--ui-bind` option was the obvious
  alternative and is the wrong one: it would put a bearer token on a network interface over plain
  HTTP and make the daemon responsible for a transport it cannot secure, while the operator
  already runs a proxy that terminates TLS and decides who reaches it. What the option costs is
  stated where it is set. Anyone who signs in through the proxy has the whole interface.

## SYN-062 sealed offers (2026-09-19)

ADR-052 published an armed offer in the clear and said what that cost: anyone on the link or the
tailnet who asked learned the label, the repository id, the epoch, the bootstrap hash, the device
fingerprint and the address. None of it is secret and none of it is usable without the passphrase
and an approval, which is why it was acceptable — but it was still the reason an offer had to be
short, explicit and per-folder rather than simply available.

Syncany had the same problem with its `syncany://` links, which carry the storage credentials, and
answered it by [encrypting the link with the repository
password](https://syncany.readthedocs.io/en/latest/security.html) and publishing the salt in the
clear, "so you can safely share it using unsecure communication (chat, e-mail, etc.)". Discovery is
such a channel by construction.

- **An offer travels sealed under the repository's passphrase (ADR-057).** The salt is published,
  the invite is not. A device that is meant to join already needs that passphrase to unlock
  anything, so requiring it to read the offer costs the right person nothing and costs a stranger
  everything: what they learn is that a device here is offering something, and not which
  repository, at which epoch, under which bootstrap. This is the ADR-051 rule unchanged — an
  announcement is still a route and never a grant — with less of the route visible to people it
  was not meant for.
- **The label stays in the clear (ADR-058).** Sealing it too would hide which folder is on offer,
  and would also make a browse unreadable until someone typed a passphrase for each device that
  answered. The point of discovery is that a person recognises their own folder on a screen; a list
  of opaque entries is a worse tool that protects the name of a folder whose contents were never at
  risk. A stranger therefore learns that this device offers something called Notes.
- **The key is derived when the offer is armed, not when a datagram arrives (ADR-059).** Argon2id
  at 64 MiB per probe would make every responder a CPU amplifier for anyone who can send a
  datagram. Arming derives once; each reply is an AES-GCM seal, which matters because the invite
  differs per asker. The device id and the label are authenticated but not encrypted, so a sealed
  offer cannot be replayed under another device's announcement or relabelled.
- **A passphrase file is named, never sent (ADR-060).** `peer offer` and `peer browse` take
  `--passphrase-file`, and what crosses the control socket is the path, as it already is for every
  root the daemon opens. `peer offer` falls back to the passphrase file the root was registered
  with, so the usual case stays one command.

## Guarding a published web interface (2026-09-19)

- **The published entrance has its own credential, and it is a password (ADR-061).** Publishing
  the interface and guarding it are one decision, so `--ui-origin` without `--ui-password-file` is
  refused at startup rather than quietly serving the network whatever the token opens. The native token
  stays in the configuration directory. `syncr ui` prints a one-use local code and
  the browser stores a separate session scoped to that origin. The published entrance refuses
  both `?token=` and `?code=`. Request headers select which credentials the server accepts.
  A client claiming to be local still needs a local session or native token. The proxy entrance
  needs a password. The server holds it as an Argon2id verifier with the parameters of ADR-009, checked in constant time and
  throttled to five guesses a minute, because unlike every other syncr secret it is offered to a
  network rather than to a file only its owner can read. A sign-in is a random session in memory
  for seven days: it cannot be forged from the verifier and a restart ends it.

## The daemon's configuration file (2026-09-19)

- **The daemon reads a file, and the command line still wins (ADR-066).** `daemon.properties`
  holds what `syncr daemon start` would otherwise be given every time — whether to serve the web
  interface, its port, the origins that publish it, the file its password is in — and an option
  actually typed overrides the same setting there, while a setting in neither keeps its default.
  The option types carry that distinction: `Integer` and `Boolean` rather than `int` and
  `boolean`, so that `--ui-port 0` means "pick a free one" instead of "nothing was said". The
  alternative, reading the file only when no flags appear at all, makes one flag silently discard
  every setting beside it. `daemon start` forwards only what was typed to the daemon it detaches,
  because the file is the thing both processes agree on and freezing merged values into a
  long-lived process would outlive the shell that typed them. No secret is written: the password
  is named by the file carrying it, as a root names its passphrase file. A malformed value is
  refused at startup naming the file and the key, rather than being silently replaced by a
  default that changes where the daemon listens.
- **The page edits that file and says what a save cannot do (ADR-067).** Settings saved in the
  web interface are written to `daemon.properties`, and the page shows them beside what the
  daemon is running with: a port or an origin cannot move a bound socket, so the honest report is
  that this one waits for the next start. A password is the exception — written to its file, in
  force at once, and every other sign-in ended, keeping the one that asked. The invariant of
  ADR-057 is enforced on the save as well as on the command line, so the page cannot write a
  configuration that the next start would refuse.

## SYN-063 the daemon stays up (2026-09-19)

Eleven commands refused to run while a daemon was up, through one blanket check in the CLI. It was
doing three different jobs and only one of them was real, and the price was paid in the place it
hurts most: adding a folder to a device that is already syncing meant stopping the thing that
syncs.

- **One writer per root is the rule; "stop the daemon" was never the rule (ADR-062).** ADR-020's
  one coordinator per root is enforced where it belongs — H2 refuses a second opener and the engine
  reports it as `RootAlreadyOwned` — so a second process is already stopped by the database rather
  than by a check in a front end. What the check added was a friendlier message, for a much larger
  set of commands than the ones that open anything.
- **Enrolling and introducing never touched the daemon (ADR-063).** `peer enroll` writes one
  descriptor into a folder that is not a root yet and that `create` refuses if it already has
  state; `peer introduce` reads that descriptor and talks to the other device. Neither opens a
  repository or writes a file the daemon owns. The check is gone from both.
- **Joining asks the daemon instead of displacing it (ADR-064).** A join does open the repository,
  so when a daemon is running it is the one that should do it: it already holds the installation
  identity and the trust store the join has to meet the other device with, and it can host the new
  root the moment the join finishes. `peer join` through a daemon therefore replaces three commands
  with one, and the offline path stays exactly as it was for a device with no daemon. This is the
  same move SYN-057 made for pairing, for the same reason.
- **A join through a daemon names a passphrase file (ADR-065).** Not a prompt: the daemon reopens
  that root at every start, so a secret it cannot read again would leave the folder stopped at the
  next restart. Refusing with that reason is better than joining once and failing later, and it
  matches what `daemon add` has always required.

The relay verbs and `peer backend` still ask for a stopped daemon. They are the same shape as
`peer listen` — configuration the running daemon holds and would not notice — and the same
treatment applies, through a control command that writes and reloads. They are not done here.

## A momentary refusal is not a reason to stop (2026-09-19)

Every private file syncr writes — the epoch anchor, peer configuration, the incarnation marker —
lands through one atomic replace, and that replace treated every refusal as final.

- **A replace that can be refused by somebody else's handle is retried (ADR-068).** Replacing a
  file on Windows fails with `AccessDeniedException` while any handle to the target is open
  without delete sharing, and a virus scanner or a search indexer opens files it has just seen
  written. The refusal is real and momentary; the response to it was to stop, which turned a
  scanner glancing at an epoch anchor into "cannot preserve local epoch anchor; refusing to
  continue". The replace now waits it out, bounded at ten attempts over half a second, and ends by
  reporting the original refusal rather than one of its own. Only a refusal is transient: anything
  else is reported at once and unretried.
- **POSIX is not retried at all (ADR-069).** A rename over an open file is not refused there, so
  there is nothing to wait for and an `AccessDeniedException` means what it says: waiting would
  only delay a report that is already correct. That makes the retry a property of the filesystem
  rather than of the caller, and the tests drive both answers on either platform.

## Sharing and adopting a folder from the web interface (2026-09-19)

Discovery gave the terminal a way to share a folder on one computer and take it up on another
(SYN-059/SYN-060). The web interface had none of it: it could show an invite for someone to
transcribe, which is the carriage discovery exists to replace.

The control verbs it would have driven ask for two things a browser cannot give. An offer travels
sealed under the repository's passphrase, and every verb names a passphrase *file*, because a path
is the only kind of thing that crosses a control socket. And of the three steps a person runs to
adopt a folder, only the last has a control verb at all.

- **The interface calls into the daemon rather than writing a secret out (ADR-080).** It runs
  inside the daemon's own process, so "the side that needs the secret reads it" is satisfied by a
  method call. The alternative was to write the characters from a form field to a temporary file
  and name that file in a control command, which would put a repository passphrase on disk outside
  the owner-only secrets directory, with a lifetime nobody owns, purely to keep one code path. The
  additions are three methods and are the same work the verbs do, entered one step earlier; the
  verbs themselves are untouched, so the terminal's behaviour is exactly what it was.
- **Adopting is one call, not three new verbs (ADR-081).** `peer enroll` and `peer introduce` stay
  daemon-free on purpose — enrolling writes one descriptor into a folder nobody is hosting, and
  introducing opens no repository — so giving them control verbs would widen the vocabulary for a
  CLI that does not want them, and would add a second way to do what already works offline. A form
  is submitted once, and half an adoption is a state a page cannot show, name or clean up, so the
  page lands both steps or leaves nothing it has to explain.
- **The join is a separate, deliberate click (ADR-082).** Between the introduction and the join
  sits the owner of the other device comparing the fingerprint. Folding the join in would have
  turned that comparison into a spinner. So the adopt form stops at "waiting for approval" and
  prints the fingerprint it introduced as; the approving screen is the pending list that already
  existed, reached by the confirm endpoint that already existed. The interface adds no approval of
  its own, and every adoption it starts is visible and revocable from the CLI.
- **Waiting, offline and refused are three answers (ADR-083).** They look identical in a progress
  bar and mean opposite things: a closed window is worth retrying in ten seconds, a refused
  identity never is. A connection nothing answers is reported as offline rather than as a refusal,
  because a pairing socket that is not listening and a device that has gone to sleep are the same
  thing to the person reading the screen.
- **An adopted folder's passphrase is stored only once it is wanted (ADR-084).** It goes to the
  same owner-only secrets file `New sync` writes, because the join registers this root and the
  daemon reopens it at every start (ADR-065) — but only after the introduction has landed. An
  attempt that never reached a window leaves an enrollment descriptor, which the terminal can
  finish or delete, and not a repository passphrase for a folder that may never become a root.

## SYN-064 the rest of the peer configuration stays up (2026-09-19)

SYN-063 left `peer listen`, the relay verbs and `peer backend` asking for a stopped daemon, and
`peer listen` said why: it wrote the file and the running daemon never looked at it again. All
three are owner-only configuration the daemon holds in memory, so all three now go through it.

- **A control command per change, writing and reloading (ADR-070).** `peer-listen`,
  `peer-relay-add|remove|enable|disable`, `peer-backend` and `peer-forget` join `peer-discover`:
  the daemon writes the configuration and rebuilds the peer runtime, so the change is live when
  the command returns. With no daemon running each command writes the same file for the next
  start, and neither path is the special case. Secrets travel as paths — a credential file, a
  passphrase file — as the control vocabulary already does for every root the daemon opens.
- **The checks moved with the command (ADR-071).** `peer relay add` verified the operator's
  signature, the device, the repository, the paired peer and the expiry before writing anything.
  Those checks are now `RelayRoutes` in the engine, called by the command offline and by the
  daemon online, because a check that lived in only one of them could be walked around by starting
  or stopping a process.
- **A live change costs the sessions this device holds (ADR-072).** The runtime owns the listener
  and every peer session, so reloading it closes them — dialled and accepted alike — and the
  dialer opens them again about a second later. That is the honest description of what these
  commands do, and it is what the documents now say: a listener that moves stops answering on the
  port it left at once, and a relay credential decides the connection made after it rather than
  the one it replaced. A listener that cannot be bound puts the previous address back rather than
  leaving a daemon with none.
- **A backend is attached by handing the root over (ADR-073).** Attaching opens the repository,
  and one writer per root holds inside the daemon exactly as it does between two processes, so the
  daemon stops hosting the folder for the length of the attach and hosts it again — with the new
  destination — when it finishes, registering the passphrase file it will need at the next start.
  A folder it already hosts keeps the spelling it was registered under: the daemon keys roots by
  path, `/tmp` is a symlink on macOS, and the resolved name added beside the other one would host
  the same folder twice over one database.
- **`daemonMustBeStopped` is gone, and what refuses is a lock (ADR-074).** Nine of the eleven
  commands it stopped never opened anything. What is left is `peer add`, which reads the
  repository and writes the trust store: a running daemon holds both, so the refusal comes from a
  lock rather than from a rule in front of it, and the documents point at the daemon's own pairing
  path — `peer accept`, `peer pending`, `peer confirm` — instead of promising a message.
- **Which lock answers was measured, and it is not always the database (ADR-075).** Driven against
  the installed binaries: on a backend root a second process is refused exactly as ADR-062 says,
  with "state at … is owned by another process". On a peer-retained root it was not — a second
  `syncr` read the history of a folder the daemon was hosting, and completed a `peer add` on it,
  while H2 held the same file open in the daemon. What refused that same command on a device whose
  daemon had a peer runtime up was the trust store's exclusive lock ("peer trust store is already
  open"). So the protection claimed for P2P roots is the trust store's, not the database's, and
  why H2's refusal does not fire for a peer-retained root deserves its own work item. Nothing here
  makes that weaker: the commands this change moves into the daemon no longer open anything from
  outside it.

## ADR-076 — Local transport consent and optional macOS passphrase lookup

Require an HTTPS origin for browser access through a proxy. The daemon still
listens on loopback. A proxy terminates TLS and forwards to this local listener.
The CLI now requires a local `--allow-insecure-ftp` acknowledgement at setup,
including when importing an invitation. Existing configured FTP folders retain
their provider choice. The UI already requires explicit FTP opt-in.

An operator can select an existing macOS generic password via a dedicated,
nonsecret reference file. The same reader runs in the CLI and the daemon.
The keychain item remains operator-managed. Lookup failure stops opening the
folder, and the share command refuses to embed such a reference. The option
does not change repository format, provider credentials or the UI's default
file storage. Use the same or newer client on this device after opting in.

## ADR-077 — Reserve startup and repository administration for the local dashboard

The existing dashboard can be published through an authenticated proxy. A
signed-in remote user can operate sync, but changing the login registration
affects future sessions on the host. Exporting a recovery kit or retiring a
device also carries consequences beyond a single sync.

Keep the new startup, provider authorization and administration routes on
the local dashboard. Enforce that distinction in the daemon before dispatch,
including for reads. The browser sends a login mode and the installed client
chooses the platform helper. Turning off login startup leaves the current
daemon running. Quitting the icon and stopping sync are separate actions.

WebUiTest checks local settings and rejection through the published origin.
LocalAdminTest exercises registered folder recovery, retirement and migration.

## ADR-085 — Secrets stay outside every synchronized folder

Whatever lies in a synchronized folder is published, and its history keeps it.
A passphrase stored there reaches everyone who can read the folder, and a new
passphrase is the only repair. Setup therefore checks the configuration
directory and every secret file it is told about against all registered folders,
and a new folder against every secret already in use, before writing anything.

Real locations are compared, not spellings: links are followed, and names that
do not exist yet are compared by the volume's rules for case.

A folder that an earlier version registered this way keeps syncing with a
warning. Stopping it would not take the secret back, and could leave a device
silently out of date. New setups are refused, and so is a command that names a
misplaced file which is not already registered.

`~/.ssh/id_*` counts as a secret for an SFTP location without a named key, since
those are the keys the connection tries. Host-key and trust files do not count.

PathContainmentTest covers the comparison, SecretPlacementTest the rule, and
SecretPlacementCliTest the commands.

## ADR-086 — Collision names depend on the repository path only

Accepted 2026-12-26. Governs NS-03 in
[STATE-MACHINES.md](STATE-MACHINES.md).

When a volume joins the names of two repository paths, the path that sorts first
by its UTF-8 bytes keeps the name. Every other gets
`name.syncr-collision-<suffix>`, where the suffix is the first 16 hexadecimal
digits of the SHA-256 of its repository path. Directories follow the same rule.

NS-03 used to order the siblings by version id and to put that id in the name.
Every edit creates a version, so saving one file could swap the two names on every
device while an editor had one of them open, and changed the long name each time.
Paths do not change with an edit, and every device knows them, so the names now
stay the same without any state shared between devices.

Alternatives:

- **Keep the first assignment in the repository.** It would survive a new sibling
  too, but needs a format change and a rule for two devices that assign at once.
- **Keep it in the local state.** Devices, and a restore on a new machine, would
  disagree about which file has which name.
- **A counter as suffix.** Shorter, but it depends on the other siblings, so adding
  one would rename the rest.

What it costs: a new sibling that sorts first takes the short name, and deleting
the holder gives it to the next. The 64 bits of the suffix only have to tell apart
siblings that differ in case or normalization; if a name is taken all the same, it
is reported and nothing is overwritten. The suffix also lets a scan recognise a
generated name, so a user's own file with `.syncr-collision-` in its name is
synchronized like any other.

Compatibility: neither the repository format nor the local database changes. A
folder that already has names in the older form gets the new ones at the next apply.

## ADR-087 — A synchronized folder and a local repository stay apart

A repository stored inside a synchronized folder is published as if it were the
person's files. Publishing adds objects to it, so every pass finds something new
and the repository grows without end. A folder inside a repository mixes files
with objects that syncr lists, verifies and writes. Setup therefore refuses both,
in either order and against every registered folder, before writing anything. It
uses the comparison of real locations from ADR-085.

The repository lives in a directory of its own beneath the chosen location, so a
folder beside that directory is fine: a disk can hold `notes/` and the repository
of `notes/`. A symbolic link in the folder that leads to a repository elsewhere is
fine too, because a scan does not follow it.

A folder that an earlier version set up this way keeps syncing with a warning, and
leaves its own repository out of synchronization. The objects published before
stay published until the repository moves away; the folder then publishes their
absence. Without this a deletion on another device would also be applied to the
repository itself. A folder that contains the repository of a different folder
only gets the warning: it may be the only backup of that repository, and leaving
it out would end that backup without anyone deciding to.

syncr sees only the filesystem provider's directory. A server on the same machine,
or a cloud client that mirrors its storage into a synchronized folder, cannot be
detected.

StorePlacementTest covers the rule and existing folders, StorePlacementCliTest the
commands.

## ADR-088 — A whole restore is the latest known state, or says it is not

A restore used to poll, drop the result and write whatever was indexed. With one
object missing from the newest commit it returned the previous file and reported
success. It now stops before writing when discovery left a gap, and
`--allow-incomplete` restores the older state with the gaps in the report.

A storage that does not answer stops it too. That is not proof that something is
missing, but nor can the state be called the latest, and someone recovering files
is the last person who should have to guess. The restore stays one option away,
which matters for a folder that keeps its own history: it can be restored with no
storage at all. Continuing with a warning was rejected because a script reads the
exit code and not the warning. A filesystem storage whose disk is not mounted
lists as empty rather than failing, so an empty listing where commits are known
counts as no answer.

A device that syncs peer to peer and is off is not a gap. Nothing announced a
change, and treating every absent device as one would make the option a habit.

A refused commit counts, because its author's changes are not in the result, and
the option is the way past it. Commits of a retired device after its fence do not
count: the members decided to leave them out, and a removed device must not be
able to stop everyone else's restores.

An object that differs from the hash its commit names leaves the commit waiting,
wherever the object is in the commit. Refusing for a damaged index page made the
loss permanent after the storage was repaired.

RestoreCompletenessTest covers the engine, PeerReplicationTest the peers,
FolderCliTest both command paths and LocalAdminTest the page's request.

## ADR-089 — Edits of a file and its conflict copies are successive commits

A commit holds one operation per path, and an operation is identified by path,
author and sequence. A file and its conflict copies are versions of one path, so
edits of several of them cannot share a commit. One publication therefore makes
as many commits as the most edited path needs, with successive sequences. The
format does not change, and every existing client reads them as ordinary commits.

All parents are read before the first of these commits, so the edits stay
concurrent whatever their contents. An edit of a copy also leaves alone a version
of equal content that another file in the folder shows. Without that rule, a file
given the copy's old content would lose its version to the edit of the copy, and
only when a crash fell between the two commits.

Nothing records that commits remain. The edits are on disk until they are
published, so the run that finishes an interrupted commit captures the folder
again in every case. It publishes the copies that remain and any other change made
since, and a single `syncr sync` after a crash is therefore complete.

ConflictCopyEditsTest covers the combinations, the crashes, the watcher, the
daemon and a folder with a backend and peers. PeerReplicationTest covers a folder
with peers alone, and SyncrCliTest a single `syncr sync`.

## ADR-090 — A pause lasts until it is lifted

A person pauses a folder to decide when its edits leave the device. A pause that
ended with the daemon would publish them at the next login or upgrade, with nobody
there to object. The pause is therefore saved, and only `resume` lifts it.

It is a file in the folder's `.syncr` directory rather than an entry in the
registry of folders. Removing a folder clears its registry entry, and adding it
back would then publish what the pause was holding. The file is read before any
worker starts, without a daemon too. A version that predates it ignores it and
synchronizes the folder.

An explicit sync still runs on a paused folder, once. The web page offers it for
all folders, and the command names what the person wants done now. Refusing it
would leave resuming and pausing again as the only way to send one change.

A paused device keeps answering its peers, because what they fetch was published
before the pause and withholding it protects nothing. It does not fetch from them.

PauseTest covers the workers, reopening and the daemon, PeerPauseTest two connected
devices, and FolderCliTest the commands.

## ADR-091 — The application stays under Apache-2.0 and the relay moves to AGPL-3.0

Superseded by ADR-093. The proposed AGPL relay was never distributed outside the project.
The client and its storage SPI retain Apache-2.0. Earlier releases keep their original license.

## ADR-092 — Every device signs its history

Devices of a repository share one passphrase, so encryption proves that a member wrote
a commit, not which one. Any member could publish as another device. Roles, audit and
offboarding need that proof, and it cannot be added to history afterwards. No version
is in production yet, so every record is signed from the first stable format rather
than reserved for later. Format 1 is not read any more.

An actor's identifier is the hash of its Ed25519 public key, and each record carries
the key and a signature. A reader needs nothing else to check a record: no list of keys
to distribute, no order in which to receive it, and no first use to trust.

| Alternative | Why not |
| --- | --- |
| Reserve a flag and sign in V2.0 | Two kinds of history to support for good, and the unsigned part can never be attributed |
| Keep random identifiers and publish a key list | The list needs its own trust, distribution and conflict rules before the first commit can be checked |
| Reuse the key that identifies a device to its peers | A folder without peers has none, and one key for all folders would link repositories that share nothing |

The signature costs 96 bytes in objects that are padded anyway, so nothing grows on the
storage. An actor that recovers from a lost or rolled-back state gets another key, as it
already got another identifier.

The same change makes a rule of FORMAT.md section 11 true. A commit from a later format
was recorded as invalid, which is final. It now waits, the device stops publishing
without losing its local changes, and both end when a version that reads the commit runs.

Who may write, and who may retire whom, is still decided by the passphrase alone. A
device list signed by an owner, and reading rights per device, are V2.0 work.

SignedRecordTest covers every kind of record, SignedHistoryTest and PeerHistoryTest what
a device does with forged and later commits, and StateStoreTest the key's life.

## ADR-093 — The relay is closed and free, and lives in its own repository

Supersedes ADR-091 for the relay. The application keeps Apache-2.0, with its storage SPI,
format, protocol and documentation.

The client implements the public [wire contract](RELAY.md) independently and uses
`TestRelay` for integration tests. A clean checkout builds without the relay implementation.
Anyone can implement the protocol. The distributed relay binary has separate
[license terms](RELAY-OPERATOR.md#license).

## ADR-094 — The modules are published as libraries on Maven Central

Superseded by ADR-095 for the place. Maven Central keeps version 0.4.0.

Other programs, separate services and storage providers need the engine without a copy of this
repository. Each release publishes its modules under `io.fginc.syncr`, except the command line
and the web interface, which are programs.

They carry no promise of compatibility before 1.0. The engine was written for the application,
and the projects that use it will show which entry points deserve to be kept stable. The storage
SPI keeps its own major version.

| Alternative | Why not |
| --- | --- |
| GitHub Packages | Asks for a token, even to download a public library |
| Build other projects inside a checkout | Ties their build and their version to this one |
| One small library with a stable interface first | Nobody uses it yet, so its shape would be a guess |

A version on Maven Central stays there for good, so the libraries are the last step of a release.

## ADR-095 — The libraries are attached to GitHub releases

Supersedes ADR-094 for the place where the libraries are published. The modules and the absence of
a compatibility promise stay the same.

The projects that use the libraries today are our own. Maven Central asked for an account, a token
to renew, a signing key and a registered namespace, and nothing published there can be corrected.
A release already has a signed manifest and needs none of these. Gradle reads the JARs and their
dependencies from it without an account.

The cost is a longer repository declaration, and no direct support for Maven. If other projects
come to depend on the libraries, Maven Central can be used again under the same names.

## ADR-096 — A device gives up only what it uploaded itself

Status: Accepted 2026-12-29, implemented in part. [SYN-031](security/SYN-031.md) keeps physical
deletion disabled until the rules below are in place and tested.

In place: borrowing is refused by writers and readers, commits and checkpoints are numbered
without gaps, an abandoned number is used again, and every device writes checkpoints of its own
history, which online folders read in place of commits. Not yet: hybrid and direct folders
reading a checkpoint in place of commits and passing it on, the record that ends a retired
history, the cleaning request, and deletion itself.

A repository only grows. Every commit and checkpoint is a root, so the collector finds only the
remains of failed uploads. SYN-031 refuses deletion because no listing is a list of devices, and
because neither a delay nor the agreement of the devices one can see stops an unseen device from
publishing.

This decision removes the need for that list. **Only the device that uploaded an object decides
that it is no longer needed.** It alone knows its unfinished publications, and one lock on its
folder orders its publications and its cleaning. An object that a device cannot account for is
never deleted.

### Rules

1. **Borrowing.** A commit reuses the objects of its own author only, from a version whose
   content that author still keeps. No other device can then depend on an object its owner gives
   up.
2. **Checkpoint.** A checkpoint describes the history of one author, up to one of its commits.
   It keeps the record of every version (path, parents, vector, digest) and the manifest of
   those whose content is kept. It replaces the commits it covers, so ancestry, conflicts and
   deletions stay provable for a device that returns after years, without any change to the
   merge rules.
3. **What can be given up.** Content that a newer version has replaced for longer than the
   retention period, provided a current version that descends from it has been read back in
   full. Current versions, both sides of a conflict and the records of deletions always stay.
4. **Order.** Index, look for a new epoch by its name, decide, write the checkpoint, read it
   back, then delete. The checkpoint comes first, so an interruption leaves objects behind and
   nothing else.
5. **Identity.** Checkpoints and commits of an author are numbered without gaps. Before it
   publishes, writes a checkpoint or resumes deleting, a device looks for its next numbers by
   name. A record it does not remember means that its state was rolled back: it stops and takes
   a new identity. The root of every checkpoint therefore stays on the storage.
6. **Retired devices.** A retirement first opens the new epoch, then asks for the retired
   device's next commits and checkpoints by name until there are none, and only then records
   where its history ends. A checkpoint that covers more is refused. Any member may then write
   the checkpoint of the retired device and clean up after it. Until that end is recorded,
   nobody cleans.

### The objections of SYN-031

| Case | Answer |
| --- | --- |
| No reliable list of devices | None is needed. Each device answers for its own objects |
| Objects uploaded before a first commit | Nobody else can account for them, so nobody deletes them |
| Device offline with pending edits | It borrows only from itself. Its parents' records are still there, so its edit merges or conflicts as usual |
| Device retired in the meantime | It finds the new epoch by name and stops. What landed before is inside the recorded end of its history |
| Two devices clean at once | They delete different objects, or the same ones of a retired device |
| Interrupted at any point | The checkpoint is complete before the first deletion. Repeating a deletion is harmless |
| Listing that hides or delays records | A device that misses a record waits for it. It never deletes because something is absent |
| Rolled-back device | It finds its own later records by name before it acts |
| Exact names hidden as well | Not covered together with a rollback or a retirement. A storage that lies about names can also destroy its data |

### What is freed

At the default object size, publishing one small edit costs three objects of 1 MiB: data,
changeset and commit. The checkpoint replaces the last two, so cleaning frees about two thirds
of the cost of small edits while keeping every version. The retention period then frees the
content of older versions. An object that packs several files goes only when none of them is
kept.

Not freed: remains of a device that lost its state before it published, history of a lost device
until it is retired, checkpoint roots, and version records. Re-creation remains the way to
reclaim those.

### What a person sees

"Keep everything" stays the default and deletes nothing. The other choices keep replaced content
for 30 days, 90 days or 1 year. Cleaning is started by hand, with a preview that separates the
space freed without losing a version, the space freed by giving up versions older than the chosen
period, and the space that waits for other devices, each by name. One request serves every
device: it is a signed record, and each device cleans its own history when it reads it, after its
own checks.

### Refusals

| Situation | Behavior |
| --- | --- |
| Storage without deletion (S3 and Google Drive adapters today) | Refuse, and offer re-creation |
| Exact names not visible at once (Google Drive searches for them; a folder that another program synchronizes) | Refuse where the adapter knows. Everywhere else, wait 24 hours after a retirement, which is a precaution and not a proof |
| Retired device on a storage that can overwrite a name (FTP) | Refuse to clean up after it, because two retirements could replace each other |
| Unfinished publication, commit waiting or refused, damaged current version, new epoch, re-created repository | Refuse until it is settled |
| Folder with direct devices | Refuse to delete until retained stores apply the same checkpoints. Such a device already reads them, passes them on and does not deliver covered commits again |

### Format

Checkpoints cover one author and gain a subject, a number and versions without content. Their
names become `checkpoints/<actor>/<number>`. The end of a retired history moves out of the
membership record into a record of its own. A commit that borrows from another author is
refused. An abandoned sequence number is used again, since its commit was never sent. The
cleaning request replaces maintenance intents and acknowledgements. These changes come before
the format is frozen.

To tell whose data a commit uses, a reader needs neither a list nor another request: the name of
an object ends with a tag of the device that uploaded it, which only members can check.

The new commits and checkpoints carry a mandatory flag instead of a new format version. A folder
created by syncr 0.4 therefore continues in place, with nothing to create again. Its older
commits may borrow and may miss a number, and they stay accepted; the rules hold from the first
commit that carries the flag. A checkpoint states from which commit on its author uses only its
own data, so that cleaning knows which versions predate the rule. A device still on 0.4 stops
publishing in such a folder, says that it must be updated, and keeps its edits. Checkpoints that
0.4 wrote cover several authors and are not read, since the commits they cover are still there.

The last commit that a checkpoint covers stays on the storage. A device that is behind then sees
that its author published more than it has.

The cost is upload. The first edit of a large file on another device sends the whole file again,
and the storage can hold one copy per device that edits it.

| Alternative | Why not |
| --- | --- |
| Wait for a delay or for agreements | A commit prepared after the agreement loses its objects. A perfect list of devices does not change that |
| Open a new epoch for each cleaning | Every device must republish pending work, and a commit already accepted by one member can end up outside |
| Declare which objects are borrowed | The declaration can arrive as late as the commit |
| Drop the records of old versions | Readers could no longer prove that one version replaced another |

`ReclaimModelTest` explores every order of steps in small scopes, the largest of which have
three devices, four commits or three checkpoints, with a retirement, a restored backup or both.
It finds no loss, and finds one as soon as any of the rules on borrowing, order, epoch, end of
history or identity is removed. It models one path and one retirement, and trusts reads by exact
name. It does not model two running copies of one device, two simultaneous retirements, direct
devices, or the implementation.
