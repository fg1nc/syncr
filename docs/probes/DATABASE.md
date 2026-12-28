# SYN-004: database and runtime probe

This is the executable comparison behind [SYN-004](SYN-004.md). It is deliberately a process-kill experiment, not a claim about surviving a power cut. The parent and child run on the same powered machine and the operating system may retain dirty pages in its cache.

## Versions and runtime

The Gradle version catalog pins Java 25, H2 2.5.250, HSQLDB 2.7.4, Bouncy Castle 1.86, Commons Net 3.13.0 and the Dropbox SDK 8.0.2. `DependencySmokeTest` runs on the pinned Java toolchain and asserts Java feature 25; it opens both JDBC drivers, evaluates H2/HSQLDB version queries, checks the RFC 9106 Argon2id vector, constructs the Dropbox PKCE flow and verifies the Commons Net FTPS endpoint-checking default. That is dependency/runtime evidence, not a promise that a hosted provider has been interoperably tested.

The probe run on Temurin `25.0.4+7-LTS` produced:

| Component | Observed result |
| --- | --- |
| Java | `25.0.4+7-LTS`, Eclipse Adoptium |
| H2 | `2.5.250`, opens and answers `H2VERSION()` |
| HSQLDB | `2.7.4`, opens and answers `DATABASE_VERSION()` |
| Bouncy Castle | `1.86`, Argon2id RFC 9106 tag matches |
| Commons Net | FTPS endpoint checking is false by default; the adapter explicitly enables it |
| Dropbox SDK | `8.0.2`, PKCE object constructs on Java 25 |

## H2 decision and flush boundary

H2 is the selected local state engine. HSQLDB is retained in the probes to expose migration and crash behavior, but no concrete blocker justifies maintaining a second production backend.

`StateStore` applies `SET WRITE_DELAY 0` when it opens a database and executes `CHECKPOINT SYNC` after every successful JDBC commit, before updating the incarnation marker or returning from a transaction. In H2 2.5.250, the pinned MVStore source shows that zero write delay removes the background commit delay but does not call `FileChannel.force(true)`; `CHECKPOINT SYNC` reaches H2's explicit file sync path. `ACCESS_MODE_DATA=rws` is not used as a substitute: the MVStore file open path in this version does not honor it as a force-on-write setting.

If `commit()` or the subsequent sync fails, the transaction outcome is uncertain. `StateStore` closes the handle and refuses further operations until it is reopened. It does not roll back or allocate another sequence on the assumption that a committed transaction disappeared. This is the safe boundary for the local outbox and actor marker. The extra sync adds local I/O latency and must be measured in the later performance milestone.

The probe compares three H2 profiles:

| Profile | Configuration | Observed after killing the child after N acknowledged rows |
| --- | --- | --- |
| H2 default | Default write delay | The 3,000-row run recovered 2,707 rows (293 acknowledged rows were still pending in the delayed log). Smaller runs recovered zero; the result is timing-sensitive and has no correctness guarantee. |
| H2 zero delay | `SET WRITE_DELAY 0` | 1, 127 and 3,000 acknowledged rows all recovered; the uncommitted N+1 row was absent. This reaches the OS but is not an fsync proof. |
| H2 synchronous | `SET WRITE_DELAY 0` plus `CHECKPOINT SYNC` | 1, 127 and 3,000 acknowledged rows all recovered; the uncommitted N+1 row was absent. This is the production acknowledgment profile. |

The child prints `ready N` only after N commits have returned and after staging one uncommitted row. The parent then force-terminates it and reopens the database. Rows are checked as an intact, gapless prefix with exact payloads. No output pipe is used as an acknowledgment barrier, and the HSQLDB lock is waited out after forced termination instead of deleting a lock file.

## Moving from H2 2.5.250 to 2.6.260

Checked on 2026-12-25, because the acknowledgment boundary above was accepted for a pinned version. 2.6.260 fixes several ways a store could fail to reopen, or lose committed rows, after a crash ([release notes](https://github.com/h2database/h2database/releases/tag/version-2.6.260)); the ones that touch this use are #4446, #4457 and #4553.

- **Flush path, by source review:** `CHECKPOINT SYNC` still goes `TransactionCommand` → `Database.sync` → `Store.sync` → `MVStore.sync` → `SingleFileStore.sync`, which calls `FileChannel.force(true)`.
- **File format:** both versions read and write MVStore format 3.
- **One file, both versions:** a database of 3,000 rows written by 2.5.250 and force-terminated was opened by 2.6.260 with every row intact, extended by 2,000 and force-terminated again, then opened and extended by 2.5.250, then by 2.6.260. All 6,000 rows matched byte for byte. An installed 2.5.250 binary can therefore still open state that 2.6.260 has written, for this table shape; it was a by-hand run, not a test in the build.
- **Process-kill probes and migrations:** the suites under *Reproduce* pass on 2.6.260.

The versions and row counts elsewhere in this document are those of the SYN-004 run.

## HSQLDB comparison

The HSQLDB profiles use `SET FILES WRITE DELAY 0 MILLIS` for the synchronous comparison. HSQLDB also opens and answers on Java 25, and the same process-kill harness records its recovered prefix: the default 3,000-row run recovered 2,832 rows, while the zero-delay run recovered all 3,000. HSQLDB's file lock heartbeat remains stale for a bounded interval after an ungraceful process death; the test waits for that lock to become reopenable. It does not treat lock-file deletion as a durability operation.

Both engines run the actual syncr V1–V4 migration scripts in `DatabaseMigrationProbeTest`. The probe verifies forward migration, preservation of an inserted device row, an idempotent rerun and refusal to downgrade. A deliberately failed script demonstrates the shared DDL boundary: H2 and HSQLDB leave the `partially_applied` table present while no `schema_version` row records the failed migration. A blind replay then fails because the table already exists. Therefore migrations must be small, restartable and backed up or repaired explicitly when they fail; JDBC rollback is not a universal DDL rollback.

The shipping `Migrator` records each version only after its statements succeed and refuses to pretend a failed script was atomic. The current V1–V4 scripts are unchanged by SYN-004; this probe is the compatibility evidence for the existing schema.

## Reproduce

```sh
./gradlew :spikes:probes:test --no-daemon --console=plain
./gradlew :syncr-state-h2:test --no-daemon --console=plain
```

The first command runs the dependency smoke tests, three process-kill counts for each database profile and the two-engine migration comparison. Its standard output reports the recovered rows and exact runtime versions. HTML and XML reports are under `spikes/probes/build/reports/tests/test/` and `spikes/probes/build/test-results/test/`.

The test proves acknowledged-commit behavior across JVM termination and the configured local sync call. It does not prove power-loss survival, disk-controller ordering, network filesystem semantics, or recovery from arbitrary database corruption. Those require the separate hardware/filesystem and crash-recovery work in later milestones.
