# Sync direction and hours

In the **local** dashboard open **Syncs → Advanced → Sync direction and hours → Change settings…** for the folder. The setting affects this folder on this computer. Other devices keep their own settings. The default is two-way sync throughout the day.

## Choosing a direction

| Mode | Local edits and deletions | Remote edits and deletions |
| --- | --- | --- |
| Two-way | Published from the last local version | Applied here when safe |
| Send only | Published from the last local version | Kept in indexed history without changing your files |
| Receive only | Kept on this computer without publishing | Applied to unchanged paths. A competing local edit stays here |

A one-way folder can diverge. For example, when you delete a file in receive-only mode the other computers keep it. A send-only device still sees the history of edits on another device. Editing an older local copy can create a conflict. Neither mode forces another device to discard its version. Switch to two-way to resolve conflicts or restore an older version in place. You can still extract a copy into a separate folder.

**Preview** compares the current local scan and already indexed history when you change direction. It shows candidate paths, including deletions, with up to 100 names per side. Unstable scans and unfinished journal work can prevent a direction change. Sync first and try again. A preview never publishes or installs files. Choose **Cancel** to leave the policy unchanged. **Confirm and save** rechecks this preview and rejects a different batch. Before confirming, back up changes you want to keep. Switching back to two-way lets pending local edits and deletions propagate and lets incoming changes apply. The normal concurrency checks, exclusions and [bulk review](BULK-REVIEW.md) remain in effect. Offline devices and future changes can add work after confirmation.

These are file synchronization rules. They do not revoke access, block network traffic or erase prior commits. History discovery, verification, previously committed delivery, peer replies and hybrid forwarding may still share existing repository data. Use device removal to revoke a lost device.

## Daily hours

Enter up to 16 comma-separated ranges, for example `08:30-12:00, 21:00-01:00`. Leave the field blank for all day. Times use the daemon computer's local zone shown in the dialog. The start minute is included, the end is excluded and a range can span midnight. Overlapping ranges combine. A skipped clock minute never occurs. A repeated minute qualifies both times. The next eligible time includes its UTC offset when a window is closed.

A window admits the next automatic step. Work already started finishes. The watcher still queues changes and peers can still request existing history. On reopening, a scan and poll catch up. If the computer sleeps through a window, the work waits for the next one. Waking or restarting inside a window allows work right away. Backoff and network availability can delay actual delivery.

A manual pause wins even inside a window. Resuming, including expiry of a timed pause, allows automatic work only during an open window. **Sync now** runs one pass even while paused or outside the window. It respects direction and leaves both the schedule and pause in place. The same applies to an explicit command-line sync.

## Storage and compatibility

The private `.syncr/sync-policy` file persists across daemon restarts. A corrupt file blocks opening the root. Restore a known good policy before restarting. Losing the local state or setting up a new machine returns to the defaults. Older clients ignore the file. The repository and peer protocol are unchanged. Configure the folder before relying on one-way behavior. Initial setup can already start two-way sync, so use an empty folder or make an independent backup first.

## Reproduce

Run `./gradlew :syncr-engine:test --tests '*SyncPolicyTest' --tests '*PauseTest.closedSchedule*' :syncr-ui:test --tests '*WebUiTest.policyPreview*'`. The fixtures use disposable roots and cover clock transitions, closed windows across restart, manual overrides, explicit pause, delayed deletion, divergent edits, stale confirmation and return to two-way sync. The admission matrix covers storage, peers and hybrid roots where retained storage is supported.
