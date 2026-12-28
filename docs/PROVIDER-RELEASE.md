# SYN-024 provider release matrix

The strict hosted run
at 33670df3 passed all 48 shared cases and the real two-client Dropbox
smoke on the JVM. Five other families used local storage and embedded servers.

Amazon S3 and Google Drive are experimental and outside this matrix. Only local HTTP
fixtures exercise them. To qualify one, record a live run with the generic smoke below, add
it to the matrix and the [pilot](BETA.md), then remove the label from its setup form, the
README and the release notes.

## Native Dropbox check

After a native change, run `gh workflow run native-dropbox.yml --ref main`.
This separate macOS job builds the Homebrew archive without a build cache
and checks its native version marker. It uses the owner-only disposable
Dropbox configuration below with the exact root `/syncr-disposable-smoke`.
Two independent profiles exchange random bytes, a Unicode filename and an
empty file. Fresh CLI processes verify both working copies. The stored
refresh token exercises real OAuth refresh, without interactive consent.
The job prints the random repository ID for cleanup and keeps no artifact.
Remove only that repository after inspecting the results.

## Recorded run: 2026-09-15

[Machine-readable evidence](evidence/provider-release-2026-09-15.json) records the final SYN-024 validation at source `7b1990d`, based on merged SYN-004 commit `5d058a2`, tested on Darwin arm64 with Eclipse Adoptium Java 25.0.4+7-LTS and Gradle 9.7.1. `./gradlew build` passed **524 tests**, zero failures/errors/skips, including all **48** shared matrix cases, **85** engine tests and the concurrent memory-provider regression. All **15 Python tests** passed, including nine release-gate regressions; the cost-model and backlog checks also passed. The recorded source revision precedes the final documentation-only evidence update.

Earlier in this task, on the working tree based on `5d9cb0c`, the generic smoke passed against the local filesystem, Apache httpd 2.4 `mod_dav`, and Nextcloud 31 containers (one two-client smoke each). The additional WebDAV command passed 74 tests: 46 against the independent containers and 28 in-process adapter/conformance tests; none failed or skipped. Those independent service runs preceded the extreme Retry-After/release-gate fixes and the rebase. They are retained under `prior_independent_service_run` as historical evidence and were **not rerun against the final implementation**.

The corrected release runner exited **1 as designed** under `--require-live`: its fixture exit code was zero, all 48 required matrix cases passed, and the sole missing live family was **Dropbox**. No independent service configurations were supplied to this final runner invocation; the actual local filesystem/protocol matrix sessions supply the other five families. No real Dropbox credentials were available for this run. This evidence therefore supports the implementation and local provider alpha checks, while the live Dropbox acceptance item remains open.

## Reproducible gates

Run the fixture/provider suites and create a dated machine-readable report:

```sh
python3 tools/provider_release.py
```

Run the strict gate, adding a real Dropbox configuration and any desired independent hosted services:

```sh
python3 tools/provider_release.py --require-live --live-config /secure/dropbox-smoke.properties
```

`build/provider-release/<UTC>/summary.json` records the exit status, missing families, missing matrix cases and evidence type. The runner copies JUnit reports. Every family must have exactly one successful result for each of the eight fault cases; live smoke results cannot substitute for any matrix case. Missing, skipped, failed or duplicated matrix cases fail the command even without `--require-live`. Once the shared matrix passes, local development can pass while the summary still says `blocked`; with `--require-live`, missing live evidence also fails the command. The default build runs the shared matrix on every supported CI OS. CI retains its XML/HTML reports even when a test fails and runs the Python gate regressions:

```sh
python3 -m unittest discover -s tools -p test_provider_release.py
```

## Coverage and evidence type

| Family | Baseline byte-exact smoke and restart | Shared engine faults | Independent service evidence |
|---|---|---|---|
| Filesystem | Actual temporary filesystem repositories | All eight scenarios below | Local filesystem is the substrate; power-loss durability is a separate gate. |
| SFTP | Apache MINA SSHD over loopback SSH/SFTP sockets, strict test host key | All eight scenarios | OpenSSH can additionally be exercised with the generic smoke configuration. |
| WebDAV | JDK HTTP WebDAV fixture over loopback sockets | All eight scenarios | Existing Nextcloud 31 and Apache httpd 2.4 suites use `docker/compose.yaml`. |
| FTP | Apache FtpServer over loopback control/data sockets | All eight scenarios | Additional production-server configuration is optional. |
| FTPS | Apache FtpServer with explicit TLS, certificate verification and protected data socket | All eight scenarios | Additional production-server configuration is optional. |
| Dropbox | Official Java SDK over HTTPS to `FakeDropbox` | All eight scenarios | **Required:** generic smoke using the real API and a disposable authorized account. Fake endpoints are rejected by the live smoke. |

These are local live protocol sessions for the filesystem/SFTP/WebDAV/FTP/FTPS smoke, not claims about every server product, public network or hosting service. The shared faults are deliberately injected at the **SPI boundary** around each real adapter, so identical engine behavior is tested without claiming that every fixture reproduces real transport-level quota or account failures.

`ProviderReleaseMatrixTest` supplies six families × eight scenarios, with real `Workspace`, H2 state, encryption, publisher, indexer and applier:

| Scenario | Injection and required outcome |
|---|---|
| Corruption | Flip returned data-object bytes after metadata was indexed. Authentication rejects them; existing local content remains; repair and restart restore the correct version. |
| Delayed listing | Hide commit listings. No unseen version or logical deletion is invented; repeat enumeration after healing discovers the publication. |
| Partition | Fail upload with `RETRYABLE_TRANSPORT`. Publish does not succeed, the old version remains on the peer, the outbox survives restart. |
| Throttle | Fail upload with `RATE_LIMITED` and a seven-second retry hint. The classified failure and hint reach the caller; frozen work survives. |
| Quota | Fail upload with `QUOTA_EXCEEDED`. An actionable quota error reaches the caller; no partial publication is applied. |
| Authentication | Fail an already-open session's upload with `AUTH_REQUIRED`. Refresh guidance reaches the caller; reauthentication/reopen can continue the job. |
| Permission | Fail upload with `FORBIDDEN`. The caller receives permission guidance, not a misleading successful sync. |
| Ambiguous write | Actually store the bytes, then return `UNKNOWN`. Publisher reads back identical content before declaring success. |

Every case proves the selected fault was hit, preserves an unchanged survivor file, reopens both workspaces, compares byte content and logical heads, and runs verification on both clients. Failed upload retries are hashed to require the same bytes under the same key. Shared `ProviderConformance` also covers child namespaces beyond page one, preventing a Dropbox actor-discovery regression.

Protocol-specific suites separately check HTTP/FTP status mapping, dropped FTP connections, partial WebDAV/FTP uploads, rejected SSH host keys, TLS trust and OAuth refresh/rate-limit behavior. `FaultyProvider` simulation retains stale/duplicate/reordered page and lost-write coverage. This matrix adds shared product semantics; it does not replace those tests.

## Live smoke configuration

The generic test reads an **owner-only** Java properties file through `SYNCR_LIVE_PROVIDER_CONFIG`. It writes only a newly generated repository namespace beneath the configured disposable location, leaves that namespace for inspection, and prints its random repository id for cleanup. It does not print credentials or the endpoint. It checks empty/unicode/multi-object data, an empty directory, publication from both clients, verification and reopening a fresh provider session.

Dropbox example (place real values only in your private local file):

```properties
disposable=true
backend=dropbox
provider.root=/syncr-disposable-smoke
provider.appKey=YOUR_APP_KEY
credential.refreshToken=YOUR_REFRESH_TOKEN
```

The app key/token come from the [Dropbox quick-start](PROVIDER-QUICKSTART.md#dropbox). Live Dropbox configs must not set `provider.endpoint`; that setting redirects the SDK to a test double.

For a manual GitHub check, use a dedicated App Folder grant. Set the repository
Actions secret from the private file above, then dispatch from reviewed main.

```sh
gh secret set SYNCR_DROPBOX_SMOKE_PROPERTIES --repo fg1nc/syncr < /secure/dropbox-smoke.properties
gh workflow run provider-evidence.yml --ref main --repo fg1nc/syncr
```

The hosted Linux job has read-only repository access. It retains only the JSON
summary for seven days. Find the disposable repository ID there and remove only
that test namespace after inspection. Remove the secret and revoke the test
grant when finished. A missing secret or failed smoke leaves the check red.
On failure, check the fixed category and smoke test source line in the JSON.
For missing fields regenerate the properties file. For a refused refresh or
invalid grant, authorize Syncr again. For a missing scope enable metadata read
and file content read/write in the Dropbox app, then authorize again and
replace the Actions secret. For detailed diagnostics reproduce locally and
keep the raw output private.

Other families use the same file shape:

| Backend | Required `provider.*` settings | `credential.*` settings |
|---|---|---|
| filesystem | `root=/absolute/disposable/repository-parent` | none |
| sftp | `host`, `port`, `user`, `root`, `knownHosts`; optional `identity` | `password` or `keyPassphrase` |
| webdav | `url`, `user`; optional `trustStore`; `allowHttp=true` only for loopback tests | `password`, optional `trustStorePassword` |
| ftp | `protocol=ftp`, `host`, `port`, `user`, `root`, `allowInsecure=true` | `password` |
| ftp (FTPS) | `protocol=ftps`, `host`, `port`, `user`, `root`; optional `trustStore` | `password`, optional `trustStorePassword` |

To run only that service:

```sh
SYNCR_LIVE_PROVIDER_CONFIG=/secure/provider-smoke.properties ./gradlew :syncr-cli:providerLiveSmoke
```

No configuration is a failure for this explicit task, not a silently skipped test. The default build excludes its `provider-live` tag. Existing independent WebDAV suites remain opt-in:

```sh
docker compose -f docker/compose.yaml up -d nextcloud apache-dav
SYNCR_LIVE_WEBDAV=1 ./gradlew :syncr-storage-webdav:test :syncr-cli:test --tests '*WebDavLive*' --tests '*NextcloudConformanceTest' --tests '*ApacheDavConformanceTest'
```

The test environment uses public disposable passwords and binds only to loopback. Stop those services when finished; keep unrelated containers untouched.

## Compatibility and limits

The SPI explicitly allows child namespaces on any continuation page. Existing engine enumeration already accumulated them. The Dropbox pagination fix and 25-actor regression come from SYN-004.

The shared in-memory fixture now synchronizes object and cursor state across background sessions while retaining deterministic insertion order for simulations. Cursor waits release the store between samples, and caller I/O runs outside its monitor. A bounded concurrency regression covers cursor/list/read sampling during competing writes, exactly one accepted immutable value per key, long-poll wakeup, and exact final object contents/counts. The remote-loop tests also wait for coherent startup state before measuring publication-triggered pulls, avoiding timing assumptions exposed by slower CI hosts.

Publisher now surfaces credential, permission, quota and throttle errors instead of flattening them into `UPLOADING`; transport/visibility failures retain the existing pending outcome and add a recovery note. The outbox remains pending. Applications that invoke `Publisher` directly should already handle `StorageException`, as other provider operations can throw it. All normalized errors carry a safe recovery step. Dropbox and WebDAV expose retry hints as structured `StorageException.retryAfter`; WebDAV accepts delay seconds and HTTP dates. Extreme hints retain their full duration and use ISO 8601 duration text when milliseconds would overflow, preserving the classified provider failure. [HTTP Retry-After](https://www.rfc-editor.org/rfc/rfc9110.html#name-retry-after)

**Scheduling limit:** the daemon waits for `retryAfter`, up to one day, before it uploads a refused publication again (see [watching and reconciliation](LOCAL-STATE.md#watching-and-reconciliation)). A new local edit, a remote poll that succeeds again after failing, or a manual sync tries earlier. The remote poll keeps its own backoff and does not read the hint. When a provider throttles repeatedly, pause automatic syncing and wait for the reported delay before a manual retry; the pending job and its original bytes remain recoverable.

The matrix does not claim server power-loss durability, exhaustive server interoperability, true remote quota exhaustion, malicious-provider availability, or a live Dropbox run that has not occurred. Metadata corruption that is classified permanently invalid requires explicit inspection/recovery; the corruption scenario here targets content during application so failed data is never installed. Provider/transport credentials and private test config files must not be attached to release reports.

## Release workflow

A version tag runs the provider matrix alongside packaging, on a GitHub-hosted machine. Both jobs must pass before publication. The release needs no Dropbox account: Dropbox is covered by a fake of its API, so the summary says `blocked` with Dropbox as the missing live family, and this does not stop the publication. To test the real service, run the `--require-live` command above by hand with a dedicated test app and account, restricted to an app folder. Never use a user's sync folder.

The workflow retains only the JSON summary as `provider-evidence-<commit>` for 30 days. Save the summary with release records.
