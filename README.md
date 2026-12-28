# syncr

Syncr synchronizes folders between trusted devices through encrypted storage, direct peer sessions or both. A Java 25 client watches local files, records history in H2 and preserves concurrent edits using vector clocks. Storage options include filesystem, SFTP, WebDAV, FTP/FTPS and Dropbox. [Amazon S3 and Google Drive](docs/STORAGE-PLUGINS.md#amazon-s3-and-google-drive) are experimental: neither has been tested on a live account.

**Before installing** read the [desktop checks and known limits](docs/DESKTOP-READINESS.md).
Windows supports storage-backed folders. Peer and hybrid setups require macOS or Linux.

**Pre-release.** Build from source for testing. Keep an independent backup and test recovery before relying on a repository. [Provider qualification](docs/PROVIDER-RELEASE.md) and the [four-week pilot](docs/BETA.md) track release readiness.

## Start here

- [CLI and desktop roadmap](docs/CLI-DESKTOP.md) covers folder commands, the daemon, desktop controls and platform verification.
- [Getting started](docs/GETTING-STARTED.md): sync a folder to a storage location from the terminal or the web interface, pair two devices directly, and add a relay when they cannot reach each other.
- [Conflicts](docs/CONFLICTS.md): what two devices editing one file leaves in the folder, and how to settle it.
- [Recovery](docs/RECOVERY.md): the three things to keep, rebuilding a folder on a new machine, bringing back one version, and retiring a lost device.
- [Running it, and what it carries](docs/MAINTENANCE.md): what the daemon does by itself, checking the store, which parts of a file survive the trip to another device, the names a repository refuses, and what to send in a bug report.
- [Full roadmap](ROADMAP.md): scope, milestones, dependencies, effort, release gates, and risks.
- [Synchronization protocol](docs/PROTOCOL.md): vector clocks, conflicts, immutable publication, and fixed-size objects.
- [Self-hosted relay contract](docs/RELAY.md): admission, exact two-party rendezvous, opaque tunneling, limits, and metadata boundaries.
- [Running a relay](docs/RELAY-OPERATOR.md): packaging and installing one, ports, TLS and the firewall, the operator key, issuing and revoking credentials, limits and bandwidth, upgrades, and what an operator can and cannot see.
- [Two-computer hybrid smoke procedure](docs/HYBRID-SMOKE.md): the manual run for a folder that syncs peer to peer and publishes to a server.
- [Repository format](docs/FORMAT.md): the normative byte layout of every object, keys, bootstrap, limits and fixtures (SYN-003).
- [State machines and namespace rules](docs/STATE-MACHINES.md): publication, local application, device restoration, deletion, and the testable path rules (SYN-002).
- [Security and trust model](docs/SECURITY.md): encryption, key recovery, leakage, and rollback limits.
- [Local state and Java architecture](docs/LOCAL-STATE.md): database, filesystem watcher, and recovery.
- [Sync direction and hours](docs/SYNC-POLICY.md) covers one-way folders, daily windows and changes waiting after a pause.
- [Reviewing a burst of changes](docs/BULK-REVIEW.md) explains deletion holds, rapid rewrites, approval and false positives.
- [Sharing a repository](docs/SHARING.md): one invite string for a second device on the same backend, and what it deliberately leaves out.
- [Storage plugin contract](docs/STORAGE-PLUGINS.md): SPI lifecycle, capabilities, errors, configuration and the WebDAV compatibility matrix.
- [Database and storage evidence](docs/probes/SYN-004.md): Java 25 probes, durable-flush decisions, provider guarantees and reproducible discovery costs (SYN-004).
- [Provider quick-start](docs/PROVIDER-QUICKSTART.md) and [release matrix](docs/PROVIDER-RELEASE.md): account setup, recovery steps, shared fault tests and live-service evidence.
- [Test strategy](docs/TEST-STRATEGY.md): convergence, fault injection, cross-platform behavior, and benchmarks.
- [Direct P2P setup](docs/P2P-CLI.md): pairing, daemon lifecycle, recovery and delivery status.
- [Finding a device](docs/P2P-DISCOVERY.md): discovery of syncr devices and offered folders on a local network or a tailnet, so an invite travels by itself.
- [Decision register](docs/DECISIONS.md): design choices and trade-offs.
- [Sources and Syncany inspiration](docs/REFERENCES.md).

## Commands

From any subdirectory of a Syncr folder, use `syncr status` and `syncr sync`. A sync receives changes and publishes local edits. When the daemon hosts the folder it handles the request. Use `--folder` to select an explicit root.

For desktop setup open the Syncr launcher, then use **Add a folder** and **Settings → Start when I sign in** in the local dashboard. Quitting the icon leaves the daemon running.
See [Desktop health, transfers and alerts](docs/DESKTOP-HEALTH.md) for the dashboard and notification controls.

```text
syncr inspect <folder>
syncr init <folder> --backend filesystem --location <dir>
syncr sync --folder <folder>
syncr verify --folder <folder>
syncr history <path> --folder <folder>
syncr restore --folder <folder> --into <empty-dir>
syncr conflicts list --folder <folder>
syncr daemon start
syncr status
syncr status --all
syncr ui --open
syncr daemon login [off|background|desktop]
syncr help peer
syncr help repo
```

## Try it

Start with [the source build and a disposable folder](docs/GETTING-STARTED.md). Once a tagged release and its checksums are available, see [distributions and upgrades](docs/DISTRIBUTION.md) for portable packages and Homebrew.

For development with Java 25, use the same commands as Legio. Choose a directory on your PATH.

```sh
./gradlew devInstall                # syncr in ~/.local/bin
./gradlew devInstall -Pnative       # switch syncr to GraalVM native-image
./gradlew devUninstall              # remove the development launcher
```

Set `GRAALVM_HOME` to GraalVM 25 for the native build. Run `devInstall` again to refresh the commands or point them at another checkout. Existing package launchers are protected. To try a checkout alongside an installation, use `-PbinDir="$HOME/.local/syncr-dev/bin"` on both tasks and prepend that directory to PATH in your test shell. Stop any existing daemon before switching builds.

[Build release packages](docs/DISTRIBUTION.md#build-and-release) with `./gradlew assembleRelease` for the current host. Preview the next GitHub Release with `./release --dry-run`. From a clean, up-to-date main, [publish the binaries](docs/DISTRIBUTION.md#publishing-a-version) with `./release --wait` or choose a bump such as `./release minor`.

The persistent installs below keep working after you clean or remove the checkout. Omit the passphrase file to use the terminal prompt.

```text
./gradlew installSyncrJvm     # ~/.local/share/syncr (with its own Java runtime) and ~/.local/bin/syncr
                              # -Psyncr.bin=/usr/local/bin and -Psyncr.home=... to choose the places
                              # -Psyncr.java=/path/to/jdk to run on that JDK (25 or newer) instead
./gradlew nativeCompile       # GraalVM binary syncrn at syncr-cli/build/native/nativeCompile/syncrn
./gradlew installSyncrNative  # copies syncrn to ~/.local/bin/syncrn; syncr stays the jlink launcher
./gradlew :syncr-cli:appReleaseArchive  # the desktop app with that binary inside, no Java needed:
                              # menu bar app on an Apple Silicon Mac, notification-area app on Windows
syncr init ~/Documents/notes --backend filesystem --location /Volumes/backup/syncr
syncr sync    --folder ~/Documents/notes
syncr verify  --folder ~/Documents/notes
syncr restore --folder ~/Documents/notes --into /tmp/notes-restored
```

`./gradlew uninstallSyncrJvm` and `uninstallSyncrNative` undo those installs: the install directory and the launcher on the PATH go, and nothing else. Synchronised folders, their `.syncr` state and `~/.config/syncr` stay. An install given `-Psyncr.home` / `-Psyncr.bin` needs the same properties to be uninstalled.

`init` and `connect` write a `.syncrignore` into the folder with syncr's defaults — version-control state, editor and OS noise, and build or dependency output such as `node_modules/`, `build/` and `.venv/` — and print what the folder will sync and what those rules leave out. The file is a plain gitignore-dialect list you can edit or delete; it is never synced itself, so every device decides for its own copy. Ignoring a file that is already synced stops it on that device only: other devices keep their copy, and later changes to it wait until the rule is removed. `syncr inspect <folder>` previews the effect.

For interactive setup, run `syncr init ~/notes --backend sftp --prompt`. The terminal asks for the same provider settings as the web UI, masks passwords and retries invalid answers. Use `--prompt` in place of `--location`, `--identity` and `--known-hosts` on `init`, `connect --backend … --repository …` or `peer backend`. Scripts can keep using the existing options. See [provider setup fields](docs/STORAGE-PLUGINS.md#interactive-setup) for credential handling.

The same works on any SSH host: `--backend sftp --location sftp://user@host[:port]/absolute/path`. A server whose host key is not yet in `~/.ssh/known_hosts` (or a file given with `--known-hosts`) is refused before any password is sent: on a terminal syncr prints the key's fingerprint and asks, and `--trust-host-key` answers yes for an unattended run. A host already recorded with a *different* key is refused either way, and says so. Authentication uses the usual `~/.ssh/id_*` keys, a key given with `--identity`, or a password read from `--credentials-file` (a properties file with `password=...` and, for an encrypted key, `keyPassphrase=...`; a Windows path in such a file needs forward slashes or doubled backslashes, as in any properties file). Pass `--credentials-file` to `sync`, `verify` and `restore` too; nothing secret is written to `.syncr/config.properties`.

WebDAV works the same way: `--backend webdav --location https://user@host/remote.php/dav/files/user/syncr` with the password in `--credentials-file`. HTTPS is required; a server with a private CA is trusted through `--known-hosts <trust store .p12/.jks>` (with `trustStorePassword=` in the credentials file if the store has one); the system proxy applies. Objects are single PUTs guarded by `If-None-Match: *`, so no LOCK or MOVE support is needed from the server.

FTPS too: `--backend ftps --location ftps://user@host[:port]/absolute/path` with the password in `--credentials-file`; explicit TLS with hostname verification and a protected data channel, never downgraded to plain FTP, a private CA through `--known-hosts <trust store>`. Plain FTP sends the password in clear. New legacy setups require `--backend ftp --allow-insecure-ftp`.

Dropbox: `syncr dropbox login --credentials-file ~/.syncr-dropbox.properties` opens Dropbox in the browser, waits until you allow access and stores the sign-in in that file. `syncr init <folder> --backend dropbox --location /repositories --credentials-file ~/.syncr-dropbox.properties` then works like any other backend. syncr only sees a folder of its own, inside `Apps` in your Dropbox, and the location is a path in it. On a computer without a browser add `--paste-code`; to use a Dropbox app of your own add `--app-key <key>`. Dropbox is the one backend that tells the daemon about changes at once (long polling) instead of being probed.

Every file under the location is exactly B bytes (1 MiB by default) and unreadable without the passphrase. Run `sync` again after editing, deleting or adding files; each run publishes one commit. A second folder joins with `syncr connect <folder> --backend filesystem --location <dir> --repository <id> --passphrase-file <f>`; `sync` on either side then discovers the other's commits, applies them into the folder, and publishes local changes. Concurrent edits of one file keep both versions: one sits at the path, the other beside it as `<name>.syncr-conflict-<version-id>`, on every client. `syncr conflicts list` shows them, `syncr conflicts resolve <path> --keep <version-id>` keeps one (the copy, the file at the path, or a deletion), and `syncr conflicts discard <path>` keeps whatever is at the path; either publishes one version that supersedes all sides. Editing a copy is fine: the edit descends from the copy's version, not from the file at the path. Every version stays: `syncr history <path>` lists them oldest first with their parents, `syncr restore <path> --version <id> --into <dir>` extracts one without touching history, and `syncr restore <path> --version <id>` brings it back at the path as a new version descending from the current one (`--dry-run` shows the plan). The web UI has the same under each folder. `syncr sync --watch` keeps publishing local changes as they happen (watcher plus periodic scans).

**Continuous sync.** `init` and `connect` register the folder for the per-user daemon; `syncr daemon start` runs it in the background (`syncr daemon run` in the foreground), watching every registered folder, publishing edits as they happen and checking the repository for other clients' changes every 5 s with a cheap probe (a directory timestamp or ETag) and enumerating it fully every 60 s. `syncr status` shows what it does per folder; `syncr daemon pause|resume|sync|verify|repair [--folder <f>]`, `syncr daemon add|remove|list` and `syncr daemon stop` control it. The web UI has the same Sync, Verify and Repair actions per folder. The daemon needs each folder's passphrase: give `--passphrase-file` at init/connect/add, or let `daemon run` prompt. The control channel is a Unix-domain socket in `~/.config/syncr` (owner-only), never a network port (ADR-020).

**Web UI.** The daemon also serves a small page on `127.0.0.1` (a free port unless `--ui-port` is given; `--no-ui` disables it). **Files** opens the folders like a file browser, with each file's state and versions. **Syncs** lists the folders with where their copy is, their status and a switch; opening one gives its options. **Needs you** gathers what waits for an answer: a file changed in two places, a device that wants to join, a copy out of reach. **Log** lists what happened, file by file, and keeps it across restarts (`events.log` beside the registry, readable by its owner only). **Devices** and **Settings** hold the rest. `syncr ui` prints the address, `syncr ui --open` opens it; the local link expires in 60 seconds and signs in one browser tab for up to 12 hours. It never binds beyond the loopback interface and never returns a secret; to reach it from a phone or another machine, put a local reverse proxy in front of it, name that proxy's origin with `--ui-origin` and give that address a password with `--ui-password-file` (local links open the loopback page only; see [Getting started](docs/GETTING-STARTED.md#from-another-device-on-your-own-network)). Those settings, and the port, live in `daemon.properties` beside the registry so that `syncr daemon start` needs no flags; anything given on the command line overrides the file, and the page's **Settings → Open syncr from another device** edits it. **Add a folder** creates or joins a repository with any installed backend, one question at a time; the passphrase and provider credentials it collects are written to owner-only files under `~/.config/syncr/secrets/`, the same as `--passphrase-file` and `--credentials-file`, so the daemon can reopen the folder after a restart. "Use a folder already set up" hosts an existing syncr folder (the same as `syncr daemon add`): leftover secret files for that path are reused, otherwise the page asks for the passphrase and any provider credentials. "Stop syncing" stops hosting a folder and leaves it, its `.syncr` config, the repository and the daemon's secret files as they are. Browsing files reads only, nothing is hashed or fetched.

Credentials and recovery secrets are collected through protected input, not command-line arguments. A second client connects using repository configuration and a recovery/enrollment secret transferred separately from the storage provider.

```mermaid
flowchart LR
    AF[Folder A] <--> AC[Java client A]
    AC <--> AD[(Local H2)]
    AC <--> AP[Storage plugin]
    AP <--> R[(Encrypted fixed-size repository objects)]
    R <--> BP[Storage plugin]
    BP <--> BC[Java client B]
    BC <--> BD[(Local H2)]
    BC <--> BF[Folder B]
```

## Sync one folder between two Macs, no server

Direct peer-to-peer needs no repository in the cloud. Both Macs must be able to
reach each other, usually by being on the same network, and both daemons must be
running at the same time: a live connection carries nothing while one end is
asleep.

**On the Mac that stays put**, say the mini. Create the folder's repository and
choose a port to accept connections on:

```text
syncr peer init ~/notes --passphrase-file ~/.config/syncr/notes.pass
syncr peer listen --address 0.0.0.0:4242
syncr peer share ~/notes --address mac-mini.local:4242 --qr
```

`peer share` prints one `syncrp1:` value and draws it as a QR code. Use the
Bonjour name rather than the address it happens to have today; a lease change
would break a pinned address and not the name. macOS asks at the firewall the
first time the daemon binds the port, and you accept it for the syncr runtime.

**On the laptop**, prepare a local actor from that value alone:

```text
syncr peer enroll ~/notes --invite syncrp1:...
```

It prints this laptop's device fingerprint and actor. Approve exactly those on
the mini, which is the one step still transcribed by hand:

```text
syncr peer add --folder ~/notes --device <laptop-fingerprint> \
  --peer-actor <laptop-actor> --passphrase-file ~/.config/syncr/notes.pass
syncr daemon start
```

**Back on the laptop**, finish and start syncing. The passphrase is asked for
here, and it deliberately does not travel in the invite:

```text
syncr peer join ~/notes --invite syncrp1:...
syncr daemon start
syncr peer status
```

Both folders now converge in both directions. Only the mini accepts
connections; the laptop dials out, so a laptop that roams never needs a stable
address of its own.

Reading the status: `waiting-for-peer` is normal while the other Mac is asleep.
A peer that answers but refuses the session is reported separately from an
unreachable one, and means the approval is missing or withdrawn on that side.
The four progress numbers stay separate on purpose, so a change recorded
locally is never shown as a change the other Mac has.

On different networks, where neither Mac can dial the other, a relay carries the
same session between them. It stays a fallback: the daemon tries the direct
address first, uses the relay only when that fails, and returns to direct as
soon as it answers, so `syncr peer status` reads `connected via direct` or
`connected via relay`. Point one at a folder with `syncr peer relay add`, using
a credential and issuer key from whoever runs it. The operator forwards
ciphertext between two devices that authenticate each other, and cannot read
what passes through.

For syncing while one Mac is away, give the same folder a storage backend as
well:

```text
syncr peer backend --folder ~/notes --backend sftp --location user@host:/srv/syncr
```

It stays one folder, one repository and one history. The backend is a second
destination for the same commits, so a server that is down leaves them owed
while the peer keeps receiving them, and `syncr status` reports the two
separately.

One limit worth knowing before you rely on it. Direct peer-to-peer keeps every
version forever and refuses to reclaim space, so plan for the folder's whole
history rather than its current size.

Full guide, including reachability, retirement and recovery:
[P2P-CLI.md](docs/P2P-CLI.md).

## Recovery

[RECOVERY.md](docs/RECOVERY.md) is the walkthrough, with what each step prints. In short: keep three things outside the folder and you can rebuild it on any machine — the passphrase, the credentials file for a remote backend, and the recovery kit, `syncr repo kit --folder <f> --into kit.properties` (the repository id and backend configuration, no secret). If `.syncr` is lost or corrupt, or the disk is new:

```text
syncr repo rebuild ~/notes --kit kit.properties --passphrase-file pass --credentials-file creds
```

A fresh actor joins, starts from the latest checkpoint, adopts the local files that already match, installs the missing ones and keeps any file that differs as a sibling version. `syncr repo checkpoint` writes a checkpoint by hand; the daemon writes one whenever it has indexed 50 commits beyond the best one on the store, so new clients never replay the whole history.

A rebuild recovers what the server has, and only that. A folder that also syncs
peer to peer captures and retains locally before delivering, so anything captured
while the server was unreachable, or in the seconds before a disk failed, was never
on it and cannot come back from it. `syncr status` reports what is still owed, and
that number is exactly what a rebuild would lose. A folder with two destinations
rebuilds with both, so it serves its peer again rather than only the server.

## Members and retirement

Every device that knows the passphrase is a member; `syncr repo members` lists them with the epoch each last published in. To exclude a lost or stolen device, run on any other one:

```text
syncr repo retire <actor> --folder ~/notes --passphrase-file pass --new-passphrase-file new
```

The repository moves to a new epoch: a fresh random key, a new passphrase, and a membership record that fixes where the retired device's accepted history ends. Anything it publishes afterwards is rejected by everyone, and it cannot read anything published from then on. Each device you keep needs the new passphrase once, `syncr repo passphrase --folder ~/notes --passphrase-file new`; until then it keeps reading but stops publishing. A retired device that should come back joins again under a fresh identity with `syncr repo rebuild ~/notes --force`; its local files, including unsynced edits, are kept. What a retired device already downloaded stays with it, and its backend credentials are yours to rotate with the provider.

## Maintenance

[MAINTENANCE.md](docs/MAINTENANCE.md) covers the day-to-day: status, pausing a root, verifying the store, what syncr carries of a file and what it drops, and the diagnostics to attach to a bug report. On space: `syncr repo gc` reports candidate objects and reachability problems without deleting data. The SYN-031 security review found that the current storage contract cannot prove a complete client roster or all-client quiescence: a listing can omit a client or its in-flight publication. Automatic deletion is therefore refused, including `--delete` and `--grace-only`. Planning, export and repository switching remain available; no timeout or set of observed acknowledgments overrides this safety gate. See [the security review](docs/security/SYN-031.md).

## Re-creation and migration

To reclaim everything a repository no longer needs, or to change its object size or its keys wholesale:

```text
syncr repo recreate --folder ~/notes --passphrase-file pass --new-passphrase-file new [--object-size 4194304] [--heads-only]
```

A fresh repository appears next to the old one, with every version, conflict and tombstone exported into it (`--heads-only` keeps only the current files) and every object re-uploaded under the new keys and size. This folder switches to it at once; every other device sees the pointer on its next sync, stops publishing, and switches with `syncr repo switch --folder ~/notes --passphrase-file old --new-passphrase-file new`, keeping whatever it had not published yet. `syncr repo recreate --finish` refuses automatic removal of the old namespace because the current protocol cannot prove that every retained client has switched. Retain the old repository and its recovery material. `--dry-run` shows what would be exported.

## Test servers

`docker/compose.yaml` starts throwaway servers on this machine to try syncr against without touching a real account. Every service binds to 127.0.0.1 only; the password is public (`syncr` / `syncr-test`).

**SFTP** — OpenSSH on `127.0.0.1:2222`. It also mounts a small tmpfs at `/small`, which a test may fill on purpose (`tools/hybrid_smoke.py`) instead of filling this disk; it is empty again after a restart:

```text
docker compose -f docker/compose.yaml up -d
printf 'password=syncr-test\n' > /tmp/ssh-creds && chmod 600 /tmp/ssh-creds
# init asks about the host key the first time and records it; --trust-host-key answers for you.
syncr init ~/tmp/notes --backend sftp --location sftp://syncr@127.0.0.1:2222/config/syncr \
    --credentials-file /tmp/ssh-creds
syncr sync --folder ~/tmp/notes --credentials-file /tmp/ssh-creds
ssh -p 2222 syncr@127.0.0.1 'ls -l /config/syncr/*'         # password syncr-test: only 1 MiB blobs
```

**WebDAV** — Nextcloud (SabreDAV) on `127.0.0.1:8080` and Apache httpd `mod_dav` on `127.0.0.1:8081`. Nextcloud's first start takes about a minute. HTTPS is not required on loopback (`allowHttp` is set automatically for `127.0.0.1`):

```text
# wait until Nextcloud answers /status.php with installed:true
printf 'password=syncr-test\n' > /tmp/dav-creds && chmod 600 /tmp/dav-creds
syncr init ~/tmp/notes-nc --backend webdav \
    --location http://syncr@127.0.0.1:8080/remote.php/dav/files/syncr/notes \
    --credentials-file /tmp/dav-creds
syncr init ~/tmp/notes-httpd --backend webdav \
    --location http://syncr@127.0.0.1:8081/dav/notes \
    --credentials-file /tmp/dav-creds
SYNCR_LIVE_WEBDAV=1 ./gradlew :syncr-storage-webdav:test :syncr-cli:test --tests '*Live*'
```

A second folder joins with `syncr connect ... --repository <id>`; with the daemon running, both folders stay in sync through the container. `docker compose -f docker/compose.yaml down -v` stops the stack and drops the data. The compatibility matrix is in [STORAGE-PLUGINS.md](docs/STORAGE-PLUGINS.md).

## Design commitments

1. Synchronize file bytes and encrypted metadata in both directions; the remote store runs no syncr server.
2. Treat filesystem events as fast hints, backed by complete scans; detect remote changes through polling and optional provider change feeds.
3. Use path-scoped version vectors with exact parent ancestry and retain concurrent heads. Vector order alone never discards a sibling; wall-clock timestamps never select a winning edit.
4. Publish immutable, authenticated commits only after their content objects are uploaded; require no shared mutable head or distributed lock.
5. Give every persisted syncr remote object the same configured wire size, including metadata and commit records. The default size is 1 MiB, fixed per repository at init ([FORMAT.md](docs/FORMAT.md)); small segments pack into one object and large metadata paginates.
6. Encrypt file names, paths, manifests, and bytes on the client. Fixed sizes do not conceal traffic timing, object count, or access patterns.
7. Keep local transfer and apply journals durable. A missing remote object or inaccessible local folder is an error, not a deletion instruction.
8. Retain history and tombstones in the MVP. Repository re-creation supports export and migration; automatic physical reclamation is disabled until a complete enrollment and publication-fencing protocol is reviewed.

## Inspiration and project boundaries

[Syncany](https://github.com/syncany/syncany) provides the architectural inspiration: a Java client with storage adapters and an encrypted repository. Its source repository is archived. syncr is a new implementation and a new format, with no initial compatibility promise. See [the comparison and references](docs/REFERENCES.md).

syncr is zero-trust in one precise sense: **zero trust in the remote storage provider**. Local machines, enrolled clients, and installed plugins are trusted in v1. This does not promise protection against an infected client or a provider that deletes or indefinitely hides all data.

## Contributing and licensing

syncr is licensed under the [Apache License 2.0](LICENSE) (SPDX: `Apache-2.0`); see [NOTICE](NOTICE) and [CONTRIBUTING.md](CONTRIBUTING.md). Contributions are accepted under the same license with a Developer Certificate of Origin sign-off.

The relay, which you only need when two devices cannot reach each other, is a separate program. It is free to use, also at work, but its source is closed. It cannot read what it carries, its [protocol](docs/RELAY.md) is public, and anyone may write another one.

Syncany is architectural inspiration only; no Syncany source code is included.
