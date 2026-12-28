# Applying small files locally

Probe on 2026-12-25.
Baseline `b9156cf`, H2 2.6.260, macOS arm64, Temurin 25.0.5.1+2.
Only the receiving client's `Applier.apply()` is timed. Publication,
connecting the client and polling are outside the timer.

## First install and full replacement

Five directories contain 100 files each. Each file has 2 KiB of
incompressible content. The packed data fit one 1 MiB object. The first
install creates the directories. An update replaces all 500 files,
including retention of their old bytes in the preimage directory.

| Median of three runs | First install before | First install after | Update before | Update after |
| --- | ---: | ---: | ---: | ---: |
| Apply, ms | 17,441 | 2,959 | 16,854 | 4,861 |
| Successful H2 `CHECKPOINT SYNC` calls | 2,505 | 55 | 2,500 | 50 |
| Durable commits, ms | 14,936 | 506 | 14,394 | 500 |
| Reconstruct and write staging content, ms | 1,434 | 252 | 1,356 | 217 |
| Atomic moves, ms | 206 | 918 | 198 | 1,292 |
| Filesystem provider GETs during apply | 1 | 1 | 1 | 1 |

The main cost on the baseline was forcing the H2 journal five times for
each file. Moving the files is still necessary. Its cost varied considerably
with filesystem load during concurrent builds. After the change, first
installs ranged from 1.64 to 4.10 seconds and updates from 2.25 to 5.71
seconds. Treat the timings as illustrative. The number of durable
transactions for this input is deterministic. A separate run with a 96 MiB
heap completed all three installs and updates with the same counts and
byte-for-byte checks.

## What changes during a pass

* `Applier` groups consecutive siblings with a single head and no open
  conflict, at most 64 files of up to 64 KiB each. This bounds concurrent
  staging at 4 MiB for a group. A change of directory, a directory version,
  a tombstone, a conflict or a larger file ends the group.
* `FileInstaller` still writes one journal row per file. Each group commits
  PLANNED, STAGED, CHECKED, REPLACING and MATERIALIZED in separate durable
  transactions. The last one includes applied and observed metadata.
  Ten groups account for 50 commits, plus five directory records on first
  install. No transaction spans content retrieval or filesystem changes.
* Staging retains at most one authenticated DATA payload for the group,
  limited to objects of up to 4 MiB. A cache hit requires the full object
  reference including its wire hash. Each single-entry manifest gets
  bounds and file digest checks before writing. The temporary payload is
  cleared on eviction and on leaving the group. Multi-entry manifests,
  empty files and larger objects use the ordinary restore path.
* Before moving each file the engine rechecks the staged digest for grouped
  files and checks the live path again for links and local edits. The old
  file is then moved aside, the new one takes its name, and the old bytes
  are verified again. A changed destination becomes LOCAL_CHANGED. An
  unreadable object can leave its path PLANNED while other files proceed.
* A batch of renames is individually recoverable. After a mid-batch crash,
  the REPLACING rows can describe a mix of old, new and locally edited
  destinations. Recovery inspects each one and retries unfinished files
  separately. A crash before STAGED can leave a temporary file whose name
  is derived from the durable plan ID. Recovery removes it before retrying.

## Reproduction and checks

Use the filesystem `Harness` in `spikes/benchmark`, `WireSize.defaults()`
and a 1 GiB heap. Start one JVM per revision. Warm up on 50 files, then
repeat the following three times with independent temporary roots.

1. Initialize the first client. Call `Harness.writeCorpus(folder, 500, 2048, 29L)`
   and publish. Connect a second client and poll it.
2. Time one apply on the second client. Check the applied count, an empty
   unfinished journal and byte equality of each source and destination
   with `Files.mismatch`.
3. Rewrite the corpus with seed 30 and advance each source mtime ten seconds
   beyond the current clock. Publish, poll, time a second apply and repeat
   the checks.

Temporary counters surrounded `StateStore.commitDurably`, the restore call
on the open staging stream and `Files.move` with `System.nanoTime`, and
counted successful SQL checkpoints. Each row gives its own median.
Journal row updates, file opening, preimages, path and digest rechecks, and
attribute updates contribute to the total outside those three timers.

Run the regression checks without instrumentation:

```sh
./gradlew --max-workers=2 :syncr-format:check :syncr-engine:test \
  --tests '*ApplyTest' --tests '*LocalPathSecurityTest' --tests '*IdleStorageTest' \
  --tests '*CachedFetcherTest' --tests '*PeerProgressTest' --tests '*ConflictTest'
```

`BatchApplyTest` uses H2 query statistics to count the checkpoints for 65
files and checks restart at each journal boundary, damage to staged bytes
and a local edit between sibling moves. The restart tests interrupt with a
hook and reopen the workspace. They do not simulate power loss.
`PackingAndRestoreTest` checks sharing, changed wire hashes, bad file
digests and out-of-bounds slices.
