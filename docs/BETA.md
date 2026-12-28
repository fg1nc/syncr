# Four-week pilot protocol (SYN-033)

**Prepared, no pilot underway.** The offline tool creates a blank ledger. It
does not recruit people, run Syncr, access accounts or transmit results.

## Before day 1

A release owner selects a reviewed commit, identifies the incident owner and
approves devices and disposable storage. Keep the same build throughout the
run. Use two distinct physical devices per provider, reusing devices across
providers if needed. Include Linux, macOS and Windows across the fleet.
Keep test folders and profiles separate. Use synthetic text, binary and large
files with a separate reference copy and byte checksums. Protect the backup,
kit, ignore rules and credentials independently.

Use filesystem, SFTP, WebDAV, FTPS, isolated lab FTP and a disposable Dropbox
account with a dedicated test prefix. Plain FTP exposes its credentials.
Use it only on an isolated network with throwaway credentials. Leave an
unavailable service pending or blocked. A simulated provider cannot stand in
for a hosted account. Follow [provider qualification](PROVIDER-RELEASE.md).

Amazon S3 and Google Drive are outside this pilot. They stay labelled experimental
and out of the V1.0 support claims until each has live results and a place in the ledger.

Run from a clean checkout at the candidate commit. Choose a private empty
directory outside repositories and synchronized folders for the ledger.

```sh
umask 077
python3 tools/beta.py init /private/path/pilot.csv --start "$(date +%F)" --revision "$(git rev-parse HEAD)"
python3 tools/beta.py report /private/path/pilot.csv
```

The first report should exit 1 with all 24 observations pending. Count calendar
days using the coordinator's local time zone. Leave the first four columns
unchanged. For each completed observation enter the date (YYYY-MM-DD), stable
device codes such as D001 and D002, OS names (linux, macos or windows), result
(pass, fail or blocked) and a local evidence code such as E0001. Keep A and B
in the same order. No personal names, hostnames, file paths, tokens or raw logs
belong in this ledger. Store redacted details in a separate restricted record
indexed by evidence code. Record elapsed time, bytes, expected and actual
checksums, recovery outcome, incident ID and owner there.

## Exercises on every provider

Keep the devices in use between exercises. Each day create, edit, rename and
delete a synthetic file. Confirm agreement in both directions after sync.
Include sleep, wake and daemon restarts. Record any unexpected behavior.

| Days | Ledger scenario | Required evidence |
| --- | --- | --- |
| 1–7 | setup | Follow [getting started](GETTING-STARTED.md). Initialize A, connect B, compare all bytes, restart both daemons and publish back from B. Export the recovery kit. |
| 8–14 | offline-conflict | Disconnect B, change the same file differently on A and B, reconnect. Preserve both edits, resolve deliberately and check the same winner on both devices. Follow the [operator drill](probes/SYN-032.md). |
| 15–21 | interrupted-transfer | Interrupt a large upload and restart the process. Exercise a quota on an isolated test store if available. Check diagnostic output and resumed convergence. Change one byte and measure transferred bytes. |
| 22–28 | restore | Use [recovery](RECOVERY.md) on an empty profile with the kit and separate secrets. Restore ignore rules separately. Run verify, compare the reference bytes and publish a new edit back to A. Repeat the final comparison and record a pass on day 28. |

Also keep separate evidence for [peer](P2P-SMOKE.md) and
[hybrid](HYBRID-SMOKE.md) paths, upgrades and rollback limits from
[distribution checks](DISTRIBUTION.md). The ledger checks only the provider
exercises.

## Incident and exit rules

Stop the affected exercise on suspected data loss, divergence, a failed restore
or secret exposure. Preserve copies and sanitized diagnostics. Record a failure
even if a retry succeeds. Have the incident owner investigate before resuming.
Keep the original ledger and start a fresh run for a changed candidate.

Report exit 2 means invalid input. Exit 1 means missing coverage or a recorded
failure or block. Exit 0 means the declared coverage is complete. It cannot
verify the identity of devices, continuous use or the evidence itself. The
release owner must inspect the records, resolve reproducible loss or divergence,
review independent security findings, provider and OS matrices, restore and
upgrade evidence, compatibility commitments, signed artifacts, known limits
and support ownership before approving promotion. Retain the reviewed evidence
under the team's retention policy and retire disposable accounts and test data.
