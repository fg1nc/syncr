# Running it, and what it carries

What the daemon does without being asked, what you run yourself, exactly which
parts of a file survive the trip to another device, and what to send when
something is wrong.

[RECOVERY.md](RECOVERY.md) is the other half: getting a folder back when the
state beside it is gone.

## What happens without you

A running daemon hosts every registered root. For each one it watches the
folder and publishes what changes, polls the repository for other devices'
commits and applies them, and writes a checkpoint whenever it has indexed 50
commits beyond the best one on the store, so a new device never replays the
whole history.

Everything else in this document is something you run.

```sh
syncr status              # all roots
syncr status --json       # the same, for a script
syncr daemon list         # which folders are registered, and where their passphrase file is
```

```text
daemon pid 59415, up since 2026-09-19T13:43:36.395509Z, 1 roots
/tmp/notes  [filesystem 5s6u6or2xjepiqekju3yqehqhy]
  local:  watching 4 directories, 0 pending, last scan 16 s ago
  remote: probing every 5 s, last poll 16 s ago, next in 39 s, 0 commits indexed, 0 paths applied, ok
```

`syncr daemon sync` pulls and publishes one root or all of them now instead of
waiting for the next poll. `syncr daemon pause --folder <f>` stops publishing,
downloading and applying for a root while still noticing changes — the status
line gains a `PAUSED` — and `resume` starts it again, scanning and polling at once.

A paused root stays paused when the daemon restarts, and when you remove the
folder and add it again. An upload that was already running when you paused
finishes. `syncr daemon sync` still works on a paused root: it synchronizes once
and leaves the root paused. A directly connected peer can still fetch what the
root had published before the pause.

For a temporary pause use `syncr daemon pause --for 15m --folder <f>`.
The other durations are `1h` and `tomorrow` (next midnight in the daemon's
local time zone). The folder view offers the same choices. An absolute
deadline survives a restart. Automatic workers check it on waking and scan
and poll again after expiry. Resume an indefinite pause explicitly before
setting a timer. An older daemon treats any pause marker as indefinite,
so use explicit resume after a downgrade.

Set `SYNCR_UPLOAD_KIB_PER_SECOND` and `SYNCR_DOWNLOAD_KIB_PER_SECOND` in the
environment of the process doing the sync. For example, to share 512 KiB/s
upstream and 2 MiB/s downstream across all folders of a foreground daemon:

```sh
SYNCR_UPLOAD_KIB_PER_SECOND=512 SYNCR_DOWNLOAD_KIB_PER_SECOND=2048 syncr daemon run
```

Each direction defaults to unlimited (unset or zero). Use whole KiB/s and
restart the daemon to change the values. A separate CLI process has its own
budget. The limits pace provider PUT and GET streams (including local storage
and retries) and peer object fragments. Network buffers can burst. Listing,
control messages and transport overhead are outside the budget. Very low
rates can exceed provider or peer timeouts.

## Checking that the store still holds what you think

```sh
syncr daemon verify        # every root, local checksums against the published commit
syncr daemon verify-full   # every root, downloads and reconstructs
```

```text
/tmp/notes: local checksums, 7 files, 0 problems
/tmp/notes: 1 actors, 1 commits, 9 objects, 0 problems
```

The same two exist per folder as `syncr verify [--full] --folder <f>`, and
`syncr repair --folder <f>` republishes current files whose objects are missing
or corrupt, from your local copies. A damaged *historical* commit is not
repairable from here: the bytes are not on this machine.

Running one of these after a provider outage, a disk replacement or a restore
is worth the minutes. `verify` is cheap; `verify-full` downloads every current
object and is the one that catches a provider that quietly lost bytes.

## Space

`syncr repo gc` reports and never deletes:

```text
walked 4 commits and 0 checkpoints (0 unreadable); 8 objects on the store, 8 reachable
0 unreferenced (0 MiB): 0 seen for the first time, 0 unreferenced for over 7 days
report only; automatic physical deletion is disabled.
```

The [SYN-031 review](security/SYN-031.md) is why: a listing cannot prove a
complete client roster or that every client is quiet, so no timeout and no set
of acknowledgments makes deleting safe. To actually reclaim space, re-create
the repository — `syncr repo recreate`, in the
[README](../README.md#re-creation-and-migration).

Until you do, the store keeps every version. Measured, that is about 3 MiB per
commit at the default object size, whatever the edit weighed: see
[What it costs](#what-it-costs).

## What syncr carries of a file

Tested by syncing a folder holding each case to a second device, and looking at
what arrived.

| Carried | |
| --- | --- |
| File contents | Byte for byte, whatever the file is. |
| Modification time | Preserved, to the millisecond it was captured with. |
| Executable bit | An executable file arrives executable on POSIX: the owner's execute bit is set, and the rest of the mode is the receiving machine's default, so `755` arrives `744`. On Windows the bit is neither read nor set. |
| Empty directories | Synced as directories, not dropped. |
| Nested directories | Any depth, within the path limits below. |
| Non-ASCII names | Preserved; names are normalized to Unicode NFC. |

| Not carried | What happens instead |
| --- | --- |
| Permission bits other than executable | **A `600` file arrives `644`.** Only the executable bit travels ([ADR-001](DECISIONS.md)); everything else is the receiving machine's default. Do not rely on a synced folder to keep a file private on the other device. |
| Ownership, groups, ACLs | Local to each machine. |
| Extended attributes, resource forks | Dropped. A macOS tag set on one device is not on the other. |
| Symbolic links | Not followed and not synced. `inspect` reports them. |
| Sockets, devices, FIFOs | Not synced; reported as `SPECIAL_FILE`. |
| Hard links | Each name becomes an ordinary independent file on the other device. |
| `.syncrignore` | Deliberately never synced, so each device decides its own. A rebuilt folder therefore starts without one — see [RECOVERY.md](RECOVERY.md#what-a-rebuild-does-not-bring-back). |

### Names a repository will not take

`syncr inspect <folder>` lists what would be refused, before you find out at
sync time:

```text
/tmp/notes: 7 files, 3 directories, 52 bytes, 7 hashed, 1 ignored, 5 problems, scan complete
  ! UNSUPPORTED_NAME     bad:name.txt  (INVALID_CHARACTER)
  ! SPECIAL_FILE         a-fifo  (not a regular file)
  ! UNSUPPORTED_NAME     CON  (RESERVED_NAME)
  ! SYMLINK              link-to-plain.txt  (not followed)
  ! UNSUPPORTED_NAME     trailing space   (TRAILING_DOT_OR_SPACE)
```

The rules are the same on every platform, because a repository written on one
has to be usable on the others:

- **Invalid characters** — control characters, `\`, and the characters Windows
  forbids (`< > : " | ? *`). A macOS file called `notes: draft.txt` is refused.
- **Reserved names** — `CON`, `PRN`, `AUX`, `NUL`, `COM1`…`LPT9`, which Windows
  cannot create.
- **Trailing dot or space** — Windows silently strips them, so syncr refuses
  them rather than let two devices disagree about a name.
- **Length** — 255 bytes per segment, 4096 bytes per path, measured in UTF-8.
- **Canonical collisions** — two names that normalize to one path. Both are
  reported rather than one quietly winning.

A refused path is left alone on disk and simply not published. Rename it and it
syncs.

## When something is wrong

`syncr status` first: it says whether the daemon is running, whether a root is
paused, when it last scanned and polled, and whether the last poll failed.
`--json` is the same content for a script, in every state. With no daemon it
answers `{"daemon":false}` and still exits 1, so a script can read either the
document or the exit code; the sentence a person wants goes to stderr, which
keeps stdout parseable either way.

The daemon's log is beside its socket — `syncr daemon start` prints the path,
and it is `<config>/syncr/daemon.log` for a manually started daemon,
`<install>/logs/daemon.log` for the installed service
([DISTRIBUTION.md](DISTRIBUTION.md)):

```text
syncr daemon pid 59415: hosting 0 roots (…/syncr/roots.properties); control socket …/syncr/daemon.sock
15:43:37 a: published commit 2 (1 files, 0 directories, 0 deletions)
15:43:37 a: verified: 7 files, 9 objects, 0 problems
```

### A warning that a secret is inside a synchronized folder

```
WARNING: the passphrase file /home/me/notes/notes.pass is inside the synchronized folder /home/me/notes …
```

`syncr status`, the daemon log and the commands print this when a folder was
registered with its passphrase, credentials or key inside a synced folder. The
folder keeps syncing and nothing is deleted. Moving the file is not enough: the
history keeps the copy already published, and so does every other device.

1. Move the file outside every synced folder, for example to `~/.config/syncr/`.
2. Tell syncr where it is now, as the warning says. For a passphrase or
   credentials file, run `syncr daemon add <folder>` again with
   `--passphrase-file` and `--credentials-file`.
3. Replace the secret. For a passphrase, `syncr repo recreate` with
   `--new-passphrase-file` moves the folder to a new repository. Change storage
   credentials with the provider. For a private key, make a new one and withdraw
   the old one from the server.

A command that names a secret file inside a synced folder is refused if the
folder is not registered with that file. Move the file and name its new location.

### A warning that a storage location is inside a synchronized folder

```
WARNING: the storage location /home/me/notes/store/… of the folder /home/me/notes is inside the synchronized folder /home/me/notes …
```

An earlier version accepted a repository stored inside a synced folder and
published the repository's own objects as files, again at every pass. The folder
keeps syncing and nothing is deleted. A folder now leaves its own repository out.
The repository of a different folder is still published as ordinary files.

1. Stop syncr on this computer: `syncr daemon stop`.
2. Move the directory the warning names outside every synced folder. Keep its
   name.
3. Set `provider.root` to the new place in `.syncr/config.properties` of every
   folder on this computer that uses it. On Windows write `/` or `\\` between the
   names.
4. Start syncr again. The next pass publishes that the copied objects are gone, so
   other devices remove their copies. The history keeps them.

To get the space back, `syncr repo recreate --heads-only` moves the folder to a new
repository that holds the current files and none of the history.

### What to send, and what to take out

A useful report is: the version (`syncr --version`), what you did, what you
expected, `syncr status --json`, the tail of the daemon log, and
`syncr inspect <folder>` if it is about which files sync.

Before sending, know what is in those:

- **Passphrases are not.** They are never logged and never written to the
  registry; `syncr daemon list` and `roots.properties` hold the *path* of a
  passphrase file, not its contents. Nor are they ever command-line arguments —
  that is what `--passphrase-file` is for, since arguments are visible to every
  process on the machine.
- **Paths, file names and folder names are.** The log names roots; `inspect`
  and conflict output name files.
- **The repository id and actor ids are.** They identify the repository and the
  devices, not their contents, and they are what makes a report about the right
  thing. They are not secrets — the recovery kit holds the repository id and
  says so — but they are yours to share or not.
- **Backend locations are**: an SFTP host and path, a WebDAV URL.

So redact by replacing, not by deleting: keep one consistent fake name per real
one, or the report stops making sense. Paths and repository ids matter far more
to whoever reads it than the file names do.

## What it costs

Measured on the filesystem backend, not modelled: the run, the corpora and the
machine are in [SYN-029.md](probes/SYN-029.md), with every number in
[its evidence file](evidence/benchmark-2026-09-19.json). A distant
backend adds its round trips: with 80 ms, publishing 27 MiB took 11 s over SFTP,
4 s over WebDAV and 25 s over FTP ([Real transports](probes/SYN-029.md#real-transports)).
What a new device pays to receive it is in [DOWNLOADS.md](probes/DOWNLOADS.md).

**A publication sends about twice what it publishes.** Every object is read
back and compared before the commit that needs it is published, so 102 MiB of
new content moved 170 MiB up and 169 MiB down. That read-back is why a commit
never points at bytes the storage location has not confirmed, and it is the
figure to use when a provider charges for traffic.

**A changed large file is read back to save the upload.** An unchanged file is
skipped entirely. For a changed one, the pieces that did not move are compared
with what the location holds and reused: one byte in a 64 MiB file cost 4 MiB
up and 68 MiB down. A file whose contents shift or change throughout is sent
again in full. Large files that change often are the case to think about before
syncing them.

**A small edit costs one object size.** Rewriting a small file costs 3.0 MiB at
the default `B` of 1 MiB, 0.8 MiB at 256 KiB, 12.0 MiB at 4 MiB — three objects
per commit, whatever the edit weighed. Packing is what keeps that from applying
to every file: 2000 files of 2 KiB published as six objects, not two thousand.

**The repository grows by about that much per commit, and stays grown.**
Fifty commits each changing one 8 KiB file took a 3.9 MiB folder to 157 MiB on
the store. Nothing reclaims it — see [Space](#space) above — so a folder under
continuous sync needs a storage location sized for its history, not its
contents.

**Memory: give it 96 MiB, and size does not much matter after that.** A 48 or
64 MiB heap cannot open a workspace at all, and not because of the folder: the
passphrase derivation is Argon2id with 64 MiB of memory by design, spent before
a file is read. Above that floor the engine streams — a 256 MiB file and a
folder of 5000 files both went through 96 MiB.

**A first catch-up takes about as long as the first publication.** Publishing
5000 small files and receiving them on a new device took 11 s in all on the
filesystem backend. With 80 ms of network delay, a new device received 27 MiB in
9 s over SFTP or FTP and 2.5 s over WebDAV
([First sync](probes/SYN-029.md#first-sync)). A poll that finds nothing costs three
listings and no reads.

One number is a decision rather than a measurement: object size `B`, fixed when
the repository is created (`syncr init --object-size`, 1 MiB by default). Every
object on the store is exactly that size, so it is also the granularity of what
a small edit costs. Changing it later means re-creating the repository.

The modelled figures — object counts, discovery requests, bootstrap volume —
are in [COST-MODEL.md](COST-MODEL.md), and the protocol's own ceilings are in
[P2P.md](P2P.md) section 7 and [RELAY.md](RELAY.md) section 7.

## Estimate capacity before filling a disk

Run this one-shot command when the daemon has released the folder.

```sh
syncr repo capacity --folder ~/Notes --warn-at-mib 8192 --small-commits 100
syncr repo capacity --folder ~/Notes --retained-limit-mib 4096
```

The first command estimates backend bytes from distinct names across all pages in
the format's namespaces and the repository object size. It does not download the
objects. Listings can omit names and the server can charge for other data. Check
the provider's own quota as well. A full enumeration can be expensive. The optional
projection assumes three additional objects per small independent commit, excluding
checkpoints. Batching or larger changes will give different results.

For peer and hybrid folders, the report also shows retained bytes, private state
(including retained bytes), usable disk space and any local ceiling. Hybrid reports
show pending backend roots separately. A retained ceiling persists on this device
under `.syncr/retained/byte-limit`. Zero clears the ceiling. Existing history is
preserved, even when it already exceeds the ceiling. New captures and incoming
objects can stop until space is available. The limit covers retained ciphertext,
so allow extra space for private state and temporary staging. Reapply the ceiling
after creating a fresh local state.

Exit status 1 reports an error, a reached local ceiling or either destination
reaching the optional warning threshold. The threshold is advisory and does not
change write admission. The retained ceiling acts locally and cannot impose a
remote quota. A generic SFTP write failure can mean insufficient space, quota or
permissions. Check these as well as connectivity before retrying.

### Storage and growth

On the computer running Syncr, choose **Syncs → a folder → Storage and growth**.
Opening the view or running `repo capacity` requests a listing. Each records one
sample per destination per UTC day under `.syncr` and keeps up to 31 daily samples.
There is no scheduled provider scan. Reopen on the same day to replace its sample.
Seven and thirty day figures compare with the exact dates. Missing dates show
insufficient history. The time to fill divides available bytes by positive daily
growth over 30 days, or 7 if the 30-day observation is missing. A warning appears
when usage reaches 90% of used plus available bytes, available space runs out, or
the projection falls to seven days. The CLI's explicit warning threshold still
controls exit status.

Applied bytes sum the indexed versions installed locally. Unpublished edits and
unapplied changes can differ. The two data estimates count distinct indexed data
objects at the repository wire size. A pack used by current and historical files
counts once toward current data. Other bytes include metadata, bootstrap and any
unclassified difference between the listing and the index. This figure is unknown
if the listing is smaller than the indexed data. These are estimates, especially
when delivery is pending. Local retained space is limited by both the configured
ceiling and free disk space. Filesystem backends report free volume space. A
remote provider without a quota API reports unknown space and no fill date.

For an 8 KiB rewrite in its own commit, the cost model in `tools/costmodel.py`
and the `retention-growth` fixture predict one data pack, one changeset and one
commit. With ten such commits a day for 30 days, that is 900 logical PUTs per
backend before retries, plus verification reads. Grouping ten edits into one
commit can reduce both the request count and padding.

| Object size fixed at creation | One small commit | 300 small commits |
| --- | ---: | ---: |
| 256 KiB | 0.75 MiB | 225 MiB |
| 1 MiB | 3 MiB | 900 MiB |
| 4 MiB | 12 MiB | 3,600 MiB |

Smaller objects reduce padding for frequent small edits. Larger objects can
reduce requests for large files. The estimates exclude checkpoints and retries.
When approaching quota, raise the ceiling if the disk permits, add capacity or
recreate into a separate destination and verify it before switching. Keep an
independent backup. Removing live files does not reclaim retained history.

### Review unused storage and verify a move

In **Syncs → Advanced → Unused space**, review the count and age of
objects with no known references. The byte estimate multiplies the observed
candidate count by the repository object size. It excludes provider overhead,
new writes and changes in packing. A stale listing or unreadable history
can hide references. A candidate is never permission to delete an object.

Stop other writers and back up first. **Move to a new repository** shows
logical content bytes across versions, conflicts and missing manifests.
Cancel at the preview to leave the repository unchanged. The full export
needs room for a second copy, with a new ID at the same storage location.
Syncr opens the target with a fresh index, checks the exported identities
and reads back every file version before writing the move pointer. A source
change observed during verification stops the announcement. Listings can
lag, so keep writers stopped until the move is complete.

Each device checks the target before acknowledging and switching. The
original repository stays on storage. After announcement it is fenced
against further publication and records acknowledgments. If a target is
incomplete, keep both copies and the old local state. A failed export can
leave a staging directory and an unannounced copy. Inspect these before
retrying. Neither the report nor the move removes old repository data.
Peer and hybrid roots do not support this operation.
