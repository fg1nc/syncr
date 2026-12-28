# Test strategy

Status: proposed release gates for the first roadmap draft. No implementation, performance result, or security assurance is claimed here. Test IDs should appear in issues, test names, and release evidence. Gates accumulate: a later phase must continue passing earlier gates.

## Correctness invariants

| ID | Required property |
| --- | --- |
| INV-01 | Path-scoped vectors plus exact parent ancestry determine supersession. Vector dominance alone cannot discard a sibling. Concurrent versions remain recoverable until a descendant explicitly includes them. Wall time never establishes precedence. |
| INV-02 | Applying the same authenticated event repeatedly changes nothing after its first successful application. Delivery order does not change the eventual logical result. |
| INV-03 | A local edit inherits its materialized path version. Downloading or indexing another version does not silently make that version its parent. |
| INV-04 | A commit is applicable only after its metadata and referenced content are complete and authenticated. Concurrent publishers do not overwrite each other's publication records. |
| INV-05 | Every persisted syncr remote object, including bootstrap, data, metadata pages, and commits, has exactly the repository's configured size B. The default is B = 1 MiB ([FORMAT.md](FORMAT.md)); framing and authentication overhead fit inside B. |
| INV-06 | Restarting recovers durable pending work and reconciles filesystem application with the database. It does not silently discard a detected unsynced edit or reuse a rolled-back device incarnation. |
| INV-07 | Remote listing absence, failed scans, unavailable roots, and permission failures never manufacture logical deletion. Deletions are authenticated versions with causal context. |
| INV-08 | Reclamation preserves live content, retained history, conflicts, tombstones, and allowed in-flight references. It requires the designed membership acknowledgments or explicit retirement and epoch transition. |
| INV-09 | Untrusted objects cannot escape the sync root, bypass authentication, or cross repository boundaries. Previously observed authenticated history anchors cannot be silently rolled back. |

The no-lost-updates model and the need to record conflict resolutions have a foundation in [Cox and Josephson's file synchronization paper](https://publications.csail.mit.edu/lcs/pubs/pdf/MIT-LCS-TM-650.pdf). Syncr's exact path and publication rules still require its own executable specification.

## Release gates

| Phase | Required evidence before advancing |
| --- | --- |
| M0 — design | Executable tests for INV-01 to INV-03 in `syncr-model` (SYN-034); specified fixtures for INV-04 to INV-09; reviewed state machines for publication, local application, device restoration, and deletion ([STATE-MACHINES.md](STATE-MACHINES.md)). Mark reclamation unavailable until M7. |
| M1 — foundation | Database transaction and migration tests; path validation; the M0 model tests keep passing; plugin contract harness; reproducible builds and dependency inventory. |
| M2 — encrypted local-repo demo | One client initializes, publishes, reconstructs, and verifies empty, small, packed small, large, and multi-page files. All persisted object classes satisfy INV-05. Tampering and wrong keys fail closed. |
| M3 — manual multi-client alpha | Two- to five-client manual sync passes vector examples, delivery permutations, edit/delete conflicts, and publication failures without shared CAS or locks. |
| M4 — live MVP | Watcher plus polling recovers from overflow, missed events, disconnects, and restarts. The OS matrix and tentative latency benchmarks have recorded results. |
| M5 — WebDAV | The same contract and reconciliation suite passes against controlled WebDAV services, including partial writes, interrupted requests, authentication renewal, and listing variations. SYN-021 evidence: `ProviderConformance` and two-client `init`/`sync`/`connect`/`verify` against Nextcloud 31 and Apache httpd 2.4 `mod_dav` (`docker/compose.yaml`, `SYNCR_LIVE_WEBDAV=1`); 207 per-resource errors, 423/507, interrupted PUTs, redirects and untrusted TLS stay on the in-process fixture. |
| M6 — FTPS/FTP and Dropbox | Protocol-specific integration evidence plus shared contract tests; expired sessions, rate limits, retry delays, interrupted transfers, and pagination/cursors are exercised where applicable. |
| M7 — history and recovery | Restore, database rebuild, retained conflicts, and quiesced maintenance pass INV-08. Repository re-creation converges on every retained client. Offline retirement forces rebootstrap; stale publishers cannot bypass the new epoch. |
| M8 — beta | Independent security review and remediation verification; signed distribution/update checks; upgrade, rollback-of-software, restore, and extended failure-injection runs. The documentation is a gate of its own: the [SYN-032 operator drill](probes/SYN-032.md) completes setup, conflict resolution and a clean-machine rebuild from the guides alone. |
| M9 — stable v1 | Every accumulated gate passes on supported combinations; unresolved limitations are published; recovery drills and measured performance report are attached to the release. |

## Model, unit, and property tests

Build a small in-memory reference model that has no network, encryption, or real filesystem dependencies. Generate seeded histories containing creation, content replacement, deletion, explicit conflict resolution, disconnection, and delivery. Test vector reflexivity, antisymmetry, transitivity, equality with missing zero components, serialization canonicalization, and invalid/overflowing counters. Test sibling-set merge idempotence, commutativity, and associativity.

For concurrent creation at the same path, generate `A:{1,0}` and `B:{0,1}` and require both siblings. An explicit A resolution `{2,1}` naming both parents must supersede both. A mere canonical display choice must not merge their clocks. Repeat with equal bytes, different metadata, concurrent deletion, and a third offline device. Receiving a remote index before editing the old local file must still produce a concurrent edit. Repository discovery progress must never substitute for a path's materialized vector. With byte-identical content and attributes, the two creates must present as one head with no new publication whatever their parents, and a later edit must name both as parents; two concurrent tombstones present as one absence.

Test branch switching: from `{B:1}`, create siblings `{A:1,B:1}` and `{B:2}`; A edits only the second and emits `{A:2,B:2}`. Its vector dominates both numerically, but its ancestry supersedes only the second. The first sibling must survive until named in a later resolution. Missing ancestry proof cannot prune a head. A multi-file commit legitimately reuses `(actor, commitSequence)` across distinct paths; reject only conflicting uses of the full path-scoped operation identity or author-commit identity.

Enumerate all delivery orders for bounded histories; use larger randomized schedules in nightly runs. Assert convergence after delivery completes, bounded duplicate materialization, and preservation of all unresolved content. Compare logical state, not incidental database row order or local timestamps. The MVP treats rename as delete plus create: test rename/edit, rename/delete, destination collisions, and directory descendants accordingly. First-class rename behavior is outside this gate.

This gate is implemented by `ConvergenceTest` in `syncr-engine` (SYN-016): two to five real clients on one faulty memory store run seeded scripts of edits, deletes, resolutions, publications and polls through partitions, invisible or truncated objects, lost and ambiguous puts and crashes at publisher and applier boundaries; after the store heals, every client is synced to quiescence and compared with the oracle (same heads, same folder, the presented version at the path and every concurrent version as a copy, verify clean). Two publishers interleaved without CAS, all six delivery orders of three offline writers, a wiped client rejoining, and the filesystem backend are separate cases. The trace of every seed, not only failures, is written to `syncr-engine/build/simulator/<name>-<seed>.txt`.

## Failure injection and recovery

The [SYN-004 evidence record](probes/SYN-004.md) gives reproducible database, provider and cost-model checks. Database probes distinguish a terminated JVM from power loss, compare H2 and HSQLDB DDL/recovery behavior, and verify the explicit H2 durable-flush path. Provider conformance finishes pagination for both object names and child namespaces, including directories returned after the first page. The cost model tests bucket boundaries, request/page rounding and fixed-size framing; CI rejects a stale generated model. Live service and OS permission validation remain separate from local fixtures.

Instrument durable boundaries: local snapshot staging, database transaction commit, object upload, upload verification, commit publication, inbox ingestion, reconstructed-file flush, destination replacement, and apply-journal completion. Terminate the process before and after each boundary; restart with the same persisted state and check INV-02–07. Include lost responses after successful uploads, duplicate requests, truncated ciphertext, corrupted tags, missing metadata pages, quota exhaustion, local disk exhaustion, and credentials expiring mid-operation.

The fake backend must independently delay object visibility and listings, return duplicate or reordered pages, interrupt transfers, and temporarily hide committed dependencies. Missing dependencies remain pending with an actionable error; they never become deletion. The harness must support two simultaneous publishers without atomic move, remote locks, or conditional writes. Compare recovered file hashes and logical histories against the reference model, and retain the random seed and operation trace for every failure.

Exercise local edits during incoming application, staging-file collisions, locked files, abrupt unmounts, permission changes, and database corruption recovery. Restore or clone a device database and verify safe incarnation replacement rather than counter reuse. Keep recovery fixtures independent of implementation internals.

## Storage, filesystem, and security coverage

| Dimension | Required coverage |
| --- | --- |
| Backends | Deterministic in-memory faults; local directory; controlled WebDAV; FTP and FTPS servers; dedicated Dropbox test repository. Run the shared contract against every plugin. |
| Operating systems | Linux, macOS, Windows; supported Java baseline; the selected embedded database. Additional databases require the full persistence suite before being advertised. |
| Filesystems | Case-sensitive and case-insensitive names; Unicode normalization differences; long/reserved names; empty directories; file/directory collisions; symlinks; inaccessible roots; atomic-replace support and its absence. |
| Content | Empty files; boundary lengths around payload capacity and B; random binary bytes; repeated content; many tiny files; packed members at pack boundaries; a 4 GiB file; metadata exceeding one page. |

Watcher tests inject dropped, duplicated, and reordered notifications and overflow. They also exhaust the platform watch limit and require a visible fall-back to scan-only mode. Startup and periodic rescans must recover the durable current state. [Java's WatchService contract](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/nio/file/WatchService.html) explicitly permits overflow and platform differences and does not promise that an application has finished writing when an event arrives. Tests must not equate receiving one event with obtaining an application-consistent snapshot.

Security cases include wrong repository IDs, modified headers/padding/tags, unsafe paths, oversized decoded values, cyclic references, invalid device identities, reused object identities, and replay below saved history anchors. Validate nonce handling against the chosen construction and [RFC 5116](https://www.rfc-editor.org/info/rfc5116/). Test concurrent initialization creates separate random namespaces. A retired member's old root/recovery kit must not derive a replacement random epoch secret or decrypt new data. Test documented limits too: a fresh client without an independent trusted checkpoint cannot establish freshness against a repository hiding unseen history.

## SYN-030 distribution and upgrade checks

`distributions.yml` builds bundled packages on Linux x86-64, macOS aarch64 and Windows
x86-64, runs local-state compatibility tests, verifies archive/SBOM/checksum consistency,
and runs `tools/distribution_smoke.py` against the packaged runtime. The smoke covers install,
start/stop, rejection of updates while running, retained synced state, update and binary
rollback. Separate legacy-file and H2-schema fixtures test preservation and byte/metadata
equality after rejecting newer formats. Tampered/missing inventory entries fail verification.
The real previous-archive option, native service test limits, signature identity and remaining
publication gates are recorded in [DISTRIBUTION.md](DISTRIBUTION.md#build-and-release-evidence).
See [Choosing runners](DISTRIBUTION.md#choosing-runners) for self-hosted CI, manual
platform overrides and tagged releases.

## SYN-044 P2P verification gates

The following [SYN-044 contract](P2P.md) cases are implementation gates, not existing test
results. Each package owns its focused tests; SYN-049 supplies the integrated two-computer
evidence and maps it to every acceptance criterion of SYN-042.

| ID | Required P2P evidence | Owner |
| --- | --- | --- |
| P2P-01 | Trusted descriptor, full pin/actor/root approval and locked bootstrap retrieval; reject wrong pin, repo, actor and unauthorized controls before history access. | SYN-045 |
| P2P-02 | Fixed HELLO/OPEN/AUTH fixtures: wrong TLS identity claim, reflected/replayed/substituted nonce/role/repo/epoch/proof, unsupported version, frame/JSON limits, no administration dispatch. | SYN-045 |
| P2P-03 | New epoch observed before unlock fences publication across offline restart; authenticate updated bootstrap/chain, reject same-epoch forks, deny retired mapped actors and require approval for replacements. | SYN-045, SYN-046 |
| P2P-04 | Capture A1/A2/A3 and deletion while peer is offline, restarting between captures; retrieve intermediate versions and original ciphertext; no repeated actor dot. | SYN-046 |
| P2P-05 | Crash/short-write/flush failure before and after frozen bytes, immutable install, local catalog commit and success notification; no false durable status or resnapshot under a frozen ID. | SYN-046 |
| P2P-06 | More than one inventory page, sequence gaps, duplicate references, rejected out-of-order pages, concurrent catalog growth, cursor restart and changed store generation; missing roots never mean deletion. | SYN-047 |
| P2P-07 | Root before dependencies, invalid bytes/history, complete closure versus root-only possession, and checkpoint INDEXED coverage without its object bytes. New-epoch recovery does not require old bootstrap passphrases. | SYN-046, SYN-047 |
| P2P-08 | Lost STATUS receipt and sender/receiver restart at every receipt boundary; exact tuple/generation/epoch verification, idempotent whole-object retry and no-new-edit catch-up. | SYN-047 |
| P2P-09 | Retained/indexed history with locked destination; journal recovery, edit before incoming application, revision invalidation on detected local edits, edit/edit and edit/delete conflicts, and stale APPLIED status. | SYN-047 |
| P2P-10 | Max-B and slow transfers respect aggregate memory admission, frame/page/request limits and timeouts; full disk during file/rename/DB commit sends no successful receipt and evicts no required history. GC remains refused after all-peer ACKs. | SYN-046, SYN-047 |
| P2P-11 | Supported CLI pairing, restart, reconnection, key repair, protected credentials and distinct local/peer/application errors/status; existing daemon/backend workflows still pass. | SYN-048 |
| P2P-12 | Real two-computer LAN/VPN initial/offline/conflict/restart smoke, supported-platform setup/recovery instructions and per-scenario evidence; preserve backend regressions and document overlapping-online and lost-disk/key limits. | SYN-049 |

SYN-044 validation is a consistency review of protocol/security/decision records, worked
state traces, exact message shapes, ownership and links. It does not substitute for TLS
fixtures, fault injection or operating-system durability tests in the implementation
packages. Hybrid same-folder P2P/SFTP and server-confirmed recovery remain SYN-050.

## Tentative performance targets

These are planning targets to validate and revise after M2 and M4, not current guarantees. Record CPU, memory, disk, OS/JDK, database, backend, B, concurrency, cache state, bandwidth, latency, bytes transferred, object counts, and retry policy. Use seeded fixtures: 10,000 files totaling 1 GiB, with empty files, small text, incompressible data, and files up to 64 MiB; separately stream one 4 GiB file. Report cold and warm runs separately.

For a controlled SSD host with four available CPU cores, a 512 MiB heap budget, 100 Mbit/s shaped network, 50 ms round-trip latency, no injected failures, and the default 5-second change probe plus 60-second full enumeration with jitter, initially target:

- Local stable-file change to queued work: p95 ≤ 2 seconds, including configured debounce.
- One small edit to verified remote publication: p95 ≤ 15 seconds; report the amplification caused by B-sized objects.
- Publication to peer materialization: p95 ≤ 45 seconds for that same edit.
- Initial 1 GiB local scan and hashing: ≤ 120 seconds, measured separately from upload.
- A 4 GiB transfer completes within the heap budget, demonstrating streaming rather than file-sized buffering. `PublisherHeapProcessTest` in `syncr-engine` guards the publication side at a smaller scale: a forked JVM with a 112 MB heap publishes a 320 MiB file in one commit.

Run at least 100 independent edit cycles for latency percentiles. Publish distributions and failures, not just averages. Real-provider results have separate reports because throttling and network behavior vary. Any missed target becomes a measured issue; correctness gates are never relaxed to improve throughput.

## SYN-031 adversarial review evidence

[The security review](security/SYN-031.md) maps findings to regression tests: every-prefix truncation of root metadata, seeded parser mutations, repeated changeset subtrees, checkpoint bounds, omitted or corrupted reachability roots, stale membership, symlink parents at apply/restore boundaries, private-file permissions and oversized authenticated web requests. Valid format fixtures and existing convergence/recovery suites remain required. Automatic physical deletion is tested to refuse under the current SPI; a green test run is not evidence of a complete provider enrollment roster or an external audit.

SYN-045 now supplies `PeerIdentityTrustTest`, `PeerWireConformanceTest`, `PeerEndpointTest`
and `PeerProcessTest` for its P2P-01–03 authentication/transport boundaries. The
[implementation evidence](probes/SYN-045.md) maps those tests precisely; retained-store,
replication, application and real-computer gates remain owned by their subsequent packages.

SYN-048 now supplies `PeerCliDaemonTest`, `PeerEnrollmentTest`, `PeerDaemonIntegrationTest`
and the `syncr help peer` coverage in `SyncrCliTest` for P2P-11. Two devices pair through
the supported commands and synchronize in both directions over one explicit address, with
restart catch-up, a change captured around a stop, and a withdrawn approval reported as a
refused session rather than an offline peer. The [implementation
evidence](probes/SYN-048.md) maps each scenario. These cases require the POSIX durability
profile and state it; real two-computer runs and disk-exhaustion drills remain SYN-049.

SYN-049 consolidates the P2P-12 evidence and owns the desktop guide. It added no product
code; it added the four cases the audit found missing. A root offered twice inside one
inventory page is refused rather than silently deduplicated, and replicating again after
convergence captures nothing. A full receiver disk refuses visibly, evicts none of its own
history, writes no placeholder for the undelivered file, leaves the sender without a durable
receipt, and resumes the same ciphertext when space returns. Physical collection is refused
by message on both the collector and the store, unconditionally, while a read-only pass
still deletes nothing. An authenticated peer is refused all fifteen daemon control verbs,
none of them as `NOT_FOUND`, and the session survives the refusal.

P2P-12 also wanted a real two-computer run, and there is one.
A workflow kept with the relay, outside the application, pairs the self-hosted
Linux runner with the self-hosted macOS runner over the tailnet and drives the supported
commands end to end: Debian 13 on x86_64 and macOS on arm64, two operating systems and two
architectures. Run 35109282497 passed initial sync, offline edits, a concurrent conflict and
a `SIGKILL` of the receiving daemon with a 64 MB object in flight. Every scenario ends in a
digest comparison from `tools/p2p_smoke.py`, which refuses two captures from one host, so a
pass cannot come from comparing a device with itself. It is dispatched by hand; it holds
ports open and takes the better part of half an hour.

The [implementation evidence](probes/SYN-049.md) maps each parent criterion and records the
run. One gap stays open there: the declared `DISK_FULL` peer code that nothing emits.
[P2P-SMOKE.md](P2P-SMOKE.md) keeps the manual procedure for machines outside the runner
fleet.

## The matrix has to actually run

Gradle's cache key for a test task covers its classpath and its sources, not the machine
running it, and the CI jobs share one cache. Until 2026-09-16 the first matrix job to finish
therefore answered for all three: `:syncr-engine:test` executed on Linux and was served
`FROM-CACHE` on macOS and Windows, and those jobs reported success for tests they never ran.
It was a race rather than a rule, which is worse, because a given run might genuinely test
three platforms or only one. Every cross-platform claim made from a green check before that
date is weaker than it looks.

Test tasks now declare `os.name` and `os.arch` as inputs, so the three platforms compute
different cache keys and cannot answer for each other. The cost is that each platform runs
the whole suite every time instead of reading a cached result. For a project whose open
defects are all platform-specific, that is the correct trade.

When a platform-specific result matters, confirm the task actually ran rather than trusting
the check mark:

```text
gh run view <run-id> --log --job <job-id> | grep 'Task :syncr-engine:test'
```

## SYN-050 hybrid destination gates

One folder with two destinations is a delivery property, not a format one, so the gates are
about independence rather than bytes. `HybridPublicationTest` and `HybridPeerAndBackendTest`
in `syncr-engine` cover them.

| ID | Required evidence | Owner |
| --- | --- | --- |
| HYBRID-01 | A P2P root given a backend keeps its repository id, actor and history, and every commit captured beforehand is delivered to the backend. | SYN-050 |
| HYBRID-02 | A commit reaches the peer over the direct session and the backend over delivery; a third device that has met neither restores the folder from the backend alone and verifies. | SYN-050 |
| HYBRID-03 | With the backend unreachable, capture and peer delivery continue and the commits are owed, not lost; they are delivered when it returns. | SYN-050 |
| HYBRID-04 | A root that already publishes to a backend refuses a second one, and a configuration written by a release that does not understand the retained half is refused by version. | SYN-050 |
| HYBRID-05 | A commit published to the backend by a third device is retained by the hybrid root and reaches a peer that has no backend of its own. | SYN-050 |
| HYBRID-06 | A device collects a commit from the backend while the device that captured it is shut down, which is the delivery a direct route cannot make. | SYN-050 |
| HYBRID-07 | What the backend is owed survives a restart and finishes without a new local edit; the reason for the outage is reported until it does. | SYN-050 |
| HYBRID-08 | A root rebuilt from the backend after losing every local copy is hybrid again, with a fresh actor, and serves peers rather than only the server. | SYN-050 |
| HYBRID-09 | Both devices of a pair publish to the same backend, and a commit arriving over both routes adds no version, no head and nothing to publish. | SYN-050 |
| HYBRID-10 | A location holding another repository is still refused, and physical collection stays refused for a root that gained a backend. | SYN-050 |
| HYBRID-11 | A server that refuses writes for want of room leaves the local history whole and verifiable, names the reason, and finishes when there is room. | SYN-050 |
| HYBRID-12 | Concurrent edits that reach a device by different routes produce the same conflict on both, with the same versions preserved. | SYN-050 |
| HYBRID-13 | Two real machines and a real SSH server run catch-up, server outage, rebuild and a full server. | SYN-050, driver written, unrun |
| HYBRID-14 | Two daemons on one host run the same four scenarios against a real SSH server, automatically. | SYN-050 |

A commit that is applied but not retained is one the device cannot pass on, so HYBRID-05 is
about forwarding rather than about the folder's contents. Physical garbage collection stays
refused for any root that retains history.

`tools/hybrid_two_computer.py` is HYBRID-13: one process per machine, coordinated through
the rendezvous the P2P run uses, with the SSH server on a third machine that belongs to
neither device. Each device refuses to run when the server or its peer turns out to be the
machine it is on, because three jobs can land on two runners and that run would pass while
proving less than it claims. A workflow kept outside the application runs it on
machines of ours, by hand; the recorded result is in probes/SYN-050.md.

`tools/hybrid_smoke.py` is HYBRID-14. It pairs two daemons with their own configuration
directories, attaches them to the sshd in `docker/compose.yaml`, and runs catch-up, a server
outage, a rebuild from the server alone and a full server, asserting on folder digests and on
what each device says it is owed. The outage drops a forwarder the devices dial through rather
than the container, so the repository survives it and the same run works against a server it
does not own; the full server is a real ENOSPC on the small filesystem the compose file mounts
for it. It is the half of HYBRID-13 that a real SSH server adds, not the half two machines add,
and it found the SFTP session that never reconnected (probes/SYN-050.md).

`HybridCatchUpTest` covers HYBRID-06 and HYBRID-07, the second using the SPI fault harness
rather than a read-only directory: making the backend directory unwritable does not stop
writes into the subdirectories a previous delivery created, so it proved nothing.
`HybridRecoveryTest` covers HYBRID-08 in both directions, since a backend-only root must
still rebuild without a retained half it never had. HYBRID-09 and HYBRID-10 are in
`HybridPeerAndBackendTest` and `HybridPublicationTest`: the first needs two devices on one
backend, which is what attaching to an occupied location now allows, and the second is the
check that permits it without letting a root adopt somebody else's bootstrap.

## SYN-051 relay admission and tunnel gates

The [relay contract](RELAY.md) defines design vectors for the implementation packages. These
are required checks, not claims that a relay already exists. SYN-052 owns service tests,
SYN-053 owns the client adapter, SYN-055 owns integrated adversarial evidence, and SYN-056
owns the deployment smoke test.

| ID | Required evidence | Owner |
| --- | --- | --- |
| RELAY-01 | Valid reciprocal credentials, issuer signature, device certificate fingerprint and device-key proof reach REGISTERED → BOUND → READY; the exact pair is the only route. | SYN-052, SYN-053 |
| RELAY-02 | Expired, revoked, unknown-issuer, malformed and wrong-relay credentials fail with bounded redacted codes before a channel is retained. | SYN-052 |
| RELAY-03 | Reused credentialId-and-nonce tuple, registrationId or channelToken fails as replay; a valid credential with a fresh nonce may reconnect after its prior route closes, and tokens cannot move to another TLS connection or routeGeneration. | SYN-052 |
| RELAY-04 | Wrong peer, repo, pair, issuer or duplicate channel fails as PAIR_MISMATCH/DUPLICATE_CHANNEL; the relay never opens a third-party socket. | SYN-052, SYN-055 |
| RELAY-05 | Before READY only relay control frames are accepted; after READY the existing peer TLS HELLO/OPEN/AUTH bytes pass unchanged through a raw tunnel. | SYN-053 |
| RELAY-06 | Relay byte mutation, truncation, injection and reordering fail inner peer authentication/integrity and cannot advance object or receipt progress. | SYN-055 |
| RELAY-07 | Slow readers, oversized controls, registration floods, idle routes and lifetime limits remain within configured channel/buffer/rate ceilings with lossless backpressure. | SYN-052, SYN-055 |
| RELAY-08 | Relay restart, client crash and route replacement close the old route; clients reconnect with fresh tokens and resume retained replication without payload recovery or duplicate commits. | SYN-054, SYN-055 |
| RELAY-09 | Logs/metrics contain only approved routing metadata and bounded diagnostics; credentials, private keys, repository secrets, filenames and tunnel bytes are absent. | SYN-052, SYN-055 |
| RELAY-10 | A fresh supported Linux deployment runs the two-client relay-only smoke test, then demonstrates direct-route preference and relay recovery. | SYN-056 |

RELAY-10 is a script kept with the relay, outside the application. It installs the release tarball with the operator's own
`install.sh`, makes the keystore with the runtime the archive carries, configures the relay
through `relay.conf`, and then runs two real daemons through it with direct connectivity taken
away: relay-only initial sync, an incremental edit/add/delete, the return to a direct route once
the stored address answers again, and convergence after the relay process is killed. It asserts
against the relay's own counters as well as the folders, so "the devices synced" cannot pass while
the relay carried nothing, and it refuses to run against a configuration directory outside its own
working directory. The relay's own workflow runs it every night.

Two more runs cover what one host on loopback cannot, and SYN-043 records both in its
[closing evidence](probes/SYN-043.md). One puts the two devices on
container networks the engine keeps isolated from each other, with the relay as the only
host on both: they cannot open each other's addresses at all, which the run proves with a
probe that demonstrably reaches the relay, and they converge in both directions through it.
The other adds the relay to the two-machine procedure,
deploying one on the Linux runner and running relay-only, incremental and back-to-direct
scenarios between the two runners.

Between them the halves are covered from both sides: unroutable networks on one host, and
two machines with two operating systems and two clocks on one LAN. Neither is a carrier NAT
with both at once; that stays the manual procedure in [P2P-SMOKE.md](P2P-SMOKE.md).

SYN-053 now supplies `RelayCredentialTest`, `RelayConfigurationTest`, `RelayTransportTest`,
`RelayPeerSessionTest` and `RelayReplicationTest` for the client half of RELAY-01 and
RELAY-05, and for the client-visible part of RELAY-08. The last two run on `TestRelay`, a
small relay for tests only, so the application needs no relay code to build. The credential
encoding, device proof and control framing are checked against the independent relay by
`RelayClientInteropTest` in `syncr-relay`. The [implementation
evidence](probes/SYN-053.md) maps each vector.

SYN-054 adds `PeerRoutingTest`, which runs two daemons and `TestRelay` and covers
route selection end to end: the relay carries the sync when the stored address refuses,
a peer that answers directly leaves the relay untouched, and a relayed peer returns to
direct as soon as its address answers again. `PeerRelayCliTest` covers what
`syncr peer relay add` refuses before it writes anything. What SYN-054 cannot show is a
route nobody could mint a credential for. SYN-056 closes that: `RelayIssuerTest` and
`RelayMainOperatorTest` cover the operator commands, and `RelayClientInteropTest`
runs an issued pair through the real relay daemon, so what the client suites accept is
what an operator's tooling actually produces. The [implementation
evidence](probes/SYN-056.md) maps each vector, including the packaged deployment and the
two-client smoke run that closes RELAY-10.

SYN-055 closes the adversarial half. `RelayAdmissionHardeningTest` and
`RelayResourceHardeningTest` in `syncr-relay` drive raw control channels against the real
daemon for RELAY-02 to RELAY-04, RELAY-07 and RELAY-09: stolen credentials, replayed
registrations and tokens, misroutes, arbitrary-proxy attempts, oversized and deeply nested
control, registration floods, reconnection races, and every configured expiry, rate and
channel ceiling with the refusal code and counter each produces. `RelayTamperTest` and
`RelayRecoveryTest` in `syncr-engine` cover RELAY-06 and the relay half of RELAY-08: a relay
that mutates, truncates, reorders, injects or resets an already authenticated route advances
no object and no receipt, a relay that keeps every byte it carries learns neither content nor
filename, and a replacement relay resumes the owed commits with their original identities
while concurrent edits still become the same two-sided conflict a direct route produces.
Writing these found two defects, fixed in the same package: a live route was ended at the
pending registration TTL, and a device could hold a second channel on a pair whose route was
live. The [evidence](security/SYN-055.md) records the configured limits, the refusal codes,
the status transitions and what remains open. It is not evidence for a deployed relay: that is
the deployment smoke test of RELAY-10, which SYN-056 owns.
