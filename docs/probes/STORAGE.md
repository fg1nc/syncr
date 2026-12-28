# SYN-004: storage guarantees and executable evidence

This record answers the storage-assumption part of SYN-004. The provider implementations and their existing conformance/integration suites are the probes; a separate implementation of each protocol would duplicate them. Request and byte estimates are in [COST-MODEL.md](../COST-MODEL.md). The authoritative engine boundary is [STORAGE-PLUGINS.md](../STORAGE-PLUGINS.md) and the [SPI](../../syncr-storage-spi/src/main/java/io/fginc/syncr/storage/spi/StorageProvider.java).

## Minimum guarantees

The following requirements apply to **filesystem, SFTP, WebDAV, FTP/FTPS and Dropbox alike**. They describe the substrate needed for eventual convergence after faults stop, not a promise that every server is immediately consistent or durably flushes data before answering.

| Requirement | Minimum accepted guarantee | What the engine must do |
|---|---|---|
| Stable identity | A unique object name can address opaque bytes within an isolated namespace. No silent autorename. | Allocate collision-resistant names and never reuse a committed name for different bytes. |
| Eventual discovery | Repeated, completed enumerations eventually reveal retained objects and child namespaces. Pages may be stale, duplicate, reordered or incomplete observations. | Follow every continuation token; accumulate and deduplicate **both** names and child namespaces; repeat enumeration. A missing entry is never a deletion instruction. |
| Eventual retrieval | A successfully retained complete object eventually becomes retrievable by name, even if a listing or related commit appeared first. | Keep unavailable dependencies pending. Accept an object only after the fixed-size and cryptographic checks pass. |
| Upload outcome | Success can be confirmed; rejection can be definite; connection loss can leave the result unknown. Partial objects can be visible. | Persist frozen bytes and the job before transmission. Treat uncertain completion as pending; retry the same key and bytes, or read back and verify. |
| Retry identity | Identical bytes under an existing name are an idempotent retry. Sequential attempts to replace complete, different bytes are refused. | A preliminary existence check is not a lock. Unique names and exact retry bytes must prevent ordinary writers from racing with different content. |
| Bounded reads and classification | The SPI accepts an explicit maximum length and classifies absent, authentication, permission, quota, throttle and transport failures where the protocol distinguishes them. | Enforce the protocol size bound; pause unrecoverable jobs and back off transient failures. See implementation limits below. |
| Availability after interruption | Recovery can resume through another session once connectivity, credentials or capacity are restored. | Keep work durable across reconnect/restart. Do not infer permanent absence from a failed request. |
| Optional primitives | **No CAS, atomic rename, lock, transaction, ordered listing, ETag, longpoll or delete is required by the SPI.** | Use capabilities only as optimizations. Correctness must survive their absence. |

There is no finite visibility deadline in this contract. A permanently unavailable or dishonest backend can prevent progress; authentication detects invalid content but does not make such a backend available.

## Representative list/get/put evidence by provider

Each conformance class inherits the same [ProviderConformance](../../syncr-testkit/src/main/java/io/fginc/syncr/testkit/ProviderConformance.java) tests, with a fresh repository and `pageSize=4`. The table records asserted outcomes and identifies the environment that can reproduce them. It does **not** claim an interoperability or durability test against a hosted service.

| Provider / evidence environment | `list` outcome | `get` outcome | `put` and retry outcome |
|---|---|---|---|
| Filesystem: [LocalConformanceTest](../../syncr-storage-local/src/test/java/io/fginc/syncr/storage/local/LocalConformanceTest.java), temporary local directory | Empty namespace; all 25 names across pages; 25 actor namespaces plus mixed direct objects; staging names excluded. | Byte-exact small and 3 MiB + 17 B payloads; absent object is `NOT_FOUND`; an already oversized object is `INTEGRITY_FAILURE`. | `CONFIRMED`; identical retry accepted; complete different bytes refused; wrong declared length rejected. A source failure cleans up its temporary object. |
| SFTP: [SftpConformanceTest](../../syncr-storage-sftp/src/test/java/io/fginc/syncr/storage/sftp/SftpConformanceTest.java), embedded Apache MINA SSHD with known host key | Same namespace/name coverage, over SSH/SFTP directory reads; staging names excluded. | Same round-trip, absent and existing-size-bound outcomes over SFTP. | Same successful/idempotent/refused outcomes; adapter stages beside target and renames. Unknown host key and wrong password rejected by additional tests. |
| WebDAV: [WebDavConformanceTest](../../syncr-storage-webdav/src/test/java/io/fginc/syncr/storage/webdav/WebDavConformanceTest.java), in-process JDK HTTP server; separate TLS test | `PROPFIND Depth: 1`; same name/namespace coverage; a resource denied inside a `207` response is omitted while allowed siblings remain. | Same round-trip/absence/bound outcomes; explicit 403 denial remains `FORBIDDEN`. | Conditional PUT gives `CONFIRMED`; existing different bytes refused. Fault fixture retains a shorter prefix; an identical retry completes it. |
| FTP and FTPS: [FtpConformanceTest](../../syncr-storage-ftp/src/test/java/io/fginc/syncr/storage/ftp/FtpConformanceTest.java) and [FtpsConformanceTest](../../syncr-storage-ftp/src/test/java/io/fginc/syncr/storage/ftp/FtpsConformanceTest.java), embedded Apache FtpServer, explicit TLS with test CA | Directory listing supplies the same name/namespace coverage in both suites. | Same round-trip/absence/bound outcomes, with binary transfers and the FTPS data channel protected. | Same successful/idempotent/refused outcomes. Source interruption leaves no final object; retry completes; dropped control connection is reopened. |
| Dropbox: [DropboxConformanceTest](../../syncr-storage-dropbox/src/test/java/io/fginc/syncr/storage/dropbox/DropboxConformanceTest.java), official SDK talking to an in-process HTTPS **fake API** | Cursor continuation covers files and folders, including actor folders beyond the first page. | Same round-trip/absence/bound outcomes against the fake download endpoint. | Upload with `add` and autorename disabled; identical existing bytes accepted; different existing bytes refused. Fake rate limits and OAuth refresh exercised. |

The common suite also checks namespace isolation, empty objects, exact declared lengths, idempotent close and advertised delete/change-token behavior. Empty and arbitrary-size objects are SPI test payloads; persisted syncr protocol objects still must all have size `B`.

### Faults and their evidence boundaries

| Case | Executable evidence | Interpretation |
|---|---|---|
| Delayed listing and `NOT_FOUND` followed by visibility | [FaultyProviderTest](../../syncr-testkit/src/test/java/io/fginc/syncr/testkit/FaultyProviderTest.java): `visibilityDelayHidesThenReveals` | Deterministic virtual-clock simulation. Healthy protocol fixtures do not measure real server consistency lag. |
| Lost response after storage, lost upload before storage, stale/duplicate/reordered listing, partitions and client crashes | [SimulationTest](../../syncr-testkit/src/test/java/io/fginc/syncr/testkit/SimulationTest.java): `hostileProviderStillConverges`, `everyFaultKindIsExercisedAcrossTheSuite` | 300 convergence seeds; an additional 100-seed coverage assertion requires every injected fault counter to be nonzero. These are simulations, not network fault injection against each provider. |
| Partial object visible, same-byte repair | `FaultyProviderTest.truncatedUploadCompletesWithAnIdenticalRetry`; [WebDavStorageProviderTest](../../syncr-storage-webdav/src/test/java/io/fginc/syncr/storage/webdav/WebDavStorageProviderTest.java): `anInterruptedUploadIsCompletedByTheRetryAndDifferentBytesAreStillRefused` | Synthetic weak-store behavior is intentional. A short object is not an accepted commit. The WebDAV fixture can acknowledge a truncated resource, so a success reply alone cannot replace object verification. |
| Upload source interrupted | [LocalStorageProviderTest](../../syncr-storage-local/src/test/java/io/fginc/syncr/storage/local/LocalStorageProviderTest.java): `aFailedUploadLeavesNoObjectAndNoTempFile`; [FtpStorageProviderTest](../../syncr-storage-ftp/src/test/java/io/fginc/syncr/storage/ftp/FtpStorageProviderTest.java): `aPartialUploadLeavesNoObjectAndTheRetryCompletesIt` | Covers adapter cleanup and exact retry; does not simulate remote disk power loss. |
| Authentication, quota and retryable statuses | WebDAV `httpStatusesMapToFailureKinds`; FTP `replyCodesMapToFailureKinds`; [DropboxStorageProviderTest](../../syncr-storage-dropbox/src/test/java/io/fginc/syncr/storage/dropbox/DropboxStorageProviderTest.java): token-refresh and rate-limit tests; [SftpStorageProviderTest](../../syncr-storage-sftp/src/test/java/io/fginc/syncr/storage/sftp/SftpStorageProviderTest.java): host-key/authentication tests | Protocol-specific evidence. Not every failure kind is injectable on every fixture. Testkit fault configuration does not inject authentication/quota/rate-limit faults. |

Network adapters can raise `StorageException(RETRYABLE_TRANSPORT)` after a write has reached the server; they do not consistently encode all such cases as `PutOutcome.UNKNOWN`. Neither signal is evidence that nothing was stored. The persisted job must retain the same bytes for both. `PutOutcome.FAILED` exists in the SPI, but the adapters generally report definite rejection through classified exceptions.

## Adapter assumptions and limits

| Family | Assumption or optimization used by the current adapter | What this probe does not establish |
|---|---|---|
| Filesystem | Temporary sibling file, `FileChannel.force(true)`, then a hard link to the final name; an exclusively created claim file and `Files.move(..., ATOMIC_MOVE)` on volumes without hard links ([details](../STORAGE-PLUGINS.md#delivery-sequence)). | This adapter needs hard links, or exclusive creation and an atomic move, even though the SPI does not. It does not force the parent directory, so these tests do not prove name durability after power loss or behavior on disconnected network mounts. Atomic move alone does not imply create-if-absent: Java documents replacement of an existing target as implementation-specific. [JDK Files.move](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/nio/file/Files.html#move(java.nio.file.Path,java.nio.file.Path,java.nio.file.CopyOption...)) |
| SFTP | Strict known-hosts verification; temporary-name upload and ordinary SFTP rename supported by the embedded server. | One server implementation and local backing filesystem do not establish all server rename/fsync behaviors. Remote durable flush and dropped-connection recovery during each transfer boundary are not measured. |
| WebDAV | HTTPS in production; per-resource `207` handling, conditional creation, no LOCK or MOVE. | Server products/proxies can differ. The fixture validates the adapter, not Nextcloud or a second independent WebDAV server; those remain SYN-021 work. Multi-Status requires inspecting individual response status, not treating 207 as blanket success. [RFC 4918, sections 9.1 and 13](https://www.rfc-editor.org/rfc/rfc4918) |
| FTP/FTPS | Binary transfers, passive data connections, `MLSD` where available, temporary upload plus rename. FTPS explicitly enables endpoint checking and protected data transfers; plain FTP needs `allowInsecure=true`. | A preflight size check plus rename is not portable CAS. Server-dependent `550` can mean absent **or denied**; the adapter maps it to `NOT_FOUND`, so absence must remain non-destructive. Tests do not prove production firewall/NAT compatibility or every listing dialect. Commons Net requires explicit hostname verification configuration. [FTPSClient](https://commons.apache.org/proper/commons-net/apidocs/org/apache/commons/net/ftp/FTPSClient.html) |
| Dropbox | Native cursor continuation, SDK upload conflict handling, refresh credentials, optional longpoll. | The fake is not evidence of live service permissions, quotas, namespace contention, upload atomicity or latency. A real app-key smoke run remains release/integration work. Cursor resets require fresh enumeration; longpoll signals a change and is not the changed content. [Dropbox change detection](https://developers.dropbox.com/detecting-changes-guide) |

All providers currently sort their emitted names, but callers must not rely on ordering. Filesystem, SFTP, FTP and WebDAV re-enumerate a directory/collection before slicing each SPI page; Dropbox uses genuine server continuation. That distinction is included in the [request cost model](../COST-MODEL.md).

The bounded-read conformance test covers an object already too large when the read starts. Local and SFTP implementations currently inspect size before `transferTo` and check the transferred count afterward; an object that grows during the read can exceed the destination bound before rejection. Concurrent/adversarial growth needs separate streaming-bound hardening. Sequential different-byte refusal is not proof of exclusion for simultaneous colliding writers, so the suite also races independent sessions on one name; [Two writers, one name](../STORAGE-PLUGINS.md#two-writers-one-name) lists what each provider guarantees. These limits do not add CAS or atomic rename to the minimum substrate contract.

## Discovery regression found by this probe

The previous Dropbox adapter kept folder entries only on the first API page. With more actors than the configured page size, later actor namespaces never reached the engine even when it consumed every cursor. This could make an actor permanently undiscoverable.

`paginationCoversEveryChildNamespaceAfterDeduplication` now puts 25 actor namespaces and two direct objects through each provider. Dropbox returns folder entries on every page, and [ListPage](../../syncr-storage-spi/src/main/java/io/fginc/syncr/storage/spi/ListPage.java) states that both collections may span pages. The engine's existing traversal helpers already accumulate both collections before proceeding; no hidden full-folder fetch or extra request was introduced.

## Reproduction

Run with the repository's Java 25 toolchain and locked dependencies. Loopback sockets, JDK `keytool`, and temporary directories must be available; no external provider credentials are needed.

```sh
./gradlew \
  :syncr-storage-local:test \
  :syncr-storage-sftp:test \
  :syncr-storage-webdav:test \
  :syncr-storage-ftp:test \
  :syncr-storage-dropbox:test \
  :syncr-testkit:test
```

For just the pagination regression:

```sh
./gradlew :syncr-storage-dropbox:test \
  --tests '*DropboxConformanceTest.paginationCoversEveryChildNamespaceAfterDeduplication'
```

Gradle writes JUnit XML to each module's `build/test-results/test/` and HTML to `build/reports/tests/test/index.html`. These generated reports, the named test assertions and the checked-in fixtures are the reproducible evidence. Fixture success must not be relabeled as a live-provider or server-power-loss result.
