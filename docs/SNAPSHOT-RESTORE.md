# Copy a folder as of a date

In the local web interface open **Advanced → Copy a past version**. Choose
a local time and the full path of a separate empty folder. Check the UTC time,
the last included commit per device, any gaps and the proposed changes.
**Cancel** leaves the destination and history untouched. **Verify and copy**
checks the selection again and writes the copy. Once copying starts, leave it
to finish. Closing the page does not stop it.

From the command line use a date including seconds and an offset. This
example selects noon UTC and includes commits stamped exactly at noon.

```sh
syncr restore --folder ~/Documents/notes --at 2026-03-10T12:00:00Z \
  --into /tmp/notes-march --dry-run
```

Use the **Snapshot ID** from the preview to guard against changes between
preview and copy. The web interface supplies it automatically.

```sh
syncr restore --folder ~/Documents/notes --at 2026-03-10T12:00:00Z \
  --into /tmp/notes-march --snapshot-id <id-from-preview>
```

Replace the placeholder, including the angle brackets, with the printed ID.
If the repository, indexed commits, date or destination changes, preview
again. The destination can be new or empty and must lie outside the live
folder and repository. No files are removed from the live folder and no
versions are published. To recover individual alternatives see
[Recovery](RECOVERY.md).

## Reading the preview

- The comparison uses the current **indexed** state. Local edits awaiting
  sync are outside this comparison. A plus means a path returns, a tilde
  indicates a change, and a minus means a path is absent from the copy.
  Counts include all paths. The report lists up to 100 differences and
  conflicts.
- An exclamation mark indicates concurrent versions. The copy contains
  the version Syncr presents at that point. The alternatives remain in
  history. Devices can disagree about time and there is no single global
  order. The cutoff uses the devices' commit timestamps, independent of
  file modification times. Each selected commit includes all earlier
  commits on that device and its recorded version ancestors. A child
  dated before a parent waits until the cutoff includes the parent too.
- Only history indexed here is eligible. An offline device may have more
  changes. Check for reported gaps. If nothing qualifies the operation
  stops. This operation never syncs to fill in history. If appropriate,
  sync separately before starting and remember that a sync can publish
  local edits and apply remote changes.

## Limits and failure handling

Use a CLI and daemon that both support `restore --at`. The repository
format is unchanged. This option is for whole folders and cannot be
combined with a single version or `--allow-incomplete`. Preview reads
each indexed commit from storage to verify its chain and timestamp. Long
histories may take time even with a save point. A missing commit can
prevent selection. Preview alone does not check the file contents.

Copying checks all required payload objects before writing, then verifies
each reconstructed file before installing it. A missing object stops the
copy and its name is reported. Restore access to the store or repair the
copy from a device holding the data. A later interruption or disk error
can leave a partial destination. Keep it separate and retry in a fresh
empty folder. The original folder remains in use.
