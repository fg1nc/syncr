# syncr roadmap

## Release plan

This plan governs upcoming work. The original implementation plan follows for
protocol requirements and engineering rationale. Milestones do not change
VERSION or publish packages.

### Offers

App versions and offers are separate. Everyone runs the same application.

| Offer | Includes | Opens |
| --- | --- | --- |
| **Community**, free | The whole application, including bulk change review, dated restore, every provider, and a free relay to host yourself | V1.0, with test versions before |
| **Pro**, paid | Community plus a hosted relay. Hosted storage and SmartSync are candidates | V1.2 |
| **Business**, paid | Pro plus SSO, roles, fleet policy and audit | V2.0 |

A user who stops paying returns to Community with files, history and keys
intact. The [guarantees](docs/OPEN-CORE.md) apply to every version.

### Versions

From V1.0 on, a milestone carries the number of the version that ships it. The
steps before it have no number. Test versions published until then count on
their own: 0.2.0, 0.3.0 and so on, up to 1.0.0.

| Milestone | Exit criteria |
| --- | --- |
| Before 1.0 — Packages and installation | Verify the signed Windows package. |
| V1.0 — Stable Release | Complete the four-week pilot and the installation checks, and verify the standalone Community build. S3 and Google Drive are qualified or labelled experimental. |
| V1.1 — Community storage and reach | Reclaim storage safely, support S3-compatible services and run peer folders on Windows. All free. |
| V1.2 — Pro opens with hosted services | Decide on hosted storage first. Then two devices on separate networks pair and sync through the hosted relay, on every platform Pro claims to support. |
| V1.3 — SmartSync for Pro | Prototype on-demand files and record a go or no-go decision per platform. Build entitlements only after a go. |
| V2.0 — Business | Two or three pilot companies confirm the needs before design starts. |
| Later — Waiting for demand | Public SDK, signed extensions, MultiCloud and a free local hook. No version planned. |

P0 blocks the named milestone. P1 covers planned deliverables. P2 and P3 can
move without delaying a release.

### What drives the order

- **Identity before the freeze.** V1.0 freezes the repository format. Devices
  share one passphrase, which cannot prove which one wrote a change. Business
  roles and audit need that proof, so all history is signed with the key of
  each device before V1.0. V2.0 adds the device list signed by an owner.
- **Space before paid storage.** Physical deletion is disabled and a
  repository only grows. Safe reclamation comes before hosted storage and
  before any retention policy.
- **Services before paid code.** Hosted services check access on the server.
  The [plugin proposal](docs/PLUGIN-ARCHITECTURE.md) no longer blocks V1.0.
- **Scope before the relay.** The relay is live-only and needs both devices
  online. Confirm with freelancers and small teams whether it is enough.

### Open decision

- Whether Pro includes hosted storage, and its price.

Keep the beta soak, compatibility freeze, recovery evidence and release
ownership together. Review any open nightly failures before declaring Community
stable.

## Original engineering plan

Draft 2 · 2026-09-14 · Planning document, not a claim of implemented functionality. Revised after the 2026-09-14 roadmap review.

## 1. Product objective

Build a Java client that continuously synchronizes a local folder with other clients using any storage backend that satisfies a small object-storage contract. Each client owns its own embedded database, performs encryption before transfer, and can work offline. The provider stores opaque objects and needs no syncr-specific server, database, locks, or coordination service.

syncr is zero-trust in one precise sense: **zero trust in remote storage**. Authorized local clients and installed plugins remain trusted. All planned requirements are mapped to delivery milestones below; the [decision register](docs/DECISIONS.md) identifies defaults that can change before format freeze.

## 2. Requirements and completion evidence

| Requirement | Planned behavior | Milestone and evidence |
| --- | --- | --- |
| Java application | Java 25 baseline, Gradle multi-module build, CLI and background daemon; packaged runtime for users | M1 builds on Linux/macOS/Windows; M8 packages install and upgrade |
| Live folder synchronization | Recursive watcher, debounce, persistent queue, startup and periodic scans; upload new and changed file bytes | M4 watcher-loss and restart scenarios converge |
| Bidirectional data sync | Download, authenticate, reconstruct and safely apply remote file bytes and metadata | M3 manual two-client sync; M4 automatic sync |
| Regular remote checks | Poll committed records with jitter/backoff; optional cursor/longpoll acceleration | M4 detects offline changes without local activity |
| Vector-clock synchronization | Per-path version vectors, repository discovery history separately, explicit conflict resolution | M0 executable model examples; M3 all tested event delivery orders preserve concurrent versions and converge |
| Local database | H2 inventory, applied state, version graph, chunks, transfer journals, conflicts, checkpoints | M1 durable schema; M3 crash recovery; M7 rebuild from remote |
| Arbitrary storage through plugins | Small streaming object API; filesystem reference, SFTP, WebDAV, FTP/FTPS, Dropbox | M2 reference; SFTP (SYN-036); M5 WebDAV; M6 FTP/FTPS and Dropbox |
| Constant-size remote chunks | Every persisted syncr object is exactly B bytes, default B = 1 MiB per [FORMAT.md](docs/FORMAT.md), including padded metadata/commits and packed small segments | M2 wire-format boundary tests; M6 provider conformance matrix; M8 amplification benchmarks |
| Unreadable remote repository | Client-side authenticated encryption for content and metadata; opaque object names; explicit leakage model | M2 adversarial tests; M8 independent security review |
| Syncany inspiration | Study architecture, document differences, implement a new format | M0 design comparison and source links |
| Work tracked on GitHub | Design documents, milestone-based issues, project board and dependencies | This planning delivery |

## 3. Scope and release ladder

**M2 demonstrator:** one client can initialize an encrypted repository, upload a directory through the filesystem backend, and restore it byte-for-byte. This does not yet satisfy multi-client sync.

**M3 manual alpha:** multiple clients perform explicit sync, preserve edit/edit and edit/delete conflicts, and recover interrupted transfers and local application.

**M4 core MVP:** bidirectional automatic sync, watcher plus full scans, remote polling, H2 state, encrypted fixed-size objects, conflict handling, restart recovery, filesystem backend. CLI only; one repository per managed root, one local owner process per root. Multiple roots may be configured with independent state.

**M6 provider alpha:** all requested storage families are available: WebDAV, FTP/FTPS, and Dropbox. The complete provider list therefore arrives with M6, not with the core MVP.

**M8 beta / M9 v1:** history and restore, clean-client recovery, repository re-creation for export and migration, a reviewed physical-reclamation protocol, controlled maintenance, documented portability, signed distributions, security review, and a sustained real-world soak. v1 requires all release gates, not merely feature completion.

**CLI and desktop track** — [Delivery plan and acceptance scenarios](docs/CLI-DESKTOP.md). The proposed M8 extension covers folder commands, service ownership, desktop controls and login on all three platforms. Its estimate is separate from the original beta budget.

Deferred beyond v1: mobile clients, collaborative text editing, automatic semantic merges, cross-repository deduplication, hostile-plugin isolation, multi-provider replication, server-mediated push, bandwidth shaping for traffic anonymity, selective subfolder sync, online concurrent garbage collection, and transparent syncing of open application databases. S3/Azure/Google Drive can follow through the SPI, as SFTP did (SYN-036). First-class rename identity and efficient packing are separate format-aware enhancements, not prerequisites to safe rename-as-delete/create.

## 4. Architecture and technical baseline

Use Java 25 with pinned dependencies and lockfiles; [SYN-004](docs/probes/SYN-004.md) records runtime and dependency validation. Keep the pure synchronization model independent of JDBC, filesystem APIs, provider SDKs, and CLI parsing. Use H2 with explicit commit synchronization; the SYN-004 durability/migration comparison retains HSQLDB as a probe-only alternative. Do not maintain both engines in v1.

Proposed Gradle modules:

```text
syncr-model             version vectors, versions, conflicts, pure reconciliation
syncr-format            fixed-size encoding, authenticated metadata, manifests
syncr-crypto            reviewed primitives, key derivation, key handling
syncr-state-h2          JDBC repositories, migrations, outbox/inbox/apply journal
syncr-filesystem        scans, watcher, safe staging and apply
syncr-engine            orchestration, durable state machines, scheduling
syncr-storage-spi       versioned provider contracts and capability descriptions
syncr-storage-local    reference backend
syncr-storage-webdav   WebDAV backend
syncr-storage-ftp      FTP and FTPS backend
syncr-storage-dropbox  Dropbox backend
syncr-about            what syncr and syncr-relay answer to --version
syncr-cli              commands (picocli, ADR-021), daemon lifecycle, status and diagnostics
syncr-testkit          deterministic simulator and provider conformance tests
```

Plugins use `ServiceLoader` discovery, explicit compatibility ranges, and trusted installation. A plugin receives only encrypted object bytes plus its own connection credentials through the SPI; same-process execution is not a security sandbox. [Java ServiceLoader](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/util/ServiceLoader.html)

The architecture has two independent trigger paths: watcher/scanner → snapshot → durable outbox → upload, and polling → durable inbox → reconcile → staged download/apply. A serialized coordinator per root makes decisions, while bounded I/O workers perform streaming transfers. No network call or long file hash runs inside a database transaction.

One daemon per user session hosts every configured root, with one coordinator and one database per root. The CLI drives it over an owner-restricted Unix-domain socket; named pipes are not implemented and this channel never opens a TCP port (ADR-020). The separate web UI uses authenticated loopback HTTP (SYN-037).

## 5. Non-negotiable protocol rules

- **Causality:** distinguish the version actually represented by local bytes from remotely indexed history. A local edit descends from its materialized version, not from a merged repository progress clock.
- **Conflicts:** retain every path head not superseded by validated parent ancestry. Vector comparison is necessary but not sufficient to discard a sibling, especially when an actor edits different conflict copies. Concurrent edits and deletion/edit races stay recoverable. A stable identifier can order conflict presentation; it must not discard losing content. Concurrent versions with identical content and attributes present as one head whatever their parents, and the next edit names all of them as parents; concurrent tombstones present as one absence. When a tombstone conflicts with a content version, the content version keeps the normal path.
- **Publication:** persist exact ciphertext before transfer, upload referenced data and metadata, then publish an immutable commit. Readers wait for authenticated complete dependencies. Duplicate delivery and ambiguous write outcomes are normal recovery cases. Only commit-root publication is serial per actor; data objects of queued commits keep uploading.
- **Remote assumptions:** completed writes eventually become retrievable and discoverable on a functioning provider. There is no required CAS, rename, ordered listing, trustworthy timestamp, or shared lock. Permanent omission prevents liveness and must be reported. Discovery cost is part of the format: ADR-019 buckets bound targeted recent-directory work, while complete correctness still requires pagination, new-actor detection and periodic full repair; the current daemon's exact probe/full-pass costs are recorded in [the SYN-004 model](docs/COST-MODEL.md).
- **Local state:** watcher events are hints; incomplete scans cannot infer deletes. Filesystem replacement and JDBC commit require a recovery journal because they are not one atomic transaction.
- **Object format:** choose a single immutable wire size B per repository. Fixed framing, AEAD tag, encrypted payload length and padding fit inside B. Large manifests are paginated; several small segments pack into one data object; commits still occupy full objects. Packing is decided in M0 and implemented in M2, not retrofitted later.
- **Deletion:** encode tombstones as versions. Keep them and their causal context through the MVP. Never use absence from a listing as a user deletion.
- **Security:** encryption provides confidentiality and tamper detection, not availability or complete proof of freshness. A fresh client needs separately trusted bootstrap material.

Details and worked examples are in [PROTOCOL.md](docs/PROTOCOL.md) and [SECURITY.md](docs/SECURITY.md).

## 6. Milestones and work packages

Effort below is a planning estimate in **engineer-weeks**, not calendar time or a deadline. It assumes experienced Java engineers, access to test accounts/OS runners, and review from someone experienced with distributed storage and cryptography. Provider work can overlap after the SPI settles; security review and fault testing must not be left to the end.

Issue dependencies in the backlog are start dependencies. The "release after" column and the milestone exit gates govern when a deliverable ships.

| Phase | Deliverable | Start after | Release after | Effort | Confidence |
| --- | --- | --- | --- | ---: | --- |
| M0 | Scope, threat model, protocol and format decisions, executable model | — | — | 3–4 | medium |
| M1 | Java foundation, H2 inventory, scanner, CLI skeleton and simulator | M0 core decisions | M0 | 2–3 | medium |
| M2 | Encrypted fixed-size format and filesystem repository demonstrator | M1 | M1 | 3–4 | medium |
| M3 | Vector-clock reconciliation, conflicts and transactional recovery | M0 model + M2 | M2 | 4–6 | medium |
| M4 | Watcher-driven daemon and regular remote discovery: core MVP | M3 | M3 | 2–3 | medium |
| M5 | WebDAV integration and SPI stabilization | M2 SPI | M4 | 2–3 | medium |
| M6 | FTP/FTPS and Dropbox integrations: provider alpha | M5 backend (SYN-020) | M5 | 3–5 | medium |
| M7 | History, recovery, membership, re-creation and safe maintenance | M3 for recovery; M2 crypto for membership | M6 | 5–8 | low |
| M8 | Performance, packaging and independent security hardening: beta | M4–M7 | M7 | 4–6 | low |
| M9 | Real-world soak, compatibility freeze and v1 release | M8 | M8 | 1–2 | low |
| **Total** | **Roadmap through stable v1** | | | **29–44** | |

Total engineering effort does not include external audit scheduling or the elapsed duration of the beta soak. A single full-time engineer should plan roughly 7–11 months of implementation effort plus those dependencies. A two-engineer team can overlap provider and test work but should not assume half the calendar duration. Re-estimate after M0 and M3; the M7 to M9 figures are low-confidence because membership, fencing and maintenance are design work rather than integration work.

### M0 — Resolve the dangerous design questions

Work packages: SYN-001 through SYN-004 and SYN-034.

- Close the trust model, requirements, license decision and new-implementation boundary.
- Specify vector semantics, path identity, conflict projection, delete/recreate and directory rules. Produce executable model examples before writing transfer orchestration.
- Specify fixed-size wire framing, bootstrap authentication, cryptographic suite, metadata pagination, small-segment packing, the commit namespace layout, commit dependencies and version negotiation; publish FORMAT.md.
- Probe Java/H2 durability and representative backend semantics; define the common conformance contract and a cost model covering storage amplification, polling requests per provider and fresh-client bootstrap volume; decide daemon topology and the control channel.
- Build the Gradle skeleton and the pure `syncr-model` module, and make INV-01 to INV-03, the worked conflicts and the branch-switch case executable tests (SYN-034).

**Exit:** reviewed design records; no ambiguous claim that timestamps resolve causality or that encryption hides all metadata; exact proposed format fixtures; explicit protocol invariants and fault model; the executable model examples pass on a clean checkout. Schema and wire format remain draft until their later compatibility gates.

### M1 — Build the local foundation

Work packages: SYN-005 through SYN-008.

- Complete the Gradle build: wrapper/toolchain, dependency locking, reproducible builds, formatting and Linux/macOS/Windows CI.
- Implement H2 schema/migrations, root ownership lock, durable actor incarnation/counter, transaction boundaries and local credential references.
- Build deterministic tree inventory, hashes, ignore rules, missing-root/permission handling, path portability checks and CLI inspection.
- Build a virtual-time simulator with fake storage/network/filesystem and a seeded fault scheduler.

**Exit:** inventory survives restart; inaccessible trees never become mass deletions; migrations and durable counters pass crash tests; reproducible simulator traces are available. No remote plaintext upload exists in the implementation path.

### M2 — Prove encrypted storage and restoration

Work packages: SYN-009 through SYN-012.

- Implement key setup/unlock/recovery and strict authenticated parsers using reviewed libraries.
- Implement constant-size data objects with packed small segments, padded metadata pages and commits; byte-exact reconstruction including zero-length files, packed members and multi-page manifests; fuzz every parser.
- Implement versioned SPI and filesystem provider, including partial writes and ambiguous outcomes.
- Implement single-client durable publication and read/verify/restore commands; freeze upload bytes before network I/O.

**Exit:** a clean destination restores the demonstrator corpus exactly; every stored syncr object is B bytes; wrong keys, damaged/truncated objects, swapped IDs and cross-repository replay fail; crashes leave resumable work or harmless unreferenced objects. This is a demonstrator, not safe multi-client sync yet.

### M3 — Establish multi-client correctness

Work packages: SYN-013 through SYN-016.

- Integrate the M0 model into the engine: parent-validated head reconciliation against indexed commits; keep discovery, indexing and materialized state distinct.
- Implement loss-preserving edit/edit, edit/delete, same-path create and namespace conflict handling with explicit resolve commands. Content keeps the normal path over a tombstone; equal-content siblings present as one head.
- Implement journals for inbound application, preimage retention, retry, local-race detection and watcher provenance.
- Exercise two to five clients through partitions, out-of-order visibility, same-path races and crashes; provide explicit `sync` command.

**Exit:** all delivery permutations in the bounded suite converge to the same logical versions; no concurrent version silently disappears; both publishers survive without CAS; each injected crash has a recovery outcome. A version merely indexed from remote cannot become the parent of an edit to older local bytes.

### M4 — Make synchronization continuous

Work packages: SYN-017 through SYN-019 and SYN-037.

- Add recursive watching, debounce/coalescing, stable-file retries, overflow repair and scheduled full scans; detect platform watch limits and degrade to scan-only mode with visible status.
- Add periodic remote commit enumeration, paginated cursors, jitter, rate backoff and full reconciliation; synchronize remote files without requiring a local event.
- Add daemon lifecycle, pause/resume, a user-restricted local control channel, durable offline queues, bounded resource use, configurable rate limits, readable progress, sanitized diagnostics and a quick-start.
- Embed a web UI in the daemon: a loopback-only, token-protected REST API and a static page to see every folder and steer it (pause, resume, sync, resolve conflicts); nothing binds beyond loopback and no secret is returned (ADR-020).

**Exit:** create/update/delete propagates automatically in both directions on healthy supported systems; lost events and temporary outages recover; restart does not duplicate conflicts. Publish the core MVP as a tagged source release with the quick-start, using the filesystem provider, and explicitly label provider coverage.

### M5 — Validate the design against WebDAV

Work packages: SYN-020 and SYN-021.

- Implement HTTPS WebDAV list/get/put, escaped names, pagination strategy where needed, XML limits, system proxy support and provider error mapping.
- Run common conformance tests and real-server interoperability; publish the plugin-author guide and compatibility policy.

**Exit:** Nextcloud and a second selected WebDAV implementation pass the documented matrix; 207 responses, interrupted writes, stale listing, 423/507, reconnect and certificate errors are covered. Product semantics do not depend on WebDAV locks or MOVE.

### M6 — Deliver FTP/FTPS and Dropbox

Work packages: SYN-022 through SYN-024.

- Implement FTP/FTPS streaming in binary mode, passive/EPSV operation, resumable job retries, TLS verification and provider feature negotiation. Plain FTP is an explicit legacy transport setting.
- Implement Dropbox authorization with PKCE, credential refresh, minimal suitable app scope, paginated discovery, longpoll and cursor reset.
- Validate all providers with shared scenarios for multi-client edits, disconnects, quotas, throttling, duplicates and token expiry.

**Exit:** each requested provider family passes conformance and live smoke tests; installation/authentication/recovery instructions exist; no authentication bypass or insecure certificate fallback is necessary for normal use. This is the first release meeting the complete requested provider list.

### M7 — Make history and recovery operable

Work packages: SYN-025 through SYN-028 and SYN-035.

- Add browseable history and restoration as new causal versions; restore whole repositories from a trusted recovery kit and rebuild a missing local DB.
- Add encrypted checkpoints without assuming a single trusted mutable latest pointer.
- Add repository re-creation: export current heads and retained history into a fresh namespace, re-enrol retained clients under a new epoch, and retire the old namespace only after every retained client has switched. The same tool migrates B or the format version.
- Specify membership epochs, device retirement and key/credential rotation limitations. Returning retired clients must rebootstrap and preserve unsynced local files for reconciliation.
- Add reachability verification and dry-run maintenance. Enable deletion only after a quiesced maintenance protocol proves all active writers acknowledged the barrier or were retired and excluded; protect retained history, conflicts, tombstones and in-flight work.

**Exit:** clean-machine recovery works without the original H2 files; no actor counter is reused after database restore; stale-client and GC/publication races cannot resurrect discarded history or delete reachable bytes. If the maintenance proof is incomplete, ship re-creation as the only reclamation path and keep that limitation explicit; stable v1 must not claim online GC.

### M8 — Harden and package the beta

Core work packages: SYN-029 through SYN-032. CLI and desktop extension: SYN-065 through SYN-076.

- Benchmark scans, tiny-file amplification, large-file streaming, incremental edits, memory, remote requests and polling cost. Measure packing efficiency and tune the packer; any change must preserve fixed-size physical objects and existing format readers.
- Package runtimes/installers, services and upgrade/rollback procedures for Linux/macOS/Windows; sign release artifacts and provide checksums/SBOMs.
- Commission an independent review of crypto composition, parser/path safety, key handling, recovery, provider transport security and credential storage; fix findings and rerun the fuzzers and provider fault suites.
- Publish operator/user documentation, diagnostics, supported filesystem/metadata matrix, troubleshooting and disaster-recovery exercises.

**Exit:** documented benchmark targets are evaluated against published fixtures; major security/correctness findings are resolved; upgrades preserve state; beta users can recover using documentation alone. Any performance shortfall is either repaired or reflected in explicit supported limits.

### M9 — Release v1 with evidence

Work package: SYN-033.

- Run a suggested four-week beta soak with at least three devices, all supported operating systems across the cohort, and all requested backend families.
- Triage data-loss, convergence, compatibility and security defects as release blockers; test migration from the preceding supported beta and reject newer unsupported formats safely.
- Freeze protocol v1 and plugin compatibility, publish release notes/known limits/support policy, and establish issue triage and security maintenance ownership.

**Exit:** no unresolved reproducible data-loss or convergence defects; all mandatory release checks pass; restore drills and provider matrix evidence are linked from the release. Four weeks is a planned observation window, not a guarantee of reliability.

## 7. Dependency structure and parallel work

```mermaid
flowchart LR
    M0[Design M0] --> Model[Executable model SYN-034]
    M0 --> M1[Foundation M1]
    Model --> M1
    M1 --> M2[Encrypted repository M2]
    Model --> M3[Reconciliation M3]
    M2 --> M3
    M3 --> M4[Continuous sync M4]
    M2 --> WebDAV[WebDAV backend SYN-020]
    WebDAV --> M5[WebDAV release M5]
    M4 --> M5
    WebDAV --> M6[FTP and Dropbox M6]
    M5 --> M6
    M3 --> Recovery[Clean-client recovery SYN-026]
    Recovery --> M7[History, membership, re-creation, maintenance M7]
    M6 --> M7
    M7 --> M8[Beta hardening M8]
    M8 --> M9[Stable v1 M9]
```

The model is executable at the end of M0, so M1 and M3 build on tested semantics. After M2, one engineer can build the WebDAV backend while another completes reconciliation, and clean-client recovery can start as soon as M3 passes; provider and recovery releases still wait for the milestone gates. Begin threat-model review in M0 and repeated security review in M2/M3; M8 is independent validation, not the first security work.

## 8. Validation and operational targets

The [test strategy](docs/TEST-STRATEGY.md) defines scenarios and provisional fixture-based targets. Required outcomes take priority over raw throughput:

- Byte-exact restoration and eventual logical convergence under the supported fault model.
- No timestamp-based data loss, no deletion inferred from unavailable data, and no missed upload caused by watcher loss.
- Recovery at every durable state transition and filesystem replacement boundary.
- Constant wire size, authenticated parsing, tamper rejection, safe paths and correct wrong-key behavior.
- Bounded memory/queues, visible retry state, redacted logs, and graceful recovery from quota and disk-full conditions.
- Provider/OS integration and upgrade/recovery drills using disposable fixtures and test accounts.

Suggested UX defaults for measurement: about 500 ms debounce after a file becomes stable, remote change probes every 5 seconds and full enumeration every 60 seconds with jitter, periodic full scans at a configurable 5-minute interval, plus slower full-content scrubs to catch same-size/same-time changes. These are tuning proposals, not guarantees; network latency, file size, server quotas and continuously written files determine actual convergence time.

## 9. Risks and planned responses

| Risk | Consequence | Response / decision gate |
| --- | --- | --- |
| Global progress clock mistaken for file ancestry | Silent lost update | Separate applied versions and per-path vectors; M3 adversarial case |
| Provider exposes partial writes or stale listings | Missing bytes or premature apply | Immutable objects, authentication, pending dependencies, periodic enumeration |
| Fixed-size objects for tiny files/commits | Large storage and request amplification | Packing decided in M0 and implemented in M2; amplification measured in M8; keep the constant-size contract |
| Commit discovery on list-only providers | Complete repair scans re-list history; a fresh client downloads every commit root | Per-actor buckets accepted in ADR-019, with a targeted scan as a future optimization and periodic full repair; commit coalescing in M4; checkpoints in M7 |
| No reclamation in v1 | Repository grows without bound on quota-limited providers | Repository re-creation (SYN-035) ships even if online GC is unproven |
| Watcher registration limits | Silent missed changes on large trees | Detect the limit and degrade to scan-only mode with visible status |
| Weak passphrase or lost recovery key | Offline guessing or unrecoverable data | Memory-hard wrapping, recovery kit and verified restore exercise |
| Malicious omission/rollback | Stale client view or lost availability | Durable history anchors, trusted bootstrap, explicit freshness limits |
| Application writes during snapshot/apply | Inconsistent file snapshot or race | Retry stable reads, preserve preimages, document application-consistent snapshot limits |
| Case/Unicode/path differences | Collisions or unsupported names | Portable path policy, quarantine conflicts, never silently rename/drop |
| Long-offline device meets GC | Resurrection or missing historical objects | Retained tombstones; membership barrier and forced rebootstrap before reclamation |
| Credential/API/provider changes | Plugin outages | Minimal SPI, classified errors, token refresh and conformance matrix |
| Supporting too much at once | Correctness work displaced by features | CLI first; H2 only; reference backend first; stage providers and maintenance |

## 10. GitHub execution conventions

GitHub issues are the execution unit and carry `area:` and `priority:` labels. An issue is complete only when its tests, evidence and documentation are linked, not when code first exists.

Changes to protocol, security boundaries, object size, database engine or retention rules must update the relevant design document and decision record in the same pull request. Implementation is the next stage; this repository starts with the requested full roadmap.
