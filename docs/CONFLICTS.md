# When two devices change the same file

Syncr never picks a winner by clock. If two devices change one file before
seeing each other's change, both versions survive: one stays at the path, the
other appears beside it, and `syncr conflicts` is where you choose. Nothing is
deleted while you decide, and nothing is deleted by deciding either — the
version you did not keep stays in the history.

This is the task. [PROTOCOL.md](PROTOCOL.md) section 4 is the rule it follows.

## What a conflict looks like

Two devices edit `notes.txt` between syncs. The second one to sync sees it:

```text
applied: 0 files, 0 deletions, 0 directories, 1 kept local changes
  ! notes.txt: changed locally while a remote version arrived; kept as a sibling
PUBLISHED: commit 1, 1 files, 0 directories, 0 deletions
  ! notes.txt: concurrent version kept as notes.txt.syncr-conflict-p43iprfn7n46dc33zkccl6pyxu
```

The folder now holds both:

```text
notes.txt
notes.txt.syncr-conflict-p43iprfn7n46dc33zkccl6pyxu
```

`notes.txt` is the version syncr presents at the path; the long suffix is a
version id, and the file beside it is the other version's content. Open both —
they are ordinary files. The copy is not a scratch file: editing it creates a
successor to *that* version, and moving it to a name of your own makes it an
ordinary new file.

A filename such as `user.syncr-conflict-backup.txt` syncs normally. When a
name ends in the full conflict suffix and this device has no record of that
copy, Syncr reports the name and leaves it out of publication. Rename it to
an ordinary filename to sync its contents separately.

Every device that syncs afterwards sees the same pair, with the same version id
in the name.

You can edit both before the next sync. Neither edit replaces the other: the
conflict stays, now between the two edited versions, until you choose or until
both hold the same content. The sync reports the last commit it made, since it
needs one for each edit of the same path.

## Review in the dashboard

Open **Needs you**, select the file and choose an option to preview it. Check
the device, file modification time when available and size for each side.
The selected version will occupy the original path. Selecting a deletion
removes the file on syncing devices. Other versions remain in history.
**Cancel** closes the preview without changing anything. **Confirm choice**
publishes the decision. Let all devices sync again.

For two ordinary files **Keep both** leaves the current file at its path
and publishes the alternative under the sibling name shown in the preview
(`syncr-copy-<version-id>` with a short alphanumeric extension where possible).
The new name must be free, have no history and pass local exclusions. If
publication fails after staging, preserve the extra file and sync before
trying again. For more alternatives, save the files separately first.
Directory conflicts need manual review.

The local preview compares two small UTF-8 files line by line. Minus marks
the current file and plus the other file, independent of which you choose.
The symbols ↵ and ␍ mark line feed and carriage return. Text is displayed
literally. Binary data, unsupported control characters, files over 16 KiB
or 256 lines, and published dashboards get metadata only. Compare those
files with a trusted local viewer.

The dashboard checks the complete set of indexed versions and the bytes
on disk again when you confirm. If an edit arrives, sync and reopen the
preview. Later edits from offline devices can still create new conflicts.
The repository format and CLI are unchanged. Dashboard clients must request
`POST /api/conflicts/preview` with `root`, `path` and `keep` (version id,
`current` or `both`) and send its `revision` with the same choice to
`POST /api/conflicts/resolve`. The discard shortcut requires a preview
for `current`.

## Choosing

```sh
syncr conflicts list --folder ~/Documents/notes \
  --passphrase-file ~/.config/syncr/notes.pass
```

```text
notes.txt: 2 versions
  * 3vmv7cyguveycqwtvzwandrzsm  30 bytes by y657ne, at the path
    p43iprfn7n46dc33zkccl6pyxu  30 bytes by yqduk7, copy at notes.txt.syncr-conflict-p43iprfn7n46dc33zkccl6pyxu
resolve with: syncr conflicts resolve <path> --keep <version-id>; discard keeps the '*' version
```

The `*` marks what is at the path right now. The short name after the size is
the device that wrote that version — `syncr repo members` says which is which.
Keep one:

```sh
syncr conflicts resolve notes.txt --keep p43iprfn7n46dc33zkccl6pyxu \
  --folder ~/Documents/notes --passphrase-file ~/.config/syncr/notes.pass
```

```text
resolved notes.txt: version akmpodkxrp2w7chsb7xu4yvowm supersedes 2 versions (commit 2)
```

The kept content is now at `notes.txt`, the `.syncr-conflict-…` copy is gone,
and `syncr conflicts list` says `no conflicts`. Note what the message says: the
resolution is a *new* version whose parents are both siblings. That is what
makes it stick — every other device applies it as an ordinary change instead of
re-offering the same choice. Wait for the next sync there, or run one.

`syncr conflicts discard <path>` is the same operation with the choice already
made: it keeps the `*` version and supersedes the rest.

Neither form deletes anything from the repository. `syncr history notes.txt`
still lists both siblings and the resolution that superseded them, and
`syncr restore notes.txt --version <id> --into <dir>` brings back either one.

## Wanting both

Do it before resolving, while both files are in the folder:

1. Rename the conflict copy to a name you want to keep, for example
   `notes-from-laptop.txt`. It becomes an ordinary new file.
2. Resolve the conflict, keeping whichever version you prefer at `notes.txt`.

Merging text is your editor's job; syncr does not merge file contents.

## Two names that are one on this disk

`Note.txt` and `note.txt` are two files in the repository, and most Mac and
Windows disks have room for only one of them. That is not a conflict: there is
nothing to resolve, and `syncr conflicts list` does not show it. The one that
sorts first, capitals before small letters, keeps its name. The other is written
beside it as `note.txt.syncr-collision-<suffix>`, in the folder and in a
`syncr restore --into`:

```text
  ! note.txt: this volume gives it the same name as Note.txt; kept as note.txt.syncr-collision-59700155e034d16d
```

The suffix comes from the path, so the names are the same on every device and
editing either file changes neither. They change only when a file is added or
deleted: a new `NOTE.txt` sorts before both and takes the short name until it is
gone.

Edit the file with the long name and the edit goes to `note.txt` everywhere. Deleting it does not
delete `note.txt`: it comes back at the next sync. To be rid of the long name,
rename or delete the file that holds the short one; the other then gets its own
name back. Directories work the same way, with everything inside them. A disk
that tells the two names apart shows both as they are.

## A delete against an edit

Content wins the path, because a deletion is never allowed to swallow what
someone else was working on. The deleting device sees its file come back:

```text
applied: 0 files, 0 deletions, 0 directories, 1 kept local changes
  ! same.txt: deleted remotely but changed locally; kept
```

It is still a conflict, and it is still yours to settle:

```text
same.txt: 2 versions
  * p6bplokbzvypnt7mvht3ykpbse  41 bytes by yqduk7, at the path
    5zrbdtwisvavbmctscxd5yewly  deleted by y657ne, not materialized
```

There is no `.syncr-conflict-…` copy for a deletion — `not materialized` is the
whole of it. Keep the content with `conflicts discard`, or make the deletion win
by keeping the tombstone's version id, which removes the file and settles the
path:

```sh
syncr conflicts resolve same.txt --keep 5zrbdtwisvavbmctscxd5yewly \
  --folder ~/Documents/notes --passphrase-file ~/.config/syncr/notes.pass
```

## Identical content is not a conflict

Two devices that write the same bytes to the same path before syncing settle on
one head, with no copy and nothing to resolve. Their modification times almost
never match — two machines unpacking the same archive are seconds apart — and
syncr ignores that difference when it decides whether two versions are one
state ([ADR-005](DECISIONS.md)).

The path keeps one of the two timestamps, and `sync` says which:

```text
$ syncr sync --folder b …
PUBLISHED: commit 1, 1 files, 0 directories, 0 deletions
  ! same.txt: identical content on 2 devices; kept the timestamp of version idsktkqyaqy7e6wd6anmp7hmva
```

The version that supplies it is the one with the lowest id, so every device
picks the same one and none of them consults a clock. On the device that wrote
the other version the file keeps its contents and changes its date — that line
is there so the change is not silent.

The **executable bit is not ignored**. Same bytes with a different executable
bit is a real conflict, handled like any other: whether a file runs is a
difference you can act on, unlike a timestamp you never chose.

## If a command refuses to look

```text
list: state at ~/Documents/notes/.syncr is owned by another process
(a 'sync --watch' or a daemon on this folder? stop it, or wait for it)
```

One process at a time opens a folder's state. Use the web UI or `syncr status`
while the daemon runs, or stop it (`syncr daemon stop`) for the CLI commands
that open the folder directly.
