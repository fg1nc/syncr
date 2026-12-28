# Reviewing a burst of changes

Open **Needs you** on the local dashboard of the computer reporting the hold.
Select **Review** to see the folder, direction, trigger and each proposed
addition, deletion and update. Check that the source drive is mounted and the
edits were intended. If in doubt, select **Keep on hold**, pause the other
devices and preserve a separate copy before [recovering](RECOVERY.md).
Outgoing review cannot recover bytes already changed on your disk.

**Allow this batch once** lets the next scan or pull process these changes.
Use Sync now if necessary. A changed batch gets a new review. Restoring the
original state can remove the need for review altogether. A receiver may
ask independently even after the sender approves. Decisions appear in the
local event log. Published dashboards cannot inspect or approve a batch.

## What triggers a hold

Syncr counts distinct previously present paths deleted or changed in content
in the last 60 seconds, separately per folder and direction. It holds the
entire current batch before publishing or installing it if either condition
is met.

- At least 100 affected paths.
- At least 20 affected paths and at least 25% of the previously present tree.

The tree includes directories. Additions alone and timestamp changes do not
count. Ten or more matching new names with changed suffixes or matching file
digests suggest extension changes or renames within a held batch. Syncr
reports one problem event for an incident, even as the file list changes.
Previously completed smaller batches stay committed.

A private file per direction under `.syncr` records recent path hashes, held
paths and the decision. Scans recheck the planned changes and their contents
or version identities. Syncr spends approval before starting work. A crash
may require another review. The existing journal resumes work already
authorized. Unreadable trees still defer deletion inference. Concurrent
local edits retain the normal conflict protections.

## Scope and limitations

This is a rate heuristic. Slow changes, repeated writes to few paths,
new files and edits missed by the normal metadata scan may pass. Legitimate
bulk edits may need approval. The check cannot identify malware, inspect
intent or defend against someone controlling your account or private state.
Use independent backups. Incoming encrypted history can already be stored
and indexed when review starts. Review gates local installation and onward
delivery through the hybrid routes. It cannot revoke history already
published to another computer or backend. Update every device. Older
versions ignore local holds. No wire or repository format change is needed.

## Reproduce the synthetic checks

Run `./gradlew :syncr-engine:test --tests '*BulkReviewTest' --tests '*DeletionInferenceTest' :syncr-ui:test --tests '*WebUiTest.bulkReview*'`.
The ordinary workload fixture uses only generated local files. Each row is
one trial, so these results do not estimate a general false-positive rate.

| Intended action | Held batches / trials |
| --- | --- |
| Import 60 new files | 0 / 1 |
| Build 100 files under an ignored build directory | 0 / 1 |
| Edit five existing files | 0 / 1 |
| Rewrite 30 of 60 files | 1 / 1 |
| Rename 30 of 60 files | 1 / 1 |

The last two benign operations demonstrate false positives. A separate
hybrid fixture appends a second extension to 20 files and checks that no new
commit reaches either destination until approval. The tests also exercise
incoming deletes, stale decisions, clock expiry, restart, interrupted
approval and the local HTTP controls.
