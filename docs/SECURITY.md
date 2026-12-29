# Security and trust model

Security contract for [syncr’s roadmap](../ROADMAP.md). [SYN-031](security/SYN-031.md) records implementation review, adversarial tests, fixes and remaining release gates. This engineering review does not constitute an external security audit.

> The key words **MUST**, **MUST NOT**, **SHOULD**, **SHOULD NOT** and **MAY** in this
> document are to be interpreted as described in BCP 14
> ([RFC 2119](https://datatracker.ietf.org/doc/html/rfc2119),
> [RFC 8174](https://datatracker.ietf.org/doc/html/rfc8174)) when, and only when, they
> appear in all capitals. They bind an implementation; the same words in lowercase are
> ordinary prose and carry no requirement.

## 1. Meaning of zero trust

The storage provider and network are untrusted for confidentiality and integrity. Enrolled local clients, their operating systems, and installed plugins are trusted in v1. Clients share access to repository contents; fine-grained adversarial multi-user authorization is outside v1.

Syncr aims to conceal file contents, names, directory paths, true lengths, application metadata and version vectors from a provider without repository secrets. It aims to reject modified ciphertext, forged object references and cross-repository substitution before applying files. It aims to recover cleanly from errors without converting them into user deletions.

It cannot guarantee availability against a provider that deletes data, recover encryption keys that no trusted party retained, conceal all access patterns, or protect plaintext on a compromised endpoint. Syncany’s original design makes a similar local-client trust assumption; syncr’s concrete mechanisms below are new proposals. [Syncany security model](https://syncany.readthedocs.io/en/latest/security.html)

## 2. Threats and planned controls

| Threat | Planned control | Residual limitation |
| --- | --- | --- |
| Provider reads content and metadata | Authenticated encryption before all uploads, encrypted manifests and paths | Counts, generic object classes, transfer timing and client addresses remain visible |
| Provider changes/truncates/replaces objects | Exact wire length, AEAD, binding to repository/object/format identity, encrypted reference hashes | Provider can refuse valid bytes |
| Offline password guessing | Argon2id wrapping with recorded bounded parameters and a strong recovery secret | Weak human passphrases still permit guessing; parameters need hardware testing |
| Replay of older authentic state | Durable local history anchors, author chains, trusted enrollment/checkpoint transfer | Fresh client cannot prove latest state from provider alone |
| Unsafe decrypted paths or malformed metadata | Bounded authenticated parsing, path validation and symlink-safe application | Authorized clients can still write unwanted valid content |
| Stolen storage token | Minimal provider scope, local secret store, transport TLS and token revocation | Encryption does not prevent deletion/denial of service with write credentials |
| Compromised enrolled client/plugin | Explicitly trusted installation and update process, release provenance | Same-JVM plugins can access process memory; no sandbox claim |
| Local crash or rolled-back database | Durable identity/outbox state, fresh incarnation on restore, immutable ciphertext retries | Hardware/OS durability MUST be tested; encrypted remote history still requires recovery keys |

## 3. Proposed cryptographic construction

Select one conservative suite and use maintained implementations. Proposed primitives are AES-256-GCM for authenticated encryption, HKDF-SHA-256 for domain-separated derivation, SHA-256 for integrity references inside authenticated manifests, and Argon2id for optional passphrase wrapping. Parameters, encodings and size limits MUST be fixed in M0/M2 test vectors and reviewed as a complete construction.

AES-GCM requires unique nonces for a given key; the JCA documentation explicitly calls out the forgery risk from reuse. HKDF provides the extract/expand derivation primitive. Argon2id and its test vectors are specified by RFC 9106. [Java Cipher](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/javax/crypto/Cipher.html), [RFC 5869](https://www.rfc-editor.org/info/rfc5869/), [RFC 9106](https://www.rfc-editor.org/info/rfc9106/)

Proposed key hierarchy:

```text
high-entropy recovery secret, or Argon2id(passphrase, salt, bounded parameters)
    -> key-encryption key -> authenticated wrapping of random repository root
random current epoch root
    -> HKDF domain-separated data / metadata / authentication keys within epoch
    -> per-object key derived with fresh random object ID and context
revocation boundary
    -> independently random replacement epoch root, never derived from old root
```

Use a cryptographically secure random generator for root secrets, object IDs, salts and nonces. Derive a distinct key per object, bind its identity and repository/format context into derivation and authenticated associated data, and use a fresh nonce. Persist the serialized ciphertext before upload and retry those bytes exactly. Never modify and re-encrypt an existing object identity. Enforce limits on use per key, random-ID length/collision handling and cipher input length in the frozen format. Randomness and domain separation do not remove the need to test nonce/key uniqueness over retries, crashes and restored databases.

All meaningful body fields, true payload length and padding are authenticated. A reader MUST verify the AEAD tag before trusting parsed metadata or committing decrypted output. Stream to a protected staging file if needed; do not expose unauthenticated partial plaintext as a synchronized file. Bound plaintext size, tree depth, vector size and decompression output before allocating attacker-controlled resources. Compression is deferred in the baseline.

Random object IDs avoid exposing raw file hashes as names. Optional repository-local reuse uses previously authenticated references; cross-repository equality sharing and convergent encryption are not part of the design.

## 4. Bootstrap, enrollment and recovery

The B-byte bootstrap record exposes only bounded protocol/KDF parameters, salts, random repository identification and ciphertext framing. Its wrapped descriptor contains the root secret and authenticated settings. Public parameters are authenticated by the wrapping context after unlock and bounded before expensive KDF execution to prevent resource-exhaustion attacks.

Initialization always allocates a fresh random repository subnamespace beneath the configured provider location and includes it in the connection/recovery descriptor. Two initializers therefore create distinct repositories even if they start together at the same provider folder. Collision/non-empty checks are defensive; they are not a mutual-exclusion protocol. Never reuse an existing namespace or overwrite its bootstrap. Connecting to an existing repository uses its exact subnamespace and trusted fingerprint. Test two interleaved initializers and a third client connecting to either descriptor; no shared fixed bootstrap key is contested. Normal multi-client publication needs no bootstrap election.

A new client receives a recovery/enrollment secret and repository fingerprint from a trusted existing client or offline recovery kit, separately from the provider. It verifies bootstrap identity before uploading anything. Store a recent authenticated history/checkpoint anchor in the recovery kit when available, and distinguish a stale but authentic anchor from proof of the newest state.

The shared repository key authenticates membership in the trusted-client group. Which member wrote a record is proved separately: every device signs its commits, checkpoints and control records with its own Ed25519 key, and its actor identifier is a hash of the public key (FORMAT.md section 8, ADR-092). A member that holds the passphrase therefore cannot publish in the name of another device. [Ed25519 specification](https://www.rfc-editor.org/info/rfc8032/)

These signatures have limits:

- They prove which device wrote a record, not which person used it, and nothing links an identifier to a name. A stolen device or a copy of its local state signs as that device until it is retired.
- They do not decide who is allowed to write. Whoever holds the passphrase creates an identity and is a member, and any member can still retire another. A device list and roles signed by an owner are V2.0 work.
- They do not restrict reading. Every member holds the same keys, so excluding a reader still takes a new passphrase (section 8).
- A checkpoint covers the history of the device that signs it and of no other. A device can describe its own past differently in a checkpoint and in its commits. A reader that knows the commits notices; one that starts from the checkpoint does not.
- The part of an object's name that says who uploaded it is computed with keys that every member holds. It stops a device from using the data of another by mistake or in an honest history, and it is no proof of authorship.
- Repository re-creation exports history under the identity of the device that runs it. The old signatures stay in the old repository.

The private key is stored in the folder's local H2 state, like the rest of what that state protects, and leaves the device only in a copy of it. Recovery from a lost or rolled-back state creates another key and erases the retired one from the current database. A backup taken before that still holds it.

Keep storage credentials separate from encryption secrets. Use native secret stores where practical and a locally encrypted credential store with explicit unlock behavior otherwise. Do not store repository secrets in a synced tree or pass them in command arguments, URLs, logs, crash attachments or telemetry. Local H2 state contains sensitive filenames and history even when remote encryption is correct; protect state files with restrictive permissions and document full-disk encryption/at-rest protection assumptions. A service configured for unattended unlock necessarily stores or obtains a usable key on that trusted host.

Recovery drills MUST prove that a clean installation with repository access and the recovery kit can reconstruct content without any original local DB. Restoring an old DB is not permission to reuse an old actor incarnation. Preserve unsynced local files before rebuild, and treat old local transfer state as evidence to reconcile rather than blindly republishing it.

## 5. Leakage and fixed-size limits

Every persisted syncr object has wire size B, including encrypted metadata and commits. This hides exact per-object plaintext length, and random names remove direct user path correspondence. The provider can still observe:

- Repository existence, total object count and aggregate storage consumption.
- Generic namespaces distinguishing commits from other objects.
- Actor incarnation identifiers, sequence numbers and sequence buckets in commit paths (ADR-019), revealing writer count and publication progress even without observing the original upload timing.
- Upload/download timing, frequency, client network addresses and access patterns.
- Reuse of an existing encrypted object and approximate relationships inferred from traffic.
- Public bootstrap parameters and the fact that this is a syncr repository.

There is no cover traffic, ORAM or anonymity promise. Batching and padding reduce some leakage but do not make the repository “mean nothing” in an information-theoretic sense. The user-facing guarantee is unreadable file data and private application metadata without the key, subject to the stated leakage.

## 6. Freshness, rollback and forks

AEAD authenticates bytes; it does not say whether they are the newest bytes. Keep durable per-author authenticated history anchors and previously accepted membership/checkpoint epochs. Reject contradictory uses of an actor sequence, hash-chain forks and state older than a protected observed anchor. Distinguish delayed/missing predecessors from proven contradictions and report both accurately.

A provider can indefinitely hide unseen updates or show isolated clients different authentic subsets. A new client or one that lost all trusted state cannot determine the latest repository state from that provider alone. A trusted peer transfer, external monotonic checkpoint or independent witness is required for stronger freshness assurances. None is silently assumed by v1. These limits also constrain device retirement and garbage collection: a maintenance protocol cannot infer all-client quiescence from a stale listing.

## 7. Transport and plugins

Use HTTPS for WebDAV and Dropbox. For FTP-family support, prefer FTPS with certificate and hostname validation and an encrypted data channel; plain FTP is a deliberate legacy setting because payload encryption does not protect login credentials. Apache Commons Net documents that FTPS hostname verification is disabled by default, so the plugin MUST explicitly enable it and test failures. [FTPSClient documentation](https://commons.apache.org/proper/commons-net/apidocs/org/apache/commons/net/ftp/FTPSClient.html)

Provider endpoints are user-configured. Validate redirects and avoid forwarding authorization to a different host. Bound connection/read deadlines, retries and response parsing. OAuth tokens use minimal suitable scopes, PKCE where applicable and safe refresh-token storage. See [STORAGE-PLUGINS.md](STORAGE-PLUGINS.md).

Plugin installation is deliberate and version checked. Pin dependencies, verify published plugin/release provenance, maintain a dependency inventory and avoid automatic remote code loading from repository contents. Out-of-process plugin isolation is a separate future project.

The CLI-to-daemon control channel uses a filesystem-addressed Unix-domain socket restricted to the owning OS user, never a TCP port (ADR-020). The current implementation sets the configuration directory to mode 0700 and the socket to 0600 on POSIX filesystems; on Windows it relies on the user profile directory's inherited ACL. A custom configuration directory MUST provide equivalent protection. Cross-user ACL enforcement needs platform-specific validation; functional socket tests alone do not prove it. Named pipes were considered but are not implemented. The separate web UI uses authenticated loopback HTTP with same-origin and CSRF protection (SYN-037); this does not authorize remote control or a bind beyond loopback.

On loopback, `ui.url` contains only the address. The native `X-Syncr-Token` credential in `ui.token` rotates at startup, invalidating any older values held by browsers. `syncr ui` obtains a one-use code on the private socket. It expires in 60 seconds. Prefer `syncr ui --open` to avoid printing a live link. Keep links out of logs and screenshots.

The empty shell and its static assets contain no user data. A successful exchange delivers a new random session in an uncached page. The tab removes the code from the address, saves the session in origin-scoped `sessionStorage` and sends it in `X-Syncr-Session` on same-origin requests. No local browser credential goes into a cookie, which would travel to other ports too. This relies on trusted page scripts and the security of the browser profile. Sign out to revoke the session immediately. The daemon keeps up to 128 sessions in memory for at most 12 hours and discards all sessions and outstanding codes at restart.

`--ui-origin` does not change that bind: it names the origin of a local reverse proxy the operator runs, so that the page that proxy serves is served at all. A page at any other origin is still refused, and the cookie remains `HttpOnly; SameSite=Strict`, so an allowed origin only helps a page actually served from it. That published entrance requires a password (`--ui-password-file`, minimum eight characters, Argon2id verifier held in memory, five guesses a minute). It rejects loopback login links and accepts neither local sessions nor native credentials. A request can claim either entrance — the headers that distinguish them are the client's — and gains nothing by claiming the one whose secret it does not hold. A sign-in lasts seven days, is held in memory only, and does not survive a daemon restart. The operator still owns what the proxy exposes and how: the password travels in the clear unless the proxy terminates TLS or the network encrypts it (a WireGuard or Tailscale address does, a plain HTTP listener on a shared LAN does not), and anyone who reaches the proxy and knows the password has the daemon's full interface. See the [SYN-004 decision and evidence record](probes/SYN-004.md).

## 8. Rotation, retirement and maintenance

Changing a passphrase can rewrap the root without rewriting data, but a provider can retain the old wrapper. It does not revoke someone who already learned the root. Rotating storage credentials restricts provider access; it does not revoke decryption of downloaded ciphertext. Future-access revocation requires an authorized membership change, an independently random replacement epoch root, distribution through trusted channels only to retained devices, and rejection of old-epoch publication. Never derive a revocation epoch secret solely from the old shared root and public epoch values, and never wrap it only with a key available to retired devices. New recovery material MUST include authorized access to the new epoch and relevant historical keys. Test that an old recovery kit cannot decrypt newly published objects. Historical confidentiality cannot be retroactively recovered from a former member.

Retirement (SYN-027, `syncr repo retire`) implements this within the shared-passphrase model, where holding the passphrase is membership. Any member MAY retire another device; it moves the repository to the next epoch: an independently random epoch root, a new root secret and a **new passphrase**, which is the trusted channel, entered by the user on each retained device (`syncr repo passphrase`) and never derived from anything a retired device holds. The MEMBERSHIP record for the new epoch is sealed under the new keys and carries the old root, so retained devices keep reading history while a retired device reads nothing sealed from the new epoch on (FORMAT.md section 8); the old bootstrap is deleted where the provider allows. Fencing is by actor: the record fixes the last commit of the retired actor that the retiring device had indexed, every member marks anything above it invalid, and checkpoints vouching beyond it are not adopted. A member that still runs with the old passphrase sees the new record on its next poll and stops publishing until the passphrase is updated; what it published under the old keys before noticing stays accepted, because its actor is not fenced. A retired device that opens its folder with the new passphrase is refused and joins again under a fresh actor with `syncr repo rebuild --force`, which keeps every local file (unsynced edits become siblings). Acknowledgment of an epoch is the epoch carried by an actor's newest commit; `syncr repo members` shows it.

Known limits: the retired device keeps every object it downloaded and the old passphrase, so nothing published before the rotation becomes confidential again; a provider that cannot delete keeps the old bootstrap, readable with the old passphrase but useless beyond its epoch; the fence is what the retiring client had indexed, so a commit the retired device published before retirement that no member had yet fetched is lost with it; a retired device that also holds provider credentials can still delete or corrupt objects until those credentials are rotated with the provider, which syncr cannot do for it; and a member that never polls (an offline client running an old version) publishes under the old keys until it does, its commits readable to members but unreadable to anyone holding only the new passphrase if the old bootstrap was deleted, which is why the old root travels inside the membership record. Owner-signed membership remains future work: signatures stop a member from writing in the name of another, not from retiring it, deleting shared files or publishing unwanted ones. SYN-031 disables physical GC and old-namespace deletion: the current observational listing contract cannot establish a complete roster or exclude unseen in-flight writers. INTENT/ACK records and grace periods do not authorize deletion. Planning, export and switching remain available. Repository re-creation into a fresh namespace (SYN-035, `syncr repo recreate`) is the practical form of full key rotation in v1: every object is re-uploaded under a fresh root and, with a new passphrase, nothing a former member holds opens the new repository; the old namespace is retained because complete participation cannot currently be proved.

## 9. Security delivery gates

M0: threat-model review, KDF/nonce/framing decisions and bounded trust bootstrap. M2: known-answer vectors, malformed-input tests, ciphertext swapping/replay/truncation rejection and key recovery. M3: actor rollback, crash recovery, path escape and race tests. M7: membership/key rotation and maintenance review. M8: independent review of crypto composition, parsers, plugin trust, credential storage and recovery; remediation before beta promotion. M9: release provenance and a documented vulnerability-reporting channel owned by the maintainers.

Security claims MUST be supported by tests and reviewed implementation. This roadmap does not treat proposed algorithms as an audit result.

## SYN-031 enforced boundaries

Local I/O refuses noncanonical/nonportable paths, reserved top-level `.syncr*` names and existing symlink components, including checks after apply downloads and hooks. File streams refuse a symlink at the final component. Restore uses unique temporary files so an ordinary file with the former temporary suffix is preserved. These checks do not claim isolation from a malicious process controlling the trusted local OS and racing every filesystem operation.

Private configuration and secret files use owner-only POSIX permissions or explicit owner ACLs on Windows; writes stage protected bytes and atomically replace the destination. A failure to enforce permissions is an error. Unattended secrets are protected plaintext files, not an encrypted vault. The authenticated web form API caps request bodies at 64 KiB; its token and origin checks remain in force.

The configuration directory, passphrase files, credentials files, private keys, relay credentials and the web interface password file MUST lie outside every synchronized folder. Creating, joining, registering or pairing a folder checks them against that folder and every registered one, before anything is written: a new folder that would contain a secret already in use is refused as well. Locations are compared as the operating system resolves them, through symbolic links and by the volume's own rules for case, including for names that do not exist yet. An error names the location and the remedy, never what the file holds. A folder registered with a misplaced secret by an earlier version stays in service and is reported with a warning, because stopping it would not remove the secret from its history. The check covers the files Syncr is told about: a copy a person keeps elsewhere in the folder is synchronized like any other file.

Parser tests cover truncation, malformed UTF-8/counts/flags and repeated subtree amplification. Checkpoint records MUST stay inside the history they cover and the bounded adoption budget. Physical deletion remains unavailable until the release can demonstrate complete enrollment and publication fencing. See the [review evidence](security/SYN-031.md) for exact scope and limits.

Accepted epoch/bootstrap observations and recreation targets now persist in local `epoch.anchor` state; a replayed older epoch or same-epoch bootstrap fork is refused after restart. Interrupted key rotations retain exact encrypted control bytes locally and resume under the state lock. These anchors cannot prove the newest state for a fresh client and cannot survive an attacker replacing all trusted local state.

## SYN-044 planned P2P boundary

**Design contract; not a shipped security claim.** SYN-044 fixes the initial two-device LAN/VPN boundary. [P2P.md](P2P.md) defines the normative enrollment, handshake, resource limits, state transitions and verification cases. Implementation and evidence belong to SYN-045 through SYN-049. The current implementation and SYN-031 limits above remain in force.

### Device approval and repository access

An installation has its own Ed25519 device key, identified by the SHA-256 fingerprint of its TLS public key's SubjectPublicKeyInfo encoding. The operator explicitly approves the full peer fingerprint at each endpoint through a trusted channel before connecting. There is no automatic first-use trust. The separately configured peer endpoint requires a full TLS 1.3 mutual handshake with the approved pins; early data and session resumption are disabled initially. Explicit addresses select a route, never a trusted identity. Certificate renewal with the same approved key preserves the pin; replacing the key requires approval again. The Unix-domain control socket and authenticated loopback web UI retain their existing local boundaries; the peer listener cannot dispatch administration requests.

A device pin alone grants no repository access. A protected local grant binds that device, the selected repository and its approved actor incarnation to one local root. Only repository identifiers and approved protocol fields cross the connection; a peer cannot select a local filesystem path. The per-root actor still identifies a causal writer incarnation and MUST change when state continuity cannot be proved. A replacement actor requires explicit grant approval even when the device key survives. Pairing one repository does not approve another, and a repository grant does not grant remote administration.

Enrollment pins the repository ID, immutable format settings, bootstrap epoch/hash and available trusted history anchors. The passphrase is entered separately through protected local input. Before current-epoch proof, only the grant's bounded encrypted bootstrap/membership retrieval is allowed; a known retired actor is denied repository access. Both parties then prove knowledge of the current epoch through the domain-separated HMAC transcript fixed in [P2P.md](P2P.md): fresh nonces, ordered device and actor identities, repository, epoch, bootstrap hash, version and roles, inside the already pinned TLS connection. The proof uses a dedicated HKDF subkey; it neither transfers plaintext keys nor signs persisted history. Unknown devices, wrong pins, missing grants, invalid proofs and unsupported versions fail before history/object access. Credentials, passphrases and proof values stay out of logs.

### Epoch changes and offline limits

P2P preserves shared-passphrase membership and the existing actor fences; the MEMBERSHIP retained list remains informational, not a device authorization list. Retirement revokes the affected grant and closes its sessions. Learning a newer epoch fences publication under the old keys and requires current-epoch access checks again. Retained devices receive the new passphrase through a trusted channel; the peer endpoint does not automatically distribute it or grant a fresh actor. Once current access is established, immutable older-epoch history from nonretired actors remains acceptable. Forwarded historical authors need not equal the live peer's approved actor, and each record still passes ordinary repository, membership, chain and dependency validation.

An offline device cannot know about an unseen rotation and can capture history under its last trusted epoch. This is disclosed in status; it does not establish repository-wide freshness. A higher bounded epoch reported by a pinned, actor-granted peer raises the durable observed floor and fences publication across restart, while the accepted epoch/bootstrap hash changes only after verified unlock. The unverified hint can deny availability but cannot authorize a new key. Same-epoch hash disagreement preserves a durable refusal; independently started rotations can produce an authenticated fork, which timestamps or arrival order never resolve. The existing 1,024-epoch reconstruction bound applies. P2P recreate/switch is unsupported in this initial profile and refuses before writing; an already validated recreation fence in restored local state stops the root for explicit recovery, without following a peer-supplied destination. Fresh clients and clients that lose all trusted anchors still need trusted enrollment/recovery material; no peer exchange can prove state that neither endpoint has seen.

### Durable history and recovery

Local capture retains complete immutable ciphertext and publication records before reporting a change as locally recorded, including successive observed versions while the peer is offline. Per-peer durable receipt, validation/indexing and filesystem application remain separate states. Receipts bind the peer and receiver-store generation to exact repository/object identities and ciphertext hashes; a socket write, partial object, unforced file or database transaction is insufficient. Receipt is a trusted peer's storage acknowledgment, not proof of original authorship, successful application or future hardware availability. A rebuilt receiver gets a new store generation and requires re-inventory; stale receipts cannot prove that its new store contains data.

Required history, conflicts, tombstones, ancestry, bootstrap/membership records and recovery anchors remain retained. Disk exhaustion stops further durable acceptance and reports an actionable error without deleting required history or claiming delivery. Physical GC and automatic old-namespace deletion stay disabled, including after all known peers acknowledge. Device credentials, grants and local state use owner-only protected storage and the existing forced-write boundaries; supported-platform power-loss limits remain those in [SYN-004](probes/SYN-004.md). Recovery preserves local files, allocates fresh actors when required and repeats approval after trust-state loss. Neither the TLS identity nor P2P receipts strengthen v1 into a defense against malicious authorized epoch-key holders or a compromised local OS/plugin. SYN-050 MUST preserve these identities and immutable history when adding a persistent SFTP destination.

### SYN-045 endpoint implementation

The Java peer endpoint now implements pinned TLS 1.3, explicit persisted actor-bound grants,
locked control-only enrollment, current-epoch proof and durable publication fencing.
[Implementation API and reproducible security evidence](probes/SYN-045.md) describe its
bounds and independent-JVM tests. Supported setup, retained-store replication and integrated
LAN/VPN acceptance still belong to SYN-046–049.

## SYN-051 relay trust boundary

**Design contract; not a shipped relay security claim.** [RELAY.md](RELAY.md) fixes the
admission and tunnel boundary for SYN-051
and the parent SYN-043. A relay is trusted
for availability and pair routing metadata only. It can refuse, delay, drop, close or
correlate a route; it is not trusted with repository authorization or content.

The operator issues reciprocal, short-lived credentials signed by an admission issuer.
Claims bind one relay, pair, repository, device, peer device, credential ID and validity
window. The relay verifies the issuer signature and the client's proof of possession of its
existing Ed25519 device key. A copied credential therefore cannot be presented as another
device, and a credential does not contain a repository key, passphrase or object secret.
Revocation stops new routes; it does not erase keys or plaintext already held by a client.

The two client channels use an outer TLS connection authenticated to the configured relay
SPKI. The relay control exchange is bounded and connection-bound: REGISTER creates one
pending channel, REGISTERED returns a one-time channel token, BIND consumes it, and READY
is sent only after exactly two reciprocal channels are matched. Tokens, registrations and
route generations are never accepted on a different connection and are not persisted by
the relay.

After READY, the relay copies the existing inner peer TLS byte stream without terminating
or parsing it. PeerIdentity pins, current epoch/bootstrap proof, repository grants and
PeerSession authorization still decide whether history or objects can be served. Relay
admission cannot bypass a retired actor, wrong repository, stale epoch or missing grant.
Inner TLS/PeerWire integrity detects relay mutation, injection, truncation and reordering;
availability attacks remain possible and result in reconnect or pending delivery.

The relay can see source IPs, device/pair/repository identifiers, route lifecycle, timing,
duration, direction and byte volume. It MUST NOT log credentials, signatures, certificates,
tokens, keys, plaintext, filenames or tunnel payloads. Buffer, registration, idle, channel
and rate ceilings are enforced with backpressure. The relay stores no repository objects or
offline changes, so delivery needs both clients online.

## Local credentials and published access (ADR-076)

A proxy origin MUST use HTTPS. TLS terminates at the proxy, which forwards to
the loopback listener. A new CLI configuration for plain FTP MUST include
explicit local consent even if a different device created the invite.

For macOS, a `.syncr-keychain` reference selects an existing generic password
in the login keychain. The CLI and daemon MUST fail if the reference is invalid,
the service is unavailable or access is denied. A reference is local setup
data, separate from the recovery kit. Ordinary passphrase files and secrets
written by the web UI remain plaintext on the trusted device. Protect their
backups and use disk encryption. See [setup](GETTING-STARTED.md#macos-keychain).

## Local dashboard administration (ADR-077)

The daemon MUST require an authenticated local dashboard session for
`/api/startup` and every route under `/api/local/`. It MUST reject requests
through a published origin even when the user has signed in. State changes
require POST and the dashboard's existing same-origin checks.

The dashboard can select a supported login mode. It MUST NOT supply the
executable or its arguments. The daemon selects the installed launcher and
changes only the current user's startup registration. An exported recovery
kit contains configuration and needs separate protection.
