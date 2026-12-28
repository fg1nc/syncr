# Getting a folder back

A syncr folder keeps its state in `.syncr` beside your files. If that state is
gone — a dead disk, a new machine, a folder you deleted by accident — the
repository on the storage location still holds everything that was published,
and this is how you get it back.

Read the first section today. The rest is for the day it happens.

## Run a recovery drill without a terminal

In **Syncs**, choose a storage folder and **Save a recovery kit**. Keep
the kit private and separate from the passphrase and storage credentials.
Save your own `.syncrignore` rules as well. Keep an independent backup
that does not follow synced deletions. A kit locates a repository and
cannot restore data after the storage itself has been lost.

1. In a clean profile open **Add a folder → Recover a folder** and select
   the kit. The first step parses the file locally and checks required
   location fields. Cancel here for a readability test. A readable kit
   does not establish that the account, passphrase or data still works.
2. Keep any surviving files untouched. Pick an empty folder outside other
   sync roots, confirm the provider and address against a trusted record,
   then supply the storage credentials and passphrase. If only the app
   settings were lost and the hidden `.syncr` directory is intact, use
   **Use a folder already set up** with that folder instead.
3. Review exclusions before editing. Wait for synchronization and use
   **Full check**. Compare important files with your independent backup.
   Make a harmless edit in a disposable drill repository and confirm the
   change on a second device. Record the OS, version and result for the
   release drill, without secrets.
4. For one missing file open **Syncs → Advanced → Find a deleted file**.
   Enter its path relative to the folder and choose a version. Review
   the destination before confirming the restore.
5. For a lost device revoke the provider credentials, then select that
   device under **Devices → Remove this device** on a trusted computer.
   Set a new passphrase, update the remaining devices and refresh the kit.
   Already downloaded files remain on the lost device. A peer-only or
   hybrid folder requires the dedicated peer recovery and enrollment flow.


## The three things to keep

Outside the folder, because the folder is what you are recovering:

1. **The passphrase.** Without it nothing on the storage location can be read —
   not by a provider, not by you. Syncr cannot reset it.
2. **The credentials for the backend**, if it is not a local directory: the
   SFTP password or key passphrase, the WebDAV password, the Dropbox login.
3. **The recovery kit**: the repository id and the backend configuration.

The kit is a small properties file with no secret in it:

```sh
syncr repo kit --folder ~/Documents/notes --into ~/Dropbox/notes-kit.properties
```

```text
wrote ~/Dropbox/notes-kit.properties for repository z26vdnowy4glqmo3utb7ymbpua; keep the passphrase elsewhere
```

```text
#syncr root configuration; no secrets live here
#Sat Sep 19 16:55:20 CEST 2026
B=1048576
formatVersion=1
provider.root=/Volumes/backup/syncr/z26vdnowy4glqmo3utb7ymbpua
providerId=filesystem
repoId=z26vdnowy4glqmo3utb7ymbpua
```

Because it holds nothing secret, it can live anywhere you will still have after
the machine is gone — another cloud folder, a note, a printout. The passphrase
belongs somewhere else entirely; a kit and a passphrase in the same place is one
compromise, not two.

Keep a separate copy of your `.syncrignore` with it. Restore the rules before
rebuilding, since the rebuild itself can publish local changes. Preview eligible
local paths without contacting the provider, changing state or registering a folder:

```sh
syncr repo rebuild ~/Documents/notes --kit ~/Dropbox/notes-kit.properties --dry-run
```

This lists the local inventory. It cannot predict remote changes or distinguish
which local files match the repository. Investigate scan problems first. See
[What a rebuild does not bring back](#what-a-rebuild-does-not-bring-back).

**Prove it works before you need it.** Restoring into an empty directory changes
nothing and answers the only question that matters:

```sh
syncr restore --folder ~/Documents/notes \
  --passphrase-file ~/.config/syncr/notes.pass --into /tmp/notes-proof
```

To preview and copy a previous state by date, see [Copy a folder as of a date](SNAPSHOT-RESTORE.md).

### When the restore says something is missing

A whole restore gives back the latest state or stops before writing anything.
It stops when this device knows of a change it does not have:

```text
nothing restored: this device cannot give back the latest state of the folder
  ! commit 7 of device y657ne not available yet: data it refers to is missing from the storage or damaged
Run the restore again when what is missing is available.
To restore what this device has without it, allow an incomplete restore (--allow-incomplete).
```

- **not available yet**: the other device is still uploading, or the storage
  lost or damaged an object. Leave the other device on and syncing, then try
  again. If a current file's object is damaged, `syncr repair` on a device that
  has the file sends it again.
- **refused**: the commit failed validation. It is never accepted later, and
  neither are commits built on it, so waiting does not help; go on without them.
- **newer commits can exist**: the storage did not answer, its disk is not
  mounted, or the passphrase changed. Fix that first if you can.

If the older state is good enough, or all there is, ask for it. The report says
how far it goes and what it leaves out:

```sh
syncr restore --folder ~/Documents/notes --into /tmp/notes-old --allow-incomplete
```

```text
restored 12 files and 2 directories, 48211 bytes, into /tmp/notes-old
  ! this is not the latest state; it goes up to commit 6 of device y657ne, commit 3 of device yqduk7
  ! commit 7 of device y657ne not available yet: data it refers to is missing from the storage or damaged
```

This also works without the storage for a folder that syncs device to device as
well, because it keeps its own copy of the history. A folder with a storage only
has the contents nowhere else, so an incomplete restore still needs to read them
from there. On the web page, choose **Copy an older state without them** in
**Copy everything to an empty folder**. A single old version
([below](#one-file-one-version)) needs none of this.

A folder that syncs only from device to device knows what the other devices have
listed. A device that is off cannot announce its latest edits, so turn it on
first if you want them.

## A new machine, or a lost `.syncr`

With the kit, the passphrase and (for a remote backend) the credentials file:

```sh
syncr repo rebuild ~/Documents/notes \
  --kit ~/Dropbox/notes-kit.properties \
  --passphrase-file ~/.config/syncr/notes.pass
```

```text
rebuilt ~/Documents/notes as actor yoh45g3r4si6zoirm3piluh4ya: 4 commits indexed,
0 paths adopted, 1 installed, 0 deleted, 0 kept local; NOTHING_TO_PUBLISH
```

The kit names the key, known-hosts or trust-store file of the computer it was
written on. When this computer keeps them elsewhere, add `--identity <key file>`
(SFTP) or `--known-hosts <file>` (SFTP known hosts, or the WebDAV/FTPS trust
store). The rebuilt folder keeps the new paths.

The folder can be empty or can still hold files:

- **adopted** — a local file that already held the current version. It is kept
  as it is, and nothing is downloaded for it.
- **installed** — a file that was missing locally and came down from the
  repository.
- **kept local** — a local file that differed from the current version. It is
  never overwritten: it stays, and it is published as a sibling, which means
  you settle it in [CONFLICTS.md](CONFLICTS.md) afterwards.

The rebuilt folder joins as a **fresh actor** — a new device identity, listed by
`syncr repo members` once it publishes something. The old identity keeps its
place in the history; nothing is rewritten to pretend the old machine was this
one.

A rebuild starts from the newest checkpoint rather than replaying every commit,
which is why it is fast on a long history. The daemon writes a checkpoint
whenever it has indexed 50 commits beyond the best one on the store, and
`syncr repo checkpoint` writes one by hand.

### What a rebuild does not bring back

- **Anything never published.** A rebuild recovers what reached the storage
  location. For a folder that also syncs peer to peer, `syncr status` reports
  what the server is still owed, and that number is exactly what a rebuild would
  lose; see the retention boundary in the [README](../README.md#recovery), since
  what was captured while only a peer was reachable was never on the server.

  That figure comes from the daemon, so it needs one running
  (`syncr daemon start`) — without it `status` only says there is no daemon. It
  is also reported per destination, so it appears for a folder with two of them
  and not for a folder that publishes to the server alone. On a single-destination
  folder you can still read, the way not to lose unpublished work is simply to
  publish it: `syncr sync --folder <f>`.
- **Your ignore rules.** `.syncrignore` is deliberately not synced — each device
  decides its own — so a rebuilt folder starts with none at all, and the first
  sync will happily publish the build output and dependency directories your old
  rules excluded. On a folder holding `node_modules/` and a `.DS_Store`:

  ```text
  # with the ignore file
  ~/Documents/notes: 1 files, 0 directories, 30 bytes, 1 hashed, 3 ignored, 0 problems, scan complete
  # rebuilt, no ignore file
  ~/Documents/notes: 3 files, 1 directories, 37 bytes, 3 hashed, 1 ignored, 0 problems, scan complete
  ```

  Put the file back before the first sync, or run `syncr inspect <folder>` and
  write it again. Keep a copy beside the kit.

## One file, one version

Nothing is overwritten and nothing is deleted from history, so an old version of
one path is always there to take back. List what the repository has:

```sh
syncr history notes.txt --folder ~/Documents/notes \
  --passphrase-file ~/.config/syncr/notes.pass
```

```text
notes.txt: 4 versions
  nvrdrsbsheweo6osgrzwypjnum  11 bytes   by y657ne #1 2026-09-19T12:37:28.705Z
  3vmv7cyguveycqwtvzwandrzsm  30 bytes   by y657ne #2 2026-09-19T12:38:32.396Z  after nvrdrsbsheweo6osgrzwypjnum
  p43iprfn7n46dc33zkccl6pyxu  30 bytes   by yqduk7 #1 2026-09-19T12:38:32.400Z  after nvrdrsbsheweo6osgrzwypjnum
* akmpodkxrp2w7chsb7xu4yvowm  30 bytes   by yqduk7 #2 2026-09-19T12:38:32.400Z  after p43iprfn7n46dc33zkccl6pyxu,3vmv7cyguveycqwtvzwandrzsm
* at the path, + another current version; restore with: syncr restore <path> --version <id> [--into <dir>]
```

Take one back beside the current file rather than over it:

```sh
syncr restore notes.txt --version nvrdrsbsheweo6osgrzwypjnum --into /tmp/old \
  --folder ~/Documents/notes --passphrase-file ~/.config/syncr/notes.pass
```

```text
extracting: nvrdrsbsheweo6osgrzwypjnum (11 bytes) would be written to /tmp/old/notes.txt; history untouched
restored nvrdrsbsheweo6osgrzwypjnum to /tmp/old/notes.txt
```

Without `--into` it is written at the path, and syncr says what that means
before doing it:

```text
restoring: nvrdrsbsheweo6osgrzwypjnum (11 bytes) would replace the current version
akmpodkxrp2w7chsb7xu4yvowm at ~/Documents/notes/notes.txt and be published as a new version
restored nvrdrsbsheweo6osgrzwypjnum to ~/Documents/notes/notes.txt and published it as
version loacbwtzjvvt5rziszvs43duh4
```

It is an ordinary edit whose content happens to be old. Nothing in the history
is removed either way. `--dry-run` says the same sentence and stops, under
`plan:` rather than `restoring:`, so a transcript shows which one happened:

```text
plan: nvrdrsbsheweo6osgrzwypjnum (11 bytes) would replace the current version
akmpodkxrp2w7chsb7xu4yvowm at ~/Documents/notes/notes.txt and be published as a new version
```

## Damage on the store, not on disk

`verify` compares your files against the checksums in the published commit;
`--full` downloads the payloads and reconstructs them, which is the slower,
stronger answer:

```text
local checksums: 1 files, 0 problems
```

If the store lost or corrupted an object for a current file, `repair`
republishes it from your local copy:

```text
0 files republished, 0 skipped, 0 failed
  no missing or corrupt current files
repair finished: 0 files republished, 0 skipped, 0 failed
```

Repair works on current files. A damaged *historical* commit stays as it is —
the bytes to rebuild it are not on this machine.

## A lost or stolen device

Retirement is not a delete button; it is an epoch change. Run it from a device
you still have:

```sh
syncr repo retire yqduk7dzspcbq4zcwuwl7jypii --folder ~/Documents/notes \
  --passphrase-file ~/.config/syncr/notes.pass \
  --new-passphrase-file ~/.config/syncr/notes.newpass
```

```text
repository moved to epoch 2; retired yqduk7dzspcbq4zcwuwl7jypii; 1 members retained
registered ~/.config/syncr/notes.newpass as the passphrase file of ~/Documents/notes
on every other device you keep: syncr repo passphrase --folder <folder> --passphrase-file <new>
on a retired device you want back: syncr repo rebuild <folder> --force (its files stay)
```

`syncr repo members` then names the boundary — where the retired device's
accepted history ends:

```text
repository z26vdnowy4glqmo3utb7ymbpua is in epoch 2
y657nevhdm3lwrklb4svqr3g3i  this device, 4 commits, last published in epoch 1
yqduk7dzspcbq4zcwuwl7jypii  retired in epoch 2, history accepted up to 6, 6 commits, last published in epoch 1
```

The retired device stops immediately, with the reason:

```text
sync: cannot unlock the repository: wrong passphrase or damaged bootstrap
(the repository is in epoch 2; if a device was retired, the passphrase changed)
```

Every device you keep needs the new passphrase once
(`syncr repo passphrase --folder <folder> --passphrase-file <new>`); until then
it keeps reading but stops publishing.

Be clear about what this does and does not do. From the new epoch on, the
retired device cannot read or publish. What it already downloaded stays on it,
and its copy of the old passphrase still opens the old epoch's objects if it
has them — rotate the backend credentials with your provider as well, and treat
anything that device held as disclosed.

## What syncr will not do for you

`syncr repo gc` reports unreferenced objects and never deletes them:

```text
walked 4 commits and 0 checkpoints (0 unreadable); 8 objects on the store, 8 reachable
0 unreferenced (0 MiB): 0 seen for the first time, 0 unreferenced for over 7 days
report only; automatic physical deletion is disabled. Retain the objects and use this
report for backup or export planning.
```

The [SYN-031 review](security/SYN-031.md) found that the storage contract cannot
prove a complete client roster or that every client is quiet, so no timeout and
no set of acknowledgments makes automatic deletion safe. Reclaiming space is a
deliberate re-creation instead — `syncr repo recreate`, in the
[README](../README.md#re-creation-and-migration).
