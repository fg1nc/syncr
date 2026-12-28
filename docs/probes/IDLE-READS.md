# Idle synchronization costs on H2

Measured on 2026-12-25.
The baseline is `1eab6c6` with H2 2.6.260. Both versions ran on the same
Apple Silicon machine, macOS arm64, Temurin 25.0.5.1+2, 1 GiB heap.

## What changes

`StateStore.reader()` exposes fixed SELECT operations returning detached
results. A query owns the same monitor and connection as a writer.
It ends with rollback, including on failure. Entering a read inside an
existing writer is refused so that it cannot roll back that writer's work.
Every transaction that can reserve a sequence, change the journal or write
through a repository still goes through the durable commit and marker path.

Capture reads observed metadata in bulk, then loads only applied versions
for ancestry. Apply runs recovery even if polling found no new commits. It
loads histories, materializations and open conflicts together, and asks for
a file's manifest only when installing that version or resuming its journal
entry. The model still checks all known version edges for the projection.
A full snapshot for verification, export and other whole-history operations
continues to include old manifests. Browsing a path loads just that history.

## Filesystem results

The table counts successful SQL `CHECKPOINT SYNC` calls, not physical disk
writes. A counter after the statement in a temporary build recorded the
difference around each operation with the workspace already open. The
corpus comes from `spikes/benchmark`, using `Harness.writeCorpus` with
seed 29, 2 KiB files, one subdirectory per 100 files and 1 MiB objects.
On one client, publish once, poll, apply, try another publication, edit one
byte in the first file and publish again.

| Files | Poll | Apply | Publish unchanged | Publish first | Publish edit |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 10 | 4 → 0 | 35 → 0 | 23 → 0 | 21 → 7 | 33 → 7 |
| 100 | 4 → 0 | 305 → 0 | 203 → 0 | 111 → 7 | 213 → 7 |
| 500 | 4 → 0 | 1,517 → 0 | 1,007 → 0 | 511 → 7 | 1,017 → 7 |

The 500-file idle apply took 819 ms before and 22 ms afterwards in this
run. These wall times are illustrative and sensitive to machine load.
The counts cover a filesystem workspace. Peer progress can require
additional durable observation updates. A full history projection still
costs memory proportional to the number of versions and their relationships.

## Regression checks

```sh
./gradlew :syncr-state-h2:check :syncr-engine:test --tests '*IdleStorageTest' --tests '*ApplyTest' --tests '*HistoryTest' --tests '*PublisherRecoveryTest'
```

`IdleStorageTest` uses H2 query statistics without code instrumentation.
It detects per-file SELECTs, manifest reads and extra durable checkpoints
during a settled pass, then checks that full snapshots still include
historical and empty files. The state tests exercise nested read rejection,
failed reads, sequence durability, multiple parents and materialized versions
behind the indexed head.

## Rebuilding the heads for a long history

The direct-child index already records every path to a descendant. For a
known version, one known child is sufficient evidence of supersession:
the model checks strict vector order on each edge when its second endpoint
arrives. A parent identifier alone proves nothing about an absent version.
The model now answers this question from the index, and uses the immutable
vector as a lookup key when checking uniqueness.

An isolated model probe compared the old and new implementations with
Temurin 25.0.5.1+2 and a 512 MiB heap. Build a single-actor chain of a file
creation followed by edits with consecutive counters and an unchanged
one-byte payload. Time construction of a fresh PathHistory, addAll and
checking that heads contains only the final version. Precompute the records
outside the timer. After five warmups with 50 ordered records, take five
alternating samples of each scenario.

| Delivery | Median before | Median after |
| --- | ---: | ---: |
| 500 records in sequence | 21.622 ms | 0.395 ms |
| 100 records in reverse order | 16.780 ms | 0.104 ms |

These are local timings of model assembly only. For correctness, run
`./gradlew :syncr-model:check`. The oracle in `DeliveryOrderTest` rebuilds
heads from strict vector comparison and graph reachability at each of 600
partial deliveries, including late arrivals and unknown parent identifiers.
