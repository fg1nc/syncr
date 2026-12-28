# Storage plugins

Status: the SPI and first-party providers are implemented. This is the author contract (SYN-011, SYN-021). Milestones are defined in the [roadmap](../ROADMAP.md); repository framing and trust rules belong to [PROTOCOL.md](PROTOCOL.md) and [SECURITY.md](SECURITY.md).

> The key words **MUST**, **MUST NOT**, **SHOULD**, **SHOULD NOT** and **MAY** in this
> document are to be interpreted as described in BCP 14
> ([RFC 2119](https://datatracker.ietf.org/doc/html/rfc2119),
> [RFC 8174](https://datatracker.ietf.org/doc/html/rfc8174)) when, and only when, they
> appear in all capitals. They bind an implementation; the same words in lowercase are
> ordinary prose and carry no requirement.

## Boundary and compatibility

The sync engine owns paths, versions, vector clocks, encryption, chunk assembly and conflict handling. A storage plugin moves opaque bytes under opaque object names. It MUST NOT interpret synchronized files or decide whether a version wins.

The baseline is Java 25, validated by the [SYN-004 dependency probes](probes/DATABASE.md), with Gradle modules and a versioned `syncr-storage-spi`. Gradle generates the client registry from Java service descriptors. Both the JVM client and the native image instantiate factories directly. Standalone library consumers without an installed registry retain `ServiceLoader` discovery. [Java ServiceLoader](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/util/ServiceLoader.html)

A provider descriptor declares its ID, SPI major version, configuration schema and capabilities. Startup rejects duplicate IDs and incompatible versions. Hot replacement is deferred. Plugins execute as trusted code in the daemon process: class loading is not a security sandbox.

Repository object size `B` is fixed at initialization, 1 MiB by default ([FORMAT.md](FORMAT.md)). Every persisted syncr object, including bootstrap, metadata, commits and data, uses the same complete size. Providers MUST NOT add empty completion markers or small mutable pointer files. Separate namespaces can expose object roles; names, counts, traffic and activity remain observable. Protocol framing reserves space inside `B` for authentication and headers, so plaintext capacity is smaller than `B`. Large metadata uses multiple objects. These are protocol responsibilities, independent of provider upload-session boundaries.

## Minimum contract

The Java shape is `io.fginc.syncr.storage.spi.StorageProvider`, opened by a `StorageProviderFactory`. The registry checks for duplicate ids and incompatible SPI versions (SYN-011). Conceptually:

| Operation | Contract |
|---|---|
| `open(config, credentials)` | Create a bounded-resource session; validate configuration without logging secrets. |
| `list(namespace, pageToken)` | Return object names and an opaque continuation token; expose whether enumeration is complete. |
| `get(objectId, destination)` | Stream bytes with a bounded response size; distinguish absence from access or transport failures. |
| `put(objectId, replayableSource, length)` | Upload the exact previously frozen object bytes under a unique name; retries reuse those bytes. |
| `close()` | Release resources; document how cancellation affects outstanding operations. |

The required substrate offers eventual discovery and retrievability of successfully stored objects. It need not offer distributed locks, atomic rename, transactions, ordered listings or conditional writes. The core allocates collision-resistant names and never repurposes a committed name. A provider MUST NOT silently choose another name, append an extension or overwrite a different existing object. Where the substrate cannot enforce exclusivity, correctness relies on unique names, exact retry bytes and cryptographic verification; a preliminary existence check does not create atomicity.

### Two writers, one name

A put that finds nothing under its name can still meet another writer before it publishes. The contract for that moment is the one for an existing name: identical bytes are a success for both, and with different bytes one writer wins, the others report `INTEGRITY_FAILURE` and the first bytes stay. A provider whose substrate has a no-replace operation MUST publish with it. Where the substrate has none, the provider MUST declare that by overriding `racingWriters()` in its conformance test, and the limitation belongs in this table:

| Provider | Two writers with different bytes at the same moment |
| --- | --- |
| Filesystem | Excluded: a hard link, or a claim file and a rename on a volume without hard links. |
| SFTP | Depends on the server's rename. OpenSSH refuses an existing name in one step on a filesystem with hard links. A server that looks first and renames afterwards, like the embedded Apache MINA one, can confirm both. |
| WebDAV | Depends on the server. Apache `mod_dav` evaluates `If-None-Match` before it receives the body, so an upload overlapping another can replace it and both are confirmed. Nextcloud locks the name and answers 423 to the other writer, a retryable failure. |
| FTP, FTPS | Not excluded: the protocol has no exclusive rename. A server replaces the name, or refuses with a 553 that is reported as `FORBIDDEN`. |
| Dropbox | Excluded as the service documents write mode `add`; exercised against the fake API only. |

The names the engine allocates are what keeps ordinary writers apart on every backend. This rule covers the rest, such as two copies of one device's state.

The [SYN-004 provider evidence](probes/STORAGE.md) tabulates minimum guarantees, list/get/put outcomes, the adapters' stronger assumptions and executable coverage for filesystem, SFTP, WebDAV, FTP/FTPS and Dropbox. An adapter MAY use rename or conditional creation internally; neither is a requirement of the SPI or the commit-last protocol. Local protocol servers and an API fake establish reproducible behavior, while live-service interoperability remains a separate validation gate.

Optional capabilities include change cursors, longpoll, range reads, conditional creation, atomic move, upload sessions, batch writes and deletion. Advertising a capability requires passing its tests. Deletion remains unused until the maintenance milestone; its absence does not prevent synchronization.

### Pinned server identities (`ServerTrust`)

A provider whose configuration pins *which* server it will talk to — an SSH host key, a pinned certificate — refuses an unknown one rather than learning it, because the credentials go to whoever answers on that address. That refusal leaves a person with nowhere to go, so such a factory MAY also implement `io.fginc.syncr.storage.spi.ServerTrust`, and a front end can then put the refusal as a question.

| Operation | Contract |
|---|---|
| `probe(config)` | Ask the server what identity it presents and abandon the connection with the answer. Offer no credential; write nothing. Report `TRUSTED`, `UNKNOWN`, or `CONFLICT` when the store holds a different — or revoked — identity for that server. |
| `trust(config, fingerprint)` | Record that identity, after asking the server again and finding it still presents that exact one. `TRUSTED` is a no-op rather than a second line. `CONFLICT` MUST throw: an identity already recorded is never replaced from here. |

The split matters. `probe` is what a dialog is drawn from, `trust` is what a person's yes performs, and the fingerprint travels between them so that what gets written is what was read — not whatever answers a moment later. `CONFLICT` is deliberately not a stronger prompt: from inside the client, a server that changed its key and a server that was substituted are the same observation, and only the operator can tell them apart.

`syncr-storage-sftp` implements this over `~/.ssh/known_hosts`; the web UI's "Trust this server?" dialog and `syncr init --trust-host-key` are the two front ends.

## Plugin author guide

Include a third-party plugin as a CLI build dependency visible at compile time and runtime. Rebuild the JVM distribution and native image to pick up changes. Adding a JAR to an already built client does not extend its registry. There is no sandbox: the process trusts the plugin with credentials and ciphertext (ADR-010). The filesystem provider in `syncr-storage-local` is the reference implementation of the minimum contract. Setup refuses a filesystem location inside a synchronized folder, and a synchronized folder that would contain or lie in a repository in use (ADR-087); a provider that stores elsewhere cannot be checked.

### Lifecycle

1. **Discover.** Implement `StorageProviderFactory`, register the class name in `META-INF/services/io.fginc.syncr.storage.spi.StorageProviderFactory`, and return a stable `id()` (`filesystem`, `webdav`, `my-backend`). The `:syncr-cli:generateStorageRegistry` task reads descriptors on the production runtime classpath and emits direct calls to public no-argument constructors in deterministic order. The CLI installs this registry before parsing commands. The daemon and web UI obtain it through `Providers.discover()`.
2. **Version.** `spiMajorVersion()` MUST equal `Providers.SPI_MAJOR_VERSION` (currently 1). A mismatch is `FailureKind.UNSUPPORTED` at startup, naming the plugin and both versions. Duplicate ids are `INVALID_CONFIGURATION`.
3. **Open.** `open(config, credentials)` validates configuration, builds a bounded-resource session, and fails before any transfer if the settings cannot work. Secrets live only in `Credentials` (never in `config`, never in URLs, never in `toString()`). `INVALID_CONFIGURATION` is for a setting the user can fix; `AUTH_REQUIRED` is for a rejected login.
4. **Use.** The engine calls `list`, `get`, `put`, optional advertised methods, then `close()`. Sessions are not shared across roots. `close()` is idempotent and MUST NOT log payloads.
5. **Retry.** After `PutOutcome.UNKNOWN` the engine reopens the same `ReplayableSource` under the same `ObjectKey`. Do not mint a new name.

```java
public final class ExampleFactory implements StorageProviderFactory {
    public String id() { return "example"; }
    public int spiMajorVersion() { return Providers.SPI_MAJOR_VERSION; }
    public StorageProvider open(Map<String, String> config, Credentials credentials) {
        String root = config.get("root");
        if (root == null || root.isBlank()) {
            throw new StorageException(FailureKind.INVALID_CONFIGURATION, "example provider needs 'root'");
        }
        return new ExampleProvider(Path.of(root));
    }
}
```

### Capabilities

`Capabilities` is a record of optional flags. The substrate is `Capabilities.minimum()`: list, bounded get, replayable put, close. Advertise a flag only after its conformance tests pass.

| Flag | Meaning | Default when false |
| --- | --- | --- |
| `changeCursor` | `changeCursor(namespace)` returns a recursive cursor | empty optional |
| `longPoll` | `awaitChange(cursor, timeout)` blocks until something beneath the cursor changes | `UNSUPPORTED` |
| `rangeRead` | range GET | unused; full-object get is required |
| `conditionalCreate` | put can refuse to overwrite (WebDAV `If-None-Match: *`) | compare existing bytes after the fact |
| `atomicMove` | giving an upload its final name cannot replace a different object (filesystem; SFTP when the server renames exclusively) | unique names plus byte compare |
| `uploadSessions` | chunked upload protocol of the substrate | one put of exactly `length` bytes |
| `batchWrites` | several objects in one round trip | one object per put |
| `delete` | `delete(key)` removes one object | `UNSUPPORTED`; the object stays |

`parallelTransfers()` is a number rather than a flag: how many `get` and `put` calls, each for a different key, one session serves at the same time. It defaults to 1 and the engine never exceeds it. A provider that returns more MUST accept overlapping calls, including while it reconnects or creates a namespace. WebDAV and SFTP return 4. FTP has one control connection and stays at 1, as do the filesystem, where there is no round trip to hide, and Dropbox, whose write contention has not been measured. [SYN-029](probes/SYN-029.md) has the numbers behind this.

Calling an unadvertised optional method MUST throw `StorageException` with `FailureKind.UNSUPPORTED` and leave stored bytes untouched. The shared suite asserts this for `delete` and `awaitChange`.

### Errors

Throw `StorageException` with one of:

| Kind | When | Transient? |
| --- | --- | --- |
| `NOT_FOUND` | get/head of an object that is absent or not yet visible | yes |
| `AUTH_REQUIRED` | 401, bad password, expired token | no |
| `FORBIDDEN` | 403, authenticated but not allowed | no |
| `RATE_LIMITED` | Explicit throttling such as HTTP 429/503; preserve `retryAfter` when supplied. Generic FTP 4xx is a transport failure. | yes |
| `QUOTA_EXCEEDED` | 507, FTP 552 | no |
| `RETRYABLE_TRANSPORT` | timeouts, resets, 423 locked, other 5xx | yes |
| `INTEGRITY_FAILURE` | different bytes under an existing name; oversize read; truncated ciphertext | no |
| `UNSUPPORTED` | unadvertised optional operation, or SPI version mismatch | no |
| `INVALID_CONFIGURATION` | missing url/root, http without `allowHttp`, redirect, bad trust store | no |

Do not put passwords, tokens or object payloads in the message. `Credentials.toString()` is already redacted. Authentication and configuration failures pause jobs; transient errors use capped exponential backoff with jitter.

### Configuration

`config` is non-secret and MAY be persisted. `credentials` are secret and are not. Typical keys:

| Provider | `config` | `credentials` |
| --- | --- | --- |
| filesystem | `root`, `pageSize` | none |
| webdav | `url` (https), `user`, `proxy=host:port`, `trustStore`, `allowHttp`, `pageSize`, `timeoutSeconds` | `password`, `trustStorePassword` |
| sftp | `host`, `port`, `user`, `root`, `knownHosts`, `identity` | `password`, `keyPassphrase` |

A plugin that needs a capability the substrate does not offer (a compare-and-swap on a store that cannot) fails at `open` with `UNSUPPORTED` or `INVALID_CONFIGURATION`, naming what is missing. It MUST NOT pretend the capability exists.

## Completion, retries and discovery

Uploads have three outcomes: confirmed, definitely failed, or unknown. A timeout after sending bytes is unknown: the object might already exist. Persist the job, retry with identical bytes, or fetch the object to verify it before marking success. Never generate a new nonce and different ciphertext under the same object ID on a retry.

Partial objects can be visible while a weak backend receives a write. Readers accept only complete, authenticated protocol objects of exactly `B`; incomplete objects trigger deferred retry, not application of a partial version. Published commit records can appear before their referenced objects because listings and reads can lag. Keep such commits pending until every required dependency is available and verified.

Normalize provider errors into `NOT_FOUND`, `AUTH_REQUIRED`, `FORBIDDEN`, `RATE_LIMITED`, `QUOTA_EXCEEDED`, `RETRYABLE_TRANSPORT`, `INTEGRITY_FAILURE`, `UNSUPPORTED` and `INVALID_CONFIGURATION`. Preserve safe diagnostic context and optional retry delay. Authentication and configuration failures pause affected jobs; transient errors use capped exponential backoff with jitter. Exhausted retries remain visible and recoverable, never silently dropped.

Listings are observations, not snapshots unless a capability explicitly guarantees that. Deduplicate names, tolerate reordered entries, finish pagination for both objects and child namespaces, and persist discovered work before advancing the cursor. Child namespaces can occur on any page; stopping after the first page can permanently hide actors. Regularly repeat enumeration to recover missed changes. An absent object is not a file-deletion instruction; only an authenticated version tombstone has that meaning. Provider change feeds accelerate this process without replacing protocol verification.

Listing cost is a design input, not only a plugin concern. The current engine combines cheap change hints with periodic full enumeration; an unchanged hint cannot certify that no commit was hidden or delayed. [COST-MODEL.md](COST-MODEL.md) tabulates the exact fixed-size overhead, discovery requests and fresh-client bootstrap volume, distinguishing current recursive enumeration from a potential recent-bucket fast pass under ADR-019. Directory pages in the SPI do not necessarily imply server-side pagination, and a change cursor does not eliminate reconciliation cost.

## Delivery sequence

**Filesystem reference provider, early milestones.** Establish the common contract against a local repository directory. Validate streaming, fixed object sizes and retry behavior before network providers. Test mounted storage disconnection separately from ordinary local disks. Keep repository and client state outside the watched tree.

An upload is written to a hidden `.tmp-` file beside its object, flushed, and then published without ever replacing a name. `ATOMIC_MOVE` is not used for that on its own: it replaces an existing file on macOS and Linux.

| Volume | Publication | Exercised with the conformance suite |
| --- | --- | --- |
| With hard links: APFS, HFS+, ext4, NTFS and most others | The final name is a hard link to the finished file, which fails when the name exists. The temporary name is then removed. | APFS and HFS+ images; the Linux and Windows builds use their own temporary directory |
| Without hard links: exFAT, FAT, SMB shares mounted by macOS | A hidden `.claim-<name>` file, created exclusively, holds the SHA-256 of the bytes the name is for. Its holder renames the finished file into place if the name is still free, then removes the claim. | exFAT and FAT32 images and a Samba share on macOS, and a simulated volume in every build |

On both, a second writer with the same bytes succeeds and one with different bytes gets `INTEGRITY_FAILURE`. A volume that offers neither operation fails with `RETRYABLE_TRANSPORT`; there is no fallback to a plain rename.

What a crash can leave behind is hidden from listings. A `.tmp-` file can be deleted when no client is writing, including one that is a second hard link to a published object. A complete claim lets the same bytes through, so the retry of the interrupted upload finishes and removes it; a different writer is refused with a message naming the file. A claim cut off before its digest was written, for example by pulling out the drive, makes that one object fail with a retryable error for up to ten minutes by the volume's own clock, after which the next attempt replaces it.

Limits:

- Writers running a syncr version that publishes with a plain rename are not excluded.
- A network share is as good as its server's exclusive creation and the client's directory cache. One was exercised: Samba, through two independent macOS mounts. When one client sees hard links on a share and another does not, the linking client waits for the other's claim, and answers `UNKNOWN` if it stays.
- HFS+ can report a new object missing for an instant while its temporary name is removed. Readers treat it as `NOT_FOUND` and retry.
- FAT stores directory times in steps of two seconds, so `changeToken` can miss a second change within them; periodic enumeration finds it.

To run the suite on a volume of your choice, set `SYNCR_TEST_VOLUME` to a writable directory on it and run `./gradlew :syncr-storage-local:test --tests '*LocalVolumeConformanceTest' --rerun`.

**SFTP, SYN-036.** The filesystem layout on a remote host over SSH, built on Apache MINA SSHD: objects are files under `<root>/<namespace>/<name>`, uploads go to a temporary name beside the object and are renamed into place, and because an SFTP rename does not replace an existing name a race on one name is detected and resolved by comparing bytes, as far as the server renames exclusively (see "Two writers, one name"). Host keys are verified strictly against a known-hosts file (unknown hosts are rejected, never learned); authentication is by private key (the usual `~/.ssh/id_*` files or a configured identity) or password, with the password and key passphrase carried as `Credentials` and never persisted. Timeouts are bounded; the conformance suite runs against an embedded MINA server in CI. [Apache MINA SSHD](https://mina.apache.org/sshd-project/)

**WebDAV, implemented (SYN-020, SYN-021).** `syncr-storage-webdav` on the JDK's `java.net.http` client, no dependency: `PROPFIND Depth: 1` listings parsed by a bounded, entity-free XML parser that inspects each entry's own status (a 403 entry is neither listed nor mistaken for absent); streaming GET with the caller's bound; a single PUT per object with `If-None-Match: *` so an existing name is not overwritten (a server can still let two overlapping uploads through, see "Two writers, one name"), the loser of a race comparing bytes, and a shorter resource that is a prefix of ours completed as an interrupted upload; no LOCK, MOVE or ETag dependency. HTTPS required (plain http only for a loopback test server with `allowHttp`), private CAs through `trustStore`, system proxy or `proxy=host:port`, basic authentication with the password carried as `Credentials`. Redirects are reported as a configuration error naming the target, not followed with a body. 401/403/404/423/429/503/507 map to the SPI's failure kinds. Live interoperability: Nextcloud 31 (SabreDAV) and Apache httpd 2.4 `mod_dav`, both from `docker/compose.yaml`.

**WebDAV, M5.** Use HTTPS, `PROPFIND Depth: 1`, explicit URI encoding and a bounded XML parser with external entity resolution disabled. Inspect each `207 Multi-Status` entry; the overall status can describe partial failure. Handle 412 preconditions, 423 locks and 507 insufficient storage distinctly. MOVE and ETags are optional optimizations, not global coordination. Honour system proxy settings and explicit proxy configuration; corporate WebDAV is commonly reached through one. [WebDAV RFC 4918](https://www.rfc-editor.org/info/rfc4918/)

**FTPS and FTP, implemented (SYN-022).** `syncr-storage-ftp` on Commons Net: binary mode, passive/EPSV, bounded connect, control and data timeouts, `MLSD` listings where the server offers them; uploads go to a temporary name and are renamed into place, an existing name is compared byte for byte first (identical is a retry, a shorter prefix an interrupted upload to complete, anything else refused); a dropped control connection is reopened once and the operation retried. FTPS is explicit `AUTH TLS` with endpoint (hostname) checking and `PROT P`; a server that refuses TLS or a protected data channel is a configuration error, never a downgrade; private CAs through `trustStore`. Plain FTP requires `allowInsecure=true` because it sends the password in clear. Reply codes 530/550/552/553/4xx map to the SPI's failure kinds. Tests run against an embedded Apache MINA FtpServer, plain and with TLS from a keytool-made certificate.

**FTPS and FTP, M6.** Use binary transfers, bounded timeouts and passive/EPSV operation. Complete streamed commands and restore connection settings after reconnect. Test different listing implementations and interrupted uploads. [Apache FTPClient](https://commons.apache.org/proper/commons-net/apidocs/org/apache/commons/net/ftp/FTPClient.html)

FTPS requires certificate trust checks, explicit hostname verification and protected data connections. Commons Net documents that hostname verification is disabled by default, so enable endpoint checking. Plain FTP is an explicit legacy configuration because encrypted payloads do not protect transport credentials. [Apache FTPSClient](https://commons.apache.org/proper/commons-net/apidocs/org/apache/commons/net/ftp/FTPSClient.html)

**Dropbox, implemented (SYN-023).** `syncr-storage-dropbox` on the official Java SDK: objects as files under the configured folder, uploaded with write mode `add` so an existing name is never overwritten (a race compares bytes; Dropbox uploads are atomic so there are no partial objects), listed with the SDK's cursor pagination, deleted with `delete_v2`. Authorization is the OAuth code flow with PKCE, run by the web UI or `syncr dropbox login` with the app key syncr ships with, whose answer comes back to a temporary loopback listener, or with the user's own app key and a pasted code; only the refresh token is kept, as a credential, and access tokens are minted from it (a revoked token is `AUTH_REQUIRED` at open). Rate limits: the SDK retries plain calls after `Retry-After`; an upload cannot be replayed, so a 429 there is `RATE_LIMITED` and the engine retries later. It is the one backend with `longPoll`: `changeCursor` takes a recursive `list_folder/get_latest_cursor` and `awaitChange` blocks in `list_folder/longpoll`, so the daemon learns of another client's commit within seconds without probing. Tests run against an in-process fake of the Dropbox API over HTTPS; a run against the real service is still to be done with a real app key.

**Dropbox, M6.** Use OAuth code flow with PKCE, securely stored refresh credentials and the smallest workable scopes. Prefer App Folder access when suitable for the repository arrangement. [Dropbox OAuth guide](https://developers.dropbox.com/oauth-guide)

Consume `list_folder` pagination, persist cursors, use longpoll to wake discovery and rebuild enumeration on cursor reset. Longpoll is a notification, followed by cursor continuation to retrieve changes. [Dropbox change detection](https://developers.dropbox.com/detecting-changes-guide)

Respect `Retry-After`, bound parallel writes and consider batch upload sessions if namespace contention becomes material. Session transport chunks MUST NOT change the syncr repository format. [Dropbox performance guide](https://developers.dropbox.com/dbx-performance-guide)

## Detecting change cheaply

Nothing can push to a client from a dumb store, so detection is a cheaper way to ask (SYN-038). `changeToken(namespace)` returns an opaque token that moves whenever a direct entry of the namespace is added, removed or replaced: the directory's modification time on the filesystem, SFTP and FTP (`MLST`) backends, the collection's ETag or last-modified date over WebDAV, a change counter in the test store. The remote loop probes the commit namespace, every known actor's directory and each actor's latest bucket every 5 seconds and enumerates only when a token moved, or every 60 seconds regardless as a safety net; a backend that returns no token is simply enumerated at the long interval. Providers with `longPoll` (Dropbox) hand out a recursive cursor from `changeCursor` and block in `awaitChange` until something beneath it changes, so the loop waits instead of probing.

## WebDAV compatibility (SYN-021)

The second live server is Apache httpd `mod_dav`, not another PHP stack: Nextcloud is SabreDAV, so a C implementation is the contrast that would show a hidden dependence on Sabre-specific PROPFIND, MKCOL or `If-None-Match` behaviour. Product semantics do not use LOCK or MOVE on either server.

`docker/compose.yaml` starts both on loopback (`syncr` / `syncr-test`). Live tests stay off `./gradlew build`; they run with `SYNCR_LIVE_WEBDAV=1` once the compose file is up. Override URLs with `SYNCR_WEBDAV_NEXTCLOUD_URL` and `SYNCR_WEBDAV_APACHE_URL`.

| Scenario | In-process fixture | Nextcloud 31 | Apache httpd 2.4 `mod_dav` |
| --- | --- | --- | --- |
| Shared `ProviderConformance` (round trip, empty, 3 MiB stream, pagination, missing, identical retry, different bytes refused, namespaces, children, change token, unadvertised long-poll) | pass | pass | pass |
| Two-client `init` / `sync` / `connect` / `verify` | pass | pass | pass |
| Reconnect (close, open, read, identical retry) | pass | pass | pass |
| Unicode and spaces in names | pass | pass | pass |
| Wrong password is `AUTH_REQUIRED`, secret not echoed | pass | pass | pass |
| 207 per-resource 403 hides only that entry | pass | not injected | not injected |
| 423 locked → `RETRYABLE_TRANSPORT` | pass | not injected | not injected |
| 507 → `QUOTA_EXCEEDED` | pass | not injected | not injected |
| Interrupted PUT completed on retry; different bytes refused | pass | not injected | not injected |
| Redirect reported, not followed | pass | not injected | not injected |
| Untrusted TLS refused; private CA accepted | pass | HTTP loopback | HTTP loopback |
| LOCK / MOVE required | no | no | no |

Faults a real server cannot be asked to inject stay on `WebDavTestServer`. A server that needs LOCK or MOVE to store an object is unsupported: the plugin never sends those methods.

## Provider acceptance

[PROVIDER-RELEASE.md](PROVIDER-RELEASE.md) records the SYN-024 shared engine matrix, the local protocol/live-service evidence boundary and the credential-gated release runner. [PROVIDER-QUICKSTART.md](PROVIDER-QUICKSTART.md) gives account setup, commands and error recovery for every provider.

Every implementation runs one reusable conformance suite, `io.fginc.syncr.testkit.ProviderConformance`, by extending it and returning a fresh session from `open()` and a second session on the same repository from `openPeer()` (SYN-011). It covers exact byte round trips; empty and multi-page object/child-namespace listings; identical retries; incompatible existing bytes; writers that meet on one name, in a fixed interleaving and at the same moment; missing objects; declared lengths; oversized reads; namespace isolation; close; and advertised/unsupported optional operations. The SYN-024 engine matrix supplies the common corruption, delayed-listing, partition, throttle, quota, authentication, permission and ambiguous-write scenarios. The simulator adds duplicate/reordered entries, partial visibility and lost-write/crash cases. Protocol-specific integration suites exercise status mapping, credentials, TLS, interrupted transfers and reconnect where their fixtures support those failures. These distinct evidence types MUST NOT be presented as live hosted-service results.

Run fake-provider failures in CI, containerized WebDAV (Nextcloud and Apache `mod_dav`) and FTP integration tests and credential-gated Dropbox smoke tests against a disposable repository. Release requires two clients converging after an outage with byte-exact retrieved versions.

## Interactive setup

The CLI derives the accepted values, help and completion for `--backend` from the generated registry. Backend names are case-insensitive. The CLI adds the `ftps` alias when the FTP provider is present. The existing `--location` shortcuts retain their protocol-specific parsers.

Each installed factory can override `StorageProviderFactory.form()` to describe its public setup interface. The dashboard reads this metadata through `/api/backends`. The CLI uses it when an operator selects `--prompt` on a terminal. The prompt requires an explicit backend. An invite already supplies the location and uses the existing credentials-file workflow.

```sh
syncr init ~/notes --backend s3 --prompt
syncr connect ~/notes --backend webdav --repository <id> --prompt
syncr peer backend --folder ~/notes --backend gdrive --prompt
```

Fields appear in declaration order. Use the same keys that the factory reads when opening a session. Each field supplies a label, a control, a required flag and a hint. Supported controls include text, masked password, daemon-local file path, directory picker, HTTPS URL, positive integer, checkbox and fixed choice. An optional pattern MUST work both as a Java regex and as an HTML input pattern. Numeric hints describe the provider default. Empty optional values defer to the factory. The factory still validates the complete session configuration, including combinations of settings and file existence.

```java
@Override
public ProviderForm form() {
    return new ProviderForm("Example", "Connect to an existing account.", List.of(
            new Field("url", "Server", Control.HTTPS_URL, true, "https://example.org/store"),
            Field.number("timeoutSeconds", "Timeout in seconds", 3600, 60),
            new Field("password", "Password", Control.PASSWORD, true, "")));
}
```

The example imports `ProviderForm.Field` and `ProviderForm.Control` from the storage SPI. Keep credentials out of hints, choices and defaults. The `secret` flag determines storage in the credentials file. The control determines masking. For example, the S3 region is visible but travels with the credentials. The web server and CLI both use `Field.parse` to validate submitted values without echoing them.

With `--credentials-file`, the prompt reads credential fields from that file and leaves it untouched. Otherwise Syncr writes entered credentials to an owner-only file in its configuration directory for the daemon. The hybrid web dialog takes a path to an existing credentials file. In the CLI, `--backend ftp` and `--backend ftps` select the protocol and plain FTP still requires `--allow-insecure-ftp`. Older plugins without a form can continue to open configured sessions.

## Amazon S3 and Google Drive

Both providers are experimental. Local HTTP fixtures exercise the SPI conformance suite. Live account qualification is pending. Use an existing bucket or a dedicated folder in My Drive. Each device needs access to the same location and its own credentials file outside synchronized folders. Restrict that file to the current user. Invites contain the location only. The same backend options work with `init`, `connect` and `peer backend`.

### Amazon S3

```sh
syncr init ~/notes --backend s3 --location s3://my-bucket/syncr --credentials-file ~/.config/syncr/aws.properties
```

Set `accessKeyId`, `secretAccessKey` and `region` as separate key=value lines. Region defaults to `us-east-1`. Include `sessionToken` for temporary credentials and renew them before expiration. Grant ListBucket on the bucket and GetObject and PutObject on the repository prefix. In the UI enter `my-bucket/syncr` without the scheme.

The adapter uses the regional AWS S3 HTTPS endpoint, Signature V4 and path-style addressing for general purpose buckets. It sends If-None-Match on creation and compares bytes on HTTP 412. A competing write that returns 409 leaves the outcome unknown. Custom endpoints are unsupported.

### Google Drive

```sh
syncr init ~/notes --backend gdrive --location FOLDER_ID --credentials-file ~/.config/syncr/drive.properties
```

Copy the ID after `/folders/` in the Drive URL. Enable Drive API v3 for your OAuth project and use a desktop OAuth client. Obtain offline consent for access to the target folder and its files. Set `clientId`, `clientSecret` and `refreshToken` as separate key=value lines. Syncr refreshes access tokens automatically. Initial OAuth consent happens outside Syncr. A token restricted to files created by the app might lack access to an existing folder or objects uploaded by another client.

Drive stores encrypted objects in one folder with literal slashes in their names. Name queries discover child namespaces. Drive permits duplicate names. A visible object is compared before retrying, but simultaneous uploads can both succeed. Readers select the lexicographically smallest matching file ID. Objects over 5 MB use a resumable session with a single data request. A failed transfer retries the complete object.

### Shared behavior

`OnlineFileStore` implements bounded HTTP transfers, length checks and retry comparison. It buffers one object at a time (up to 64 MiB per object) and limits metadata responses to 4 MiB. Both adapters rely on periodic listings. Neither advertises deletion, long polling or incremental cursors.
